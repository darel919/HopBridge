package core_test

import (
	"context"
	"errors"
	"net"
	"testing"

	"github.com/darel919/HopBridge/datapath/core"
)

func TestEpochFencingAndBlock(t *testing.T) {
	dialer := &pipeDialer{}
	engine := core.NewEngine(core.Config{VPNRequired: true, Dial: dialer.dial})
	defer engine.Close()

	relayEnd, testEnd := net.Pipe()
	defer testEnd.Close()
	if err := engine.RelayTCP(context.Background(), relayEnd, "tcp", "203.0.113.10:443", 1); !errors.Is(err, core.ErrStaleEpoch) {
		t.Fatalf("pre-route relayTCP = %v, want ErrStaleEpoch", err)
	}
	if dialer.callCount() != 0 {
		t.Fatalf("dialer called before route: %d", dialer.callCount())
	}

	if err := engine.SetRoute(1, 111); err != nil {
		t.Fatalf("SetRoute(1): %v", err)
	}
	client1, done1 := startRelayTCP(engine, 1)
	defer client1.Close()
	waitFor(t, "epoch1 active", func() bool { return engine.StatsSnapshot().ActiveTCP == 1 })
	if dialer.lastHandle() != 111 || dialer.lastEpoch() != 1 {
		t.Fatalf("dial handle/epoch = %d/%d, want 111/1", dialer.lastHandle(), dialer.lastEpoch())
	}

	if err := engine.Block(2); !errors.Is(err, core.ErrStaleEpoch) {
		t.Fatalf("Block(2) = %v, want ErrStaleEpoch", err)
	}
	if got := engine.StatsSnapshot().ActiveTCP; got != 1 {
		t.Fatalf("active after future block = %d, want 1", got)
	}

	if err := engine.SetRoute(2, 222); err != nil {
		t.Fatalf("SetRoute(2): %v", err)
	}
	_ = waitDone(t, "epoch1 flow closed by route advance", done1)
	waitFor(t, "epoch1 flow drained", func() bool { return engine.StatsSnapshot().ActiveTCP == 0 })

	callsBefore := dialer.callCount()
	relayEnd2, testEnd2 := net.Pipe()
	defer testEnd2.Close()
	if err := engine.RelayTCP(context.Background(), relayEnd2, "tcp", "203.0.113.10:443", 1); !errors.Is(err, core.ErrStaleEpoch) {
		t.Fatalf("stale relayTCP = %v, want ErrStaleEpoch", err)
	}
	if dialer.callCount() != callsBefore {
		t.Fatalf("dialer called for stale epoch: %d -> %d", callsBefore, dialer.callCount())
	}

	client2, done2 := startRelayTCP(engine, 2)
	defer client2.Close()
	waitFor(t, "epoch2 active", func() bool { return engine.StatsSnapshot().ActiveTCP == 1 })
	if dialer.lastHandle() != 222 || dialer.lastEpoch() != 2 {
		t.Fatalf("dial handle/epoch = %d/%d, want 222/2", dialer.lastHandle(), dialer.lastEpoch())
	}

	if err := engine.Block(2); err != nil {
		t.Fatalf("Block(2): %v", err)
	}
	_ = waitDone(t, "epoch2 flow closed by block", done2)
	waitFor(t, "epoch2 flow drained", func() bool { return engine.StatsSnapshot().ActiveTCP == 0 })

	relayEnd3, testEnd3 := net.Pipe()
	defer testEnd3.Close()
	if err := engine.RelayTCP(context.Background(), relayEnd3, "tcp", "203.0.113.10:443", 2); !errors.Is(err, core.ErrBlocked) {
		t.Fatalf("blocked relayTCP = %v, want ErrBlocked", err)
	}

	if err := engine.SetRoute(2, 333); !errors.Is(err, core.ErrStaleEpoch) {
		t.Fatalf("replay SetRoute(2) = %v, want ErrStaleEpoch", err)
	}
	if err := engine.SetRoute(3, 0); !errors.Is(err, core.ErrUnboundHandle) {
		t.Fatalf("SetRoute(3, 0) = %v, want ErrUnboundHandle", err)
	}
	relayEnd4, testEnd4 := net.Pipe()
	defer testEnd4.Close()
	if err := engine.RelayTCP(context.Background(), relayEnd4, "tcp", "203.0.113.10:443", 2); !errors.Is(err, core.ErrBlocked) {
		t.Fatalf("relayTCP after failed unbound setRoute = %v, want ErrBlocked", err)
	}

	if err := engine.SetRoute(3, 333); err != nil {
		t.Fatalf("SetRoute(3, 333): %v", err)
	}
	client3, done3 := startRelayTCP(engine, 3)
	defer client3.Close()
	waitFor(t, "epoch3 active", func() bool { return engine.StatsSnapshot().ActiveTCP == 1 })
	if err := engine.Block(3); err != nil {
		t.Fatalf("Block(3): %v", err)
	}
	_ = waitDone(t, "epoch3 flow closed by block", done3)
}

func TestSetRouteRejectsZeroHandleWhenVPNRequired(t *testing.T) {
	engine := core.NewEngine(core.Config{VPNRequired: true, Dial: (&pipeDialer{}).dial})
	defer engine.Close()
	if err := engine.SetRoute(1, 0); !errors.Is(err, core.ErrUnboundHandle) {
		t.Fatalf("SetRoute(1, 0) = %v, want ErrUnboundHandle", err)
	}
	epoch, handle, blocked := engine.CurrentRoute()
	if epoch != 0 || handle != 0 || !blocked {
		t.Fatalf("route = epoch %d handle %d blocked %v, want 0/0/true", epoch, handle, blocked)
	}
}

func TestSetRouteAllowsZeroHandleWhenDirectAllowed(t *testing.T) {
	dialer := &pipeDialer{}
	engine := core.NewEngine(core.Config{VPNRequired: false, Dial: dialer.dial})
	defer engine.Close()
	if err := engine.SetRoute(1, 0); err != nil {
		t.Fatalf("SetRoute(1, 0): %v", err)
	}
	clientTest, done := startRelayTCP(engine, 1)
	defer clientTest.Close()
	waitFor(t, "direct flow active", func() bool { return engine.StatsSnapshot().ActiveTCP == 1 })
	if dialer.lastHandle() != 0 {
		t.Fatalf("dial handle = %d, want 0", dialer.lastHandle())
	}
	if err := engine.Block(1); err != nil {
		t.Fatalf("Block(1): %v", err)
	}
	_ = waitDone(t, "direct flow closed", done)
}
