package core

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
)

type Engine struct {
	cfg        Config
	stats      *Stats
	gate       *Gate
	pending    chan struct{}
	active     chan struct{}
	udp        *UDPTable
	bufferPool sync.Pool
	closed     atomic.Bool
	closeOnce  sync.Once
}

func NewEngine(cfg Config) *Engine {
	cfg = normalizeConfig(cfg)
	stats := NewStats()
	bufferSize := cfg.BufferSize
	engine := &Engine{
		cfg:     cfg,
		stats:   stats,
		gate:    NewGate(cfg.VPNRequired, stats),
		pending: make(chan struct{}, cfg.PendingTCP),
		active:  make(chan struct{}, cfg.ActiveTCP),
	}
	engine.bufferPool.New = func() any {
		buf := make([]byte, bufferSize)
		return &buf
	}
	engine.udp = NewUDPTable(cfg.MaxUDPMappings, cfg.UDPIdleTimeout, cfg.Now, stats)
	return engine
}

func (e *Engine) Config() Config {
	return e.cfg
}

func (e *Engine) Stats() *Stats {
	return e.stats
}

func (e *Engine) StatsSnapshot() Snapshot {
	return e.stats.Snapshot()
}

func (e *Engine) Gate() *Gate {
	return e.gate
}

func (e *Engine) UDPTable() *UDPTable {
	return e.udp
}

func (e *Engine) SetRoute(epoch int64, handle uint64) error {
	if e.closed.Load() {
		e.stats.rejectedClosed.Add(1)
		return ErrClosed
	}
	if err := e.gate.SetRoute(epoch, handle); err != nil {
		return err
	}
	e.udp.RetireNotEpoch(epoch)
	return nil
}

func (e *Engine) Block(epoch int64) error {
	if e.closed.Load() {
		e.stats.rejectedClosed.Add(1)
		return ErrClosed
	}
	if err := e.gate.Block(epoch); err != nil {
		return err
	}
	e.udp.RetireEpoch(epoch)
	return nil
}

func (e *Engine) CurrentRoute() (epoch int64, handle uint64, blocked bool) {
	return e.gate.CurrentRoute()
}

func (e *Engine) SweepUDP() int {
	return e.udp.SweepExpired()
}

func (e *Engine) Close() {
	e.closeOnce.Do(func() {
		e.closed.Store(true)
		e.gate.Close()
		e.udp.Close()
	})
}

func (e *Engine) Closed() bool {
	return e.closed.Load()
}

func (e *Engine) countTCPReject(err error) {
	switch {
	case errors.Is(err, ErrPendingFull):
		e.stats.addRejectedPending()
	case errors.Is(err, ErrActiveFull):
		e.stats.addRejectedActive()
	case errors.Is(err, ErrStaleEpoch):
		e.stats.rejectedStaleEpoch.Add(1)
	case errors.Is(err, ErrBlocked):
		e.stats.rejectedBlocked.Add(1)
	case errors.Is(err, ErrUnboundHandle):
		e.stats.rejectedUnbound.Add(1)
	case errors.Is(err, ErrClosed):
		e.stats.rejectedClosed.Add(1)
	case errors.Is(err, ErrDestinationDenied):
		e.stats.addRejectedDestination()
	}
}

func (e *Engine) countUDPReject(err error) {
	switch {
	case errors.Is(err, ErrStaleEpoch):
		e.stats.udpRejectedStale.Add(1)
	case errors.Is(err, ErrBlocked):
		e.stats.udpRejectedBlocked.Add(1)
	case errors.Is(err, ErrClosed):
		e.stats.rejectedClosed.Add(1)
	case errors.Is(err, ErrDestinationDenied):
		e.stats.addRejectedDestination()
	}
}

func (e *Engine) destinationAllowed(address string) bool {
	if e.cfg.DestinationAllowed == nil {
		return true
	}
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		host = address
	}
	ip, err := netip.ParseAddr(host)
	if err != nil {
		return true
	}
	return e.cfg.DestinationAllowed(ip.Unmap())
}

type TCPFlow struct {
	engine   *Engine
	flowID   uint64
	epoch    int64
	upstream net.Conn
	once     sync.Once
}

func (f *TCPFlow) Upstream() net.Conn {
	return f.upstream
}

func (f *TCPFlow) Epoch() int64 {
	return f.epoch
}

func (f *TCPFlow) RegisterClient(client net.Conn) error {
	if client == nil {
		return ErrInvalidAddress
	}
	closer, ok := client.(ioCloser)
	if !ok {
		return ErrInvalidAddress
	}
	return f.engine.gate.AttachCloser(f.flowID, closer)
}

type ioCloser interface {
	Close() error
}

func (f *TCPFlow) Serve(ctx context.Context, client net.Conn) error {
	if client == nil {
		f.Close()
		return ErrInvalidAddress
	}
	if err := f.RegisterClient(client); err != nil {
		_ = client.Close()
		f.Close()
		return err
	}
	err := relayConn(ctx, client, f.upstream, f.engine.stats, &f.engine.bufferPool, f.engine.cfg.BufferSize)
	f.Close()
	_ = client.Close()
	return err
}

func (f *TCPFlow) Close() error {
	f.once.Do(func() {
		closers := f.engine.gate.DetachFlow(f.flowID)
		seen := make(map[ioCloser]bool)
		for _, closer := range closers {
			if seen[closer] {
				continue
			}
			seen[closer] = true
			_ = closer.Close()
		}
		if f.upstream != nil {
			if _, dup := seen[f.upstream.(ioCloser)]; !dup {
				_ = f.upstream.Close()
			}
		}
		select {
		case <-f.engine.active:
		default:
		}
		f.engine.stats.decActive()
	})
	return nil
}

func (e *Engine) BeginTCP(ctx context.Context, network, address string, epoch int64) (*TCPFlow, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if e.closed.Load() {
		e.stats.rejectedClosed.Add(1)
		return nil, ErrClosed
	}
	handle, err := e.gate.RouteFor(epoch)
	if err != nil {
		e.countTCPReject(err)
		return nil, err
	}
	if !e.destinationAllowed(address) {
		e.stats.addRejectedDestination()
		return nil, ErrDestinationDenied
	}
	e.stats.addDialAttempt()
	select {
	case e.pending <- struct{}{}:
		e.stats.incPending()
	default:
		e.stats.addRejectedPending()
		return nil, ErrPendingFull
	}
	releasePending := func() {
		select {
		case <-e.pending:
		default:
			return
		}
		e.stats.decPending()
	}
	if e.cfg.Dial == nil {
		releasePending()
		e.stats.addDialFailure()
		return nil, ErrNoDialer
	}
	dialCtx, cancel := context.WithTimeout(ctx, e.cfg.DialTimeout)
	upstream, dialErr := e.cfg.Dial(dialCtx, network, address, handle, epoch)
	cancel()
	if dialErr != nil {
		releasePending()
		e.stats.addDialFailure()
		return nil, dialErr
	}
	if upstream == nil {
		releasePending()
		e.stats.addDialFailure()
		return nil, ErrNoDialer
	}
	if err := e.gate.Validate(epoch, handle); err != nil {
		_ = upstream.Close()
		releasePending()
		e.countTCPReject(err)
		return nil, err
	}
	select {
	case e.active <- struct{}{}:
		e.stats.incActive()
	default:
		_ = upstream.Close()
		releasePending()
		e.stats.addRejectedActive()
		return nil, ErrActiveFull
	}
	releasePending()
	closer, ok := upstream.(ioCloser)
	if !ok {
		_ = upstream.Close()
		select {
		case <-e.active:
		default:
		}
		e.stats.decActive()
		return nil, ErrInvalidAddress
	}
	flowID, err := e.gate.RegisterFlow(epoch, closer)
	if err != nil {
		_ = upstream.Close()
		select {
		case <-e.active:
		default:
		}
		e.stats.decActive()
		e.countTCPReject(err)
		return nil, err
	}
	e.stats.addDialSuccess()
	return &TCPFlow{engine: e, flowID: flowID, epoch: epoch, upstream: upstream}, nil
}

func (e *Engine) RelayTCP(ctx context.Context, client net.Conn, network, address string, epoch int64) error {
	flow, err := e.BeginTCP(ctx, network, address, epoch)
	if err != nil {
		_ = client.Close()
		return err
	}
	return flow.Serve(ctx, client)
}

func (e *Engine) OpenUDP(ctx context.Context, key UDPKey, deliver func([]byte) error, retire func()) (*UDPMapping, bool, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if e.closed.Load() {
		e.stats.rejectedClosed.Add(1)
		return nil, false, ErrClosed
	}
	if !validAddrPort(key.Src) || !validAddrPort(key.Dst) || key.Epoch <= 0 {
		if key.Epoch <= 0 {
			return nil, false, ErrInvalidEpoch
		}
		return nil, false, ErrInvalidAddress
	}
	key.Src = netip.AddrPortFrom(key.Src.Addr().Unmap(), key.Src.Port())
	key.Dst = netip.AddrPortFrom(key.Dst.Addr().Unmap(), key.Dst.Port())
	expectedFamily := familyOf(key.Dst.Addr())
	if key.Family == 0 {
		key.Family = expectedFamily
	}
	if key.Family != expectedFamily || familyOf(key.Src.Addr()) != expectedFamily {
		return nil, false, ErrInvalidAddress
	}
	if e.cfg.DestinationAllowed != nil && !e.cfg.DestinationAllowed(key.Dst.Addr()) {
		e.stats.addRejectedDestination()
		return nil, false, ErrDestinationDenied
	}
	handle, err := e.gate.RouteFor(key.Epoch)
	if err != nil {
		e.countUDPReject(err)
		return nil, false, err
	}
	if e.cfg.ListenPacket == nil {
		e.stats.udpSendFailures.Add(1)
		return nil, false, ErrNoDialer
	}
	conn, err := e.cfg.ListenPacket(ctx, key.Family.network(), handle, key.Epoch)
	if err != nil {
		e.stats.udpSendFailures.Add(1)
		return nil, false, err
	}
	if conn == nil {
		e.stats.udpSendFailures.Add(1)
		return nil, false, ErrNoDialer
	}
	if err := e.gate.Validate(key.Epoch, handle); err != nil {
		_ = conn.Close()
		if retire != nil {
			retire()
		}
		e.countUDPReject(err)
		return nil, false, err
	}
	mapping, replaced := e.udp.Put(key, conn, deliver, retire)
	if mapping == nil {
		_ = conn.Close()
		if retire != nil {
			retire()
		}
		return nil, false, ErrClosed
	}
	go func() {
		_ = mapping.PumpReplies()
		mapping.Close()
	}()
	return mapping, replaced, nil
}

func (e *Engine) GetUDP(key UDPKey) (*UDPMapping, bool) {
	key.Src = netip.AddrPortFrom(key.Src.Addr().Unmap(), key.Src.Port())
	key.Dst = netip.AddrPortFrom(key.Dst.Addr().Unmap(), key.Dst.Port())
	if key.Family == 0 {
		key.Family = familyOf(key.Dst.Addr())
	}
	return e.udp.Get(key)
}
