package core

import (
	"io"
	"sync"
)

type flowRecord struct {
	epoch   int64
	closers []io.Closer
}

type Gate struct {
	mu          sync.Mutex
	epoch       int64
	handle      uint64
	blocked     bool
	vpnRequired bool
	closed      bool
	flows       map[uint64]flowRecord
	nextFlow    uint64
	stats       *Stats
}

func NewGate(vpnRequired bool, stats *Stats) *Gate {
	if stats == nil {
		stats = NewStats()
	}
	return &Gate{
		blocked:     true,
		vpnRequired: vpnRequired,
		flows:       make(map[uint64]flowRecord),
		stats:       stats,
	}
}

func (g *Gate) CurrentRoute() (epoch int64, handle uint64, blocked bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.epoch, g.handle, g.blocked
}

func (g *Gate) VPNRequired() bool {
	return g.vpnRequired
}

func (g *Gate) SetRoute(epoch int64, handle uint64) error {
	if epoch <= 0 {
		return ErrInvalidEpoch
	}
	if g.vpnRequired && handle == 0 {
		g.stats.rejectedUnbound.Add(1)
		return ErrUnboundHandle
	}
	g.mu.Lock()
	if g.closed {
		g.mu.Unlock()
		g.stats.rejectedClosed.Add(1)
		return ErrClosed
	}
	if epoch <= g.epoch {
		g.mu.Unlock()
		g.stats.rejectedStaleEpoch.Add(1)
		return ErrStaleEpoch
	}
	g.epoch = epoch
	g.handle = handle
	g.blocked = false
	closers := g.collectFlowsLocked(func(rec flowRecord) bool {
		return rec.epoch != epoch
	})
	g.mu.Unlock()
	n := closeClosers(closers)
	g.stats.addFlowsClosedByRoute(n)
	return nil
}

func (g *Gate) Block(epoch int64) error {
	if epoch <= 0 {
		return ErrInvalidEpoch
	}
	g.mu.Lock()
	if g.closed {
		g.mu.Unlock()
		g.stats.rejectedClosed.Add(1)
		return ErrClosed
	}
	if epoch != g.epoch {
		g.mu.Unlock()
		g.stats.rejectedStaleEpoch.Add(1)
		return ErrStaleEpoch
	}
	g.blocked = true
	closers := g.collectFlowsLocked(func(rec flowRecord) bool {
		return rec.epoch == epoch
	})
	g.mu.Unlock()
	n := closeClosers(closers)
	g.stats.addFlowsClosedByRoute(n)
	return nil
}

func (g *Gate) Close() {
	g.mu.Lock()
	if g.closed {
		g.mu.Unlock()
		return
	}
	g.closed = true
	g.blocked = true
	closers := g.collectFlowsLocked(func(flowRecord) bool { return true })
	g.mu.Unlock()
	n := closeClosers(closers)
	g.stats.addFlowsClosedByRoute(n)
}

func (g *Gate) Check(epoch int64) error {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.checkLocked(epoch, g.handle)
}

func (g *Gate) RouteFor(epoch int64) (uint64, error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if err := g.checkLocked(epoch, g.handle); err != nil {
		return 0, err
	}
	return g.handle, nil
}

func (g *Gate) Validate(epoch int64, handle uint64) error {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.checkLocked(epoch, handle)
}

func (g *Gate) checkLocked(epoch int64, handle uint64) error {
	if g.closed {
		return ErrClosed
	}
	if epoch != g.epoch {
		return ErrStaleEpoch
	}
	if g.blocked {
		return ErrBlocked
	}
	if handle != g.handle {
		return ErrStaleEpoch
	}
	return nil
}

func (g *Gate) RegisterFlow(epoch int64, closers ...io.Closer) (uint64, error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if err := g.checkLocked(epoch, g.handle); err != nil {
		return 0, err
	}
	g.nextFlow++
	id := g.nextFlow
	rec := flowRecord{epoch: epoch}
	for _, closer := range closers {
		if closer != nil {
			rec.closers = append(rec.closers, closer)
		}
	}
	g.flows[id] = rec
	return id, nil
}

func (g *Gate) AttachCloser(flowID uint64, closer io.Closer) error {
	if closer == nil {
		return ErrStaleEpoch
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	rec, ok := g.flows[flowID]
	if !ok {
		return ErrStaleEpoch
	}
	if g.closed || g.blocked || rec.epoch != g.epoch {
		return ErrStaleEpoch
	}
	rec.closers = append(rec.closers, closer)
	g.flows[flowID] = rec
	return nil
}

func (g *Gate) DetachFlow(flowID uint64) []io.Closer {
	g.mu.Lock()
	defer g.mu.Unlock()
	rec, ok := g.flows[flowID]
	if !ok {
		return nil
	}
	delete(g.flows, flowID)
	return rec.closers
}

func (g *Gate) collectFlowsLocked(match func(flowRecord) bool) []io.Closer {
	var closers []io.Closer
	for id, rec := range g.flows {
		if match(rec) {
			closers = append(closers, rec.closers...)
			delete(g.flows, id)
		}
	}
	return closers
}

func closeClosers(closers []io.Closer) int {
	n := 0
	for _, closer := range closers {
		if closer == nil {
			continue
		}
		_ = closer.Close()
		n++
	}
	return n
}
