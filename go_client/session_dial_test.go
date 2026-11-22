package main

import (
	"context"
	"net"
	"sync/atomic"
	"testing"
	"time"
)

type countingCloser struct {
	closed atomic.Int32
}

func (c *countingCloser) Close() error {
	c.closed.Add(1)
	return nil
}

func TestWrapCancelCloserUnregistersCallbackOnClose(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	raw := &countingCloser{}
	wrapped := wrapCancelCloser(ctx, raw)

	if err := wrapped.Close(); err != nil {
		t.Fatalf("Close returned error: %v", err)
	}
	if err := wrapped.Close(); err != nil {
		t.Fatalf("second Close returned error: %v", err)
	}
	cancel()
	time.Sleep(20 * time.Millisecond)

	if got := raw.closed.Load(); got != 1 {
		t.Fatalf("underlying Close count = %d, want 1", got)
	}
}

func TestDialTURNConnTCPAndCancelUnblocksRead(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen tcp: %v", err)
	}
	defer ln.Close()

	accepted := make(chan net.Conn, 1)
	go func() {
		if c, acceptErr := ln.Accept(); acceptErr == nil {
			accepted <- c
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	pconn, closer, err := dialTURNConn(ctx, ln.Addr().String(), true)
	if err != nil {
		t.Fatalf("dialTURNConn tcp failed: %v", err)
	}
	defer closer.Close()

	if _, isUDP := pconn.(*connectedUDPConn); isUDP {
		t.Fatal("expected TCP STUNConn, got UDP fallback")
	}

	readErrCh := make(chan error, 1)
	go func() {
		buf := make([]byte, 64)
		_, _, readErr := pconn.ReadFrom(buf)
		readErrCh <- readErr
	}()

	time.Sleep(25 * time.Millisecond)
	cancel()

	select {
	case readErr := <-readErrCh:
		if readErr == nil {
			t.Fatal("expected ReadFrom error after ctx cancel")
		}
	case <-time.After(time.Second):
		t.Fatal("blocked ReadFrom did not unblock on ctx cancel")
	}

	select {
	case srv := <-accepted:
		_ = srv.Close()
	default:
	}
}

func TestDialTURNConnTCPFallsBackToUDPWhenRefused(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen tcp: %v", err)
	}
	closedAddr := ln.Addr().String()
	_ = ln.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	pconn, closer, err := dialTURNConn(ctx, closedAddr, true)
	if err != nil {
		t.Fatalf("dialTURNConn tcp fallback failed: %v", err)
	}
	defer closer.Close()

	if _, isUDP := pconn.(*connectedUDPConn); !isUDP {
		t.Fatalf("expected UDP fallback (*connectedUDPConn), got %T", pconn)
	}

	// Ensure cancellation also unblocks ReadFrom on the fallback UDP socket.
	readErrCh := make(chan error, 1)
	go func() {
		buf := make([]byte, 64)
		_, _, readErr := pconn.ReadFrom(buf)
		readErrCh <- readErr
	}()

	time.Sleep(25 * time.Millisecond)
	cancel()

	select {
	case readErr := <-readErrCh:
		if readErr == nil {
			t.Fatal("expected UDP ReadFrom error after ctx cancel")
		}
	case <-time.After(time.Second):
		t.Fatal("blocked UDP ReadFrom did not unblock on ctx cancel")
	}
}

func TestDialTURNConnTCPDoesNotFallbackWhenContextCancelled(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen tcp: %v", err)
	}
	closedAddr := ln.Addr().String()
	_ = ln.Close()

	ctx, cancel := context.WithCancel(context.Background())
	cancel()

	pconn, closer, err := dialTURNConn(ctx, closedAddr, true)
	if err == nil {
		if closer != nil {
			_ = closer.Close()
		}
		t.Fatalf("expected error on cancelled ctx, got %T", pconn)
	}
}

func TestArmShutdownWatchdogWithFires(t *testing.T) {
	fired := make(chan struct{})
	timer := armShutdownWatchdogWith(25*time.Millisecond, func() {
		close(fired)
	})
	defer timer.Stop()

	select {
	case <-fired:
	case <-time.After(time.Second):
		t.Fatal("shutdown watchdog callback did not fire")
	}
}
