package core

import (
	"container/list"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"
)

type UDPKey struct {
	Src    netip.AddrPort
	Dst    netip.AddrPort
	Family AddressFamily
	Epoch  int64
}

func UDPKeyFor(src, dst netip.AddrPort, epoch int64) UDPKey {
	return UDPKey{
		Src:    netip.AddrPortFrom(src.Addr().Unmap(), src.Port()),
		Dst:    netip.AddrPortFrom(dst.Addr().Unmap(), dst.Port()),
		Family: familyOf(dst.Addr()),
		Epoch:  epoch,
	}
}

type UDPMapping struct {
	key       UDPKey
	upstream  net.PacketConn
	deliver   func([]byte) error
	retire    func()
	table     *UDPTable
	stats     *Stats
	nowFunc   func() time.Time
	idle      time.Duration
	lastSeen  atomic.Int64
	closeOnce sync.Once
	closed    atomic.Bool
}

func (m *UDPMapping) Key() UDPKey {
	return m.key
}

func (m *UDPMapping) Closed() bool {
	return m.closed.Load()
}

func (m *UDPMapping) LastSeen() time.Time {
	return time.Unix(0, m.lastSeen.Load())
}

func (m *UDPMapping) touchAt(t time.Time) {
	m.lastSeen.Store(t.UnixNano())
}

func (m *UDPMapping) Touch() {
	m.touchAt(m.now())
}

func (m *UDPMapping) now() time.Time {
	if m.nowFunc != nil {
		return m.nowFunc()
	}
	return time.Now()
}

func (m *UDPMapping) idleExpiredAt(t time.Time) bool {
	if m.idle <= 0 {
		return false
	}
	return t.Sub(m.LastSeen()) > m.idle
}

func (m *UDPMapping) AcceptReply(src netip.AddrPort) bool {
	return sameAddrPort(src, m.key.Dst)
}

func (m *UDPMapping) Send(payload []byte) error {
	if m.closed.Load() {
		return ErrUDPMappingClosed
	}
	dst := net.UDPAddrFromAddrPort(m.key.Dst)
	n, err := m.upstream.WriteTo(payload, dst)
	if err != nil {
		if m.stats != nil {
			m.stats.udpSendFailures.Add(1)
		}
		m.touchAt(m.now())
		return err
	}
	if m.stats != nil {
		m.stats.udpSentPackets.Add(1)
		m.stats.udpSentBytes.Add(int64(n))
	}
	m.touchAt(m.now())
	return nil
}

func (m *UDPMapping) PumpReplies() error {
	buf := make([]byte, MaxDatagramSize)
	for {
		n, src, err := m.upstream.ReadFrom(buf)
		if err != nil {
			return err
		}
		sourceAddr, sourceOK := src.(*net.UDPAddr)
		if !sourceOK || !m.AcceptReply(sourceAddr.AddrPort()) {
			if m.stats != nil {
				m.stats.udpDroppedWrongSource.Add(1)
			}
			continue
		}
		m.touchAt(m.now())
		if m.stats != nil {
			m.stats.udpReceivedPackets.Add(1)
			m.stats.udpReceivedBytes.Add(int64(n))
		}
		if m.deliver != nil {
			if err := m.deliver(buf[:n]); err != nil {
				return err
			}
		}
	}
}

func (m *UDPMapping) Close() error {
	m.closeOnce.Do(func() {
		m.closed.Store(true)
		if m.table != nil {
			m.table.removeMapping(m)
		}
		if m.upstream != nil {
			_ = m.upstream.Close()
		}
		if m.retire != nil {
			m.retire()
		}
	})
	return nil
}

type UDPTable struct {
	mu     sync.Mutex
	max    int
	idle   time.Duration
	now    func() time.Time
	stats  *Stats
	order  *list.List
	items  map[UDPKey]*list.Element
	closed bool
}

func NewUDPTable(max int, idle time.Duration, now func() time.Time, stats *Stats) *UDPTable {
	if max <= 0 {
		max = DefaultMaxUDPMappings
	}
	if idle <= 0 {
		idle = DefaultUDPIdleTimeout
	}
	if now == nil {
		now = time.Now
	}
	if stats == nil {
		stats = NewStats()
	}
	return &UDPTable{
		max:   max,
		idle:  idle,
		now:   now,
		stats: stats,
		order: list.New(),
		items: make(map[UDPKey]*list.Element),
	}
}

func (t *UDPTable) Len() int {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.order.Len()
}

func (t *UDPTable) Get(key UDPKey) (*UDPMapping, bool) {
	now := t.now()
	t.mu.Lock()
	el, ok := t.items[key]
	if !ok {
		t.mu.Unlock()
		return nil, false
	}
	mapping := el.Value.(*UDPMapping)
	if mapping.idleExpiredAt(now) {
		t.removeElementLocked(key, el)
		t.stats.setUDPMappings(t.order.Len())
		t.mu.Unlock()
		t.stats.addUDPCounts(0, 1, 0)
		_ = mapping.Close()
		return nil, false
	}
	t.order.MoveToFront(el)
	t.mu.Unlock()
	mapping.touchAt(now)
	return mapping, true
}

func (t *UDPTable) Put(key UDPKey, conn net.PacketConn, deliver func([]byte) error, retire func()) (*UDPMapping, bool) {
	if conn == nil {
		return nil, false
	}
	now := t.now()
	mapping := &UDPMapping{
		key:      key,
		upstream: conn,
		deliver:  deliver,
		retire:   retire,
		table:    t,
		stats:    t.stats,
		nowFunc:  t.now,
		idle:     t.idle,
	}
	mapping.touchAt(now)
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return nil, false
	}
	var replaced *UDPMapping
	if el, ok := t.items[key]; ok {
		replaced = el.Value.(*UDPMapping)
		el.Value = mapping
		t.order.MoveToFront(el)
	} else {
		el := t.order.PushFront(mapping)
		t.items[key] = el
	}
	var evicted []*UDPMapping
	for t.order.Len() > t.max {
		back := t.order.Back()
		if back == nil {
			break
		}
		evictedMapping := back.Value.(*UDPMapping)
		evicted = append(evicted, evictedMapping)
		t.removeElementLocked(evictedMapping.key, back)
	}
	count := t.order.Len()
	t.mu.Unlock()
	t.stats.setUDPMappings(count)
	t.stats.addUDPCounts(1, 0, len(evicted))
	if replaced != nil {
		_ = replaced.Close()
	}
	for _, evictedMapping := range evicted {
		_ = evictedMapping.Close()
	}
	return mapping, replaced != nil
}

func (t *UDPTable) Remove(key UDPKey) bool {
	t.mu.Lock()
	el, ok := t.items[key]
	if !ok {
		t.mu.Unlock()
		return false
	}
	mapping := el.Value.(*UDPMapping)
	t.removeElementLocked(key, el)
	t.stats.setUDPMappings(t.order.Len())
	t.mu.Unlock()
	_ = mapping.Close()
	return true
}

func (t *UDPTable) SweepExpired() int {
	now := t.now()
	var expired []*UDPMapping
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return 0
	}
	for key, el := range t.items {
		mapping := el.Value.(*UDPMapping)
		if mapping.idleExpiredAt(now) {
			expired = append(expired, mapping)
			t.removeElementLocked(key, el)
		}
	}
	t.stats.setUDPMappings(t.order.Len())
	t.mu.Unlock()
	t.stats.addUDPCounts(0, len(expired), 0)
	for _, mapping := range expired {
		_ = mapping.Close()
	}
	return len(expired)
}

func (t *UDPTable) RetireEpoch(epoch int64) int {
	return t.retireWhere(func(key UDPKey) bool { return key.Epoch == epoch })
}

func (t *UDPTable) RetireNotEpoch(epoch int64) int {
	return t.retireWhere(func(key UDPKey) bool { return key.Epoch != epoch })
}

func (t *UDPTable) retireWhere(match func(UDPKey) bool) int {
	var retired []*UDPMapping
	t.mu.Lock()
	for key, el := range t.items {
		if match(key) {
			retired = append(retired, el.Value.(*UDPMapping))
			t.removeElementLocked(key, el)
		}
	}
	t.stats.setUDPMappings(t.order.Len())
	t.mu.Unlock()
	for _, mapping := range retired {
		_ = mapping.Close()
	}
	return len(retired)
}

func (t *UDPTable) Close() {
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return
	}
	t.closed = true
	var all []*UDPMapping
	for key, el := range t.items {
		all = append(all, el.Value.(*UDPMapping))
		t.removeElementLocked(key, el)
	}
	t.stats.setUDPMappings(0)
	t.mu.Unlock()
	for _, mapping := range all {
		_ = mapping.Close()
	}
}

func (t *UDPTable) removeMapping(mapping *UDPMapping) {
	t.mu.Lock()
	el, ok := t.items[mapping.key]
	if !ok {
		t.mu.Unlock()
		return
	}
	if el.Value.(*UDPMapping) != mapping {
		t.mu.Unlock()
		return
	}
	t.removeElementLocked(mapping.key, el)
	t.stats.setUDPMappings(t.order.Len())
	t.mu.Unlock()
}

func (t *UDPTable) removeElementLocked(key UDPKey, el *list.Element) {
	t.order.Remove(el)
	delete(t.items, key)
}
