package core_test

import (
	"context"
	"io"
	"net"
	"testing"
	"time"

	"github.com/darel919/net2share/datapath/core"
)

func TestRelayHalfCloseDrainsResponse(t *testing.T) {
	clientRelay, clientTest := tcpPair(t)
	upRelay, upTest := tcpPair(t)
	defer clientRelay.Close()
	defer clientTest.Close()
	defer upRelay.Close()
	defer upTest.Close()
	done := make(chan error, 1)
	go func() {
		done <- core.Relay(context.Background(), clientRelay, upRelay)
	}()

	writeDone := make(chan struct{})
	go func() {
		_, _ = clientTest.Write([]byte("request"))
		_ = clientTest.CloseWrite()
		close(writeDone)
	}()

	got, err := io.ReadAll(upTest)
	if err != nil {
		t.Fatalf("upstream read: %v", err)
	}
	if string(got) != "request" {
		t.Fatalf("upstream got %q, want request", got)
	}
	<-writeDone

	if _, err := upTest.Write([]byte("response")); err != nil {
		t.Fatalf("upstream write response: %v", err)
	}
	resp := make([]byte, len("response"))
	if _, err := io.ReadFull(clientTest, resp); err != nil {
		t.Fatalf("client read response: %v", err)
	}
	if string(resp) != "response" {
		t.Fatalf("client got %q, want response", resp)
	}

	_ = upTest.Close()
	if err := waitDone(t, "relay completion", done); err != nil {
		t.Fatalf("relay returned %v, want nil", err)
	}
	_ = clientTest.Close()
}

func TestRelayContextCancelClosesBoth(t *testing.T) {
	clientRelay, clientTest := net.Pipe()
	upRelay, upTest := net.Pipe()
	defer clientTest.Close()
	defer upTest.Close()

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		done <- core.Relay(ctx, clientRelay, upRelay)
	}()

	time.Sleep(20 * time.Millisecond)
	cancel()
	err := waitDone(t, "relay cancellation", done)
	if err == nil {
		t.Fatal("relay returned nil after cancel, want context error")
	}
}

func tcpPair(t *testing.T) (*net.TCPConn, *net.TCPConn) {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen tcp pair: %v", err)
	}
	defer listener.Close()
	accepted := make(chan *net.TCPConn, 1)
	go func() {
		conn, acceptErr := listener.Accept()
		if acceptErr == nil {
			accepted <- conn.(*net.TCPConn)
		}
	}()
	dialed, err := net.Dial("tcp", listener.Addr().String())
	if err != nil {
		t.Fatalf("dial tcp pair: %v", err)
	}
	server := <-accepted
	return dialed.(*net.TCPConn), server
}
