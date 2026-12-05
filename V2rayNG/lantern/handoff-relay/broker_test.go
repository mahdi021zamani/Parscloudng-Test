package handoff

import (
	"bufio"
	"context"
	"fmt"
	"os"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestBrokerServesRepeatedRequestsOnOneConnection(t *testing.T) {
	sidecar, app := unixPair(t)
	broker := NewBroker()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	serveDone := make(chan error, 1)
	go func() { serveDone <- broker.Serve(ctx, sidecar) }()

	appDone := make(chan error, 1)
	go func() {
		reader := bufio.NewReader(app)
		for i := 0; i < 2; i++ {
			line, err := reader.ReadString('\n')
			if err != nil {
				appDone <- err
				return
			}
			if !strings.HasPrefix(line, "OPEN ") {
				appDone <- fmt.Errorf("unexpected request %q", line)
				return
			}
			source, err := os.Open("/dev/null")
			if err != nil {
				appDone <- err
				return
			}
			_, _, writeErr := app.WriteMsgUnix([]byte("OK 41\n"), syscall.UnixRights(int(source.Fd())), nil)
			_ = source.Close()
			if writeErr != nil {
				appDone <- writeErr
				return
			}
		}
		appDone <- nil
	}()

	for i := 0; i < 2; i++ {
		file, err := broker.Request([]byte(`{"mtu":1500}`), 3*time.Second)
		if err != nil {
			t.Fatalf("request %d failed: %v", i+1, err)
		}
		if _, err := file.Stat(); err != nil {
			t.Fatalf("request %d received an unusable descriptor: %v", i+1, err)
		}
		_ = file.Close()
	}
	if err := <-appDone; err != nil {
		t.Fatal(err)
	}
	cancel()
	_ = sidecar.Close()
	select {
	case err := <-serveDone:
		if err == nil && err != context.Canceled {
			t.Fatalf("unexpected Serve result: %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Serve did not stop after the connection closed")
	}
}

func TestBrokerRequestTimesOutWithoutAnAppConnection(t *testing.T) {
	broker := NewBroker()
	defer broker.Close()
	_, err := broker.Request([]byte("{}"), 25*time.Millisecond)
	if err == nil || !strings.Contains(err.Error(), "timed out") {
		t.Fatalf("expected a bounded request timeout, got %v", err)
	}
}

func TestBrokerRejectsConcurrentServeConnections(t *testing.T) {
	sidecar, app := unixPair(t)
	otherSidecar, otherApp := unixPair(t)
	defer otherSidecar.Close()
	defer otherApp.Close()
	broker := NewBroker()
	defer broker.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	started := make(chan error, 1)
	go func() { started <- broker.Serve(ctx, sidecar) }()
	// Wait until the first Serve call has claimed the single-connection slot.
	deadline := time.Now().Add(time.Second)
	for !broker.serving.Load() && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if !broker.serving.Load() {
		t.Fatal("first Serve call did not start")
	}
	if err := broker.Serve(ctx, otherSidecar); err == nil || !strings.Contains(err.Error(), "already being served") {
		t.Fatalf("expected concurrent Serve rejection, got %v", err)
	}
	cancel()
	_ = sidecar.Close()
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("first Serve call did not stop")
	}
	_ = app.Close()
}
