package core_test

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"testing"

	"github.com/darel919/net2share/datapath/core"
)

func TestEnginePendingBound(t *testing.T) {
	release := make(chan struct{})
	dialer := &pipeDialer{blockCh: release, entered: make(chan struct{}, 16)}
	engine := core.NewEngine(core.Config{
		VPNRequired: false,
		PendingTCP:  2,
		ActiveTCP:   10,
		Dial:        dialer.dial,
	})
	defer engine.Close()
	if err := engine.SetRoute(1, 777); err != nil {
		t.Fatalf("SetRoute: %v", err)
	}

	dones := make([]<-chan error, 0, 2)
	clients := make([]net.Conn, 0, 2)
	for i := 0; i < 2; i++ {
		relayEnd, testEnd := net.Pipe()
		clients = append(clients, testEnd)
		done := make(chan error, 1)
		dones = append(dones, done)
		go func(end net.Conn, ch chan<- error) {
			ch <- engine.RelayTCP(context.Background(), end, "tcp", "203.0.113.10:443", 1)
		}(relayEnd, done)
	}
	for i := 0; i < 2; i++ {
		expected := i + 1
		waitFor(t, "dial entered", func() bool { return dialer.callCount() >= expected })
	}

	relayEnd, testEnd := net.Pipe()
	defer testEnd.Close()
	err := engine.RelayTCP(context.Background(), relayEnd, "tcp", "203.0.113.10:443", 1)
	if !errors.Is(err, core.ErrPendingFull) {
		t.Fatalf("third relayTCP = %v, want ErrPendingFull", err)
	}
	if got := engine.StatsSnapshot().TCPRejectedPending; got != 1 {
		t.Fatalf("TCPRejectedPending = %d, want 1", got)
	}

	close(release)
	waitFor(t, "both flows active", func() bool {
		return engine.StatsSnapshot().ActiveTCP == 2
	})
	for _, client := range clients {
		_ = client.Close()
	}
	dialer.closePeers()
	for _, done := range dones {
		_ = waitDone(t, "pending relay finish", done)
	}
}

func TestEngineActiveBound(t *testing.T) {
	dialer := &pipeDialer{}
	engine := core.NewEngine(core.Config{
		VPNRequired: false,
		PendingTCP:  10,
		ActiveTCP:   1,
		Dial:        dialer.dial,
	})
	defer engine.Close()
	if err := engine.SetRoute(1, 777); err != nil {
		t.Fatalf("SetRoute: %v", err)
	}

	clientTest, done := startRelayTCP(engine, 1)
	defer clientTest.Close()
	waitFor(t, "one active flow", func() bool {
		return engine.StatsSnapshot().ActiveTCP == 1
	})

	relayEnd, testEnd := net.Pipe()
	defer testEnd.Close()
	err := engine.RelayTCP(context.Background(), relayEnd, "tcp", "203.0.113.10:443", 1)
	if !errors.Is(err, core.ErrActiveFull) {
		t.Fatalf("second relayTCP = %v, want ErrActiveFull", err)
	}
	if got := engine.StatsSnapshot().TCPRejectedActive; got != 1 {
		t.Fatalf("TCPRejectedActive = %d, want 1", got)
	}

	_ = clientTest.Close()
	dialer.closePeers()
	_ = waitDone(t, "first relay finish", done)
	waitFor(t, "active drained", func() bool {
		return engine.StatsSnapshot().ActiveTCP == 0
	})
}

func TestEngineDestinationDenied(t *testing.T) {
	dialer := &pipeDialer{}
	engine := core.NewEngine(core.Config{
		VPNRequired:        false,
		Dial:               dialer.dial,
		DestinationAllowed: func(addr netip.Addr) bool { return addr.String() != "203.0.113.99" },
	})
	defer engine.Close()
	if err := engine.SetRoute(1, 777); err != nil {
		t.Fatalf("SetRoute: %v", err)
	}
	relayEnd, testEnd := net.Pipe()
	defer testEnd.Close()
	err := engine.RelayTCP(context.Background(), relayEnd, "tcp", "203.0.113.99:443", 1)
	if !errors.Is(err, core.ErrDestinationDenied) {
		t.Fatalf("relayTCP = %v, want ErrDestinationDenied", err)
	}
	if dialer.callCount() != 0 {
		t.Fatalf("dialer called %d times, want 0", dialer.callCount())
	}
	if got := engine.StatsSnapshot().RejectedDestination; got != 1 {
		t.Fatalf("RejectedDestination = %d, want 1", got)
	}
}
