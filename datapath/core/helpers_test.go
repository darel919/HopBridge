package core_test

import (
	"context"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/darel919/net2share/datapath/core"
)

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("timeout waiting for %s", what)
}

func waitDone(t *testing.T, what string, done <-chan error) error {
	t.Helper()
	select {
	case err := <-done:
		return err
	case <-time.After(3 * time.Second):
		t.Fatalf("timeout waiting for %s", what)
		return nil
	}
}

type pipeDialer struct {
	mu      sync.Mutex
	peers   []net.Conn
	calls   int
	handles []uint64
	epochs  []int64
	blockCh chan struct{}
	entered chan struct{}
}

func (d *pipeDialer) dial(ctx context.Context, network, address string, handle uint64, epoch int64) (net.Conn, error) {
	d.mu.Lock()
	d.calls++
	d.handles = append(d.handles, handle)
	d.epochs = append(d.epochs, epoch)
	d.mu.Unlock()
	if d.entered != nil {
		select {
		case d.entered <- struct{}{}:
		default:
		}
	}
	if d.blockCh != nil {
		select {
		case <-d.blockCh:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	a, b := net.Pipe()
	d.mu.Lock()
	d.peers = append(d.peers, b)
	d.mu.Unlock()
	return a, nil
}

func (d *pipeDialer) callCount() int {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.calls
}

func (d *pipeDialer) lastHandle() uint64 {
	d.mu.Lock()
	defer d.mu.Unlock()
	if len(d.handles) == 0 {
		return 0
	}
	return d.handles[len(d.handles)-1]
}

func (d *pipeDialer) lastEpoch() int64 {
	d.mu.Lock()
	defer d.mu.Unlock()
	if len(d.epochs) == 0 {
		return 0
	}
	return d.epochs[len(d.epochs)-1]
}

func (d *pipeDialer) peer(i int) net.Conn {
	d.mu.Lock()
	defer d.mu.Unlock()
	if i < 0 || i >= len(d.peers) {
		return nil
	}
	return d.peers[i]
}

func (d *pipeDialer) closePeers() {
	d.mu.Lock()
	peers := append([]net.Conn(nil), d.peers...)
	d.mu.Unlock()
	for _, peer := range peers {
		_ = peer.Close()
	}
}

type fakeClock struct {
	mu sync.Mutex
	t  time.Time
}

func newFakeClock() *fakeClock {
	return &fakeClock{t: time.Unix(1700000000, 0)}
}

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *fakeClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
}

type recordedWrite struct {
	payload string
	addr    netip.AddrPort
}

type fakePacketConn struct {
	incoming  chan packetIn
	closedCh  chan struct{}
	closeOnce sync.Once
	isClosed  atomic.Bool
	mu        sync.Mutex
	writes    []recordedWrite
}

type packetIn struct {
	payload []byte
	src     netip.AddrPort
}

func newFakePacketConn() *fakePacketConn {
	return &fakePacketConn{
		incoming: make(chan packetIn, 16),
		closedCh: make(chan struct{}),
	}
}

func (f *fakePacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	select {
	case pkt := <-f.incoming:
		n := copy(p, pkt.payload)
		return n, net.UDPAddrFromAddrPort(pkt.src), nil
	case <-f.closedCh:
		return 0, nil, net.ErrClosed
	}
}

func (f *fakePacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	if f.isClosed.Load() {
		return 0, net.ErrClosed
	}
	ap := netip.AddrPort{}
	if udpAddr, ok := addr.(*net.UDPAddr); ok && udpAddr != nil {
		ap = udpAddr.AddrPort()
	}
	f.mu.Lock()
	f.writes = append(f.writes, recordedWrite{payload: string(p), addr: ap})
	f.mu.Unlock()
	return len(p), nil
}

func (f *fakePacketConn) Close() error {
	f.isClosed.Store(true)
	f.closeOnce.Do(func() { close(f.closedCh) })
	return nil
}

func (f *fakePacketConn) LocalAddr() net.Addr {
	return &net.UDPAddr{IP: net.IPv4zero, Port: 12345}
}

func (f *fakePacketConn) SetDeadline(time.Time) error      { return nil }
func (f *fakePacketConn) SetReadDeadline(time.Time) error  { return nil }
func (f *fakePacketConn) SetWriteDeadline(time.Time) error { return nil }

func (f *fakePacketConn) Push(payload string, src netip.AddrPort) {
	select {
	case f.incoming <- packetIn{payload: []byte(payload), src: src}:
	case <-f.closedCh:
	}
}

func (f *fakePacketConn) recordedWrites() []recordedWrite {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]recordedWrite(nil), f.writes...)
}

func addrPort(ip string, port uint16) netip.AddrPort {
	return netip.AddrPortFrom(netip.MustParseAddr(ip), port)
}

func startRelayTCP(engine *core.Engine, epoch int64) (net.Conn, <-chan error) {
	relayEnd, testEnd := net.Pipe()
	done := make(chan error, 1)
	go func() {
		done <- engine.RelayTCP(context.Background(), relayEnd, "tcp", "203.0.113.10:443", epoch)
	}()
	return testEnd, done
}
