package handoff

import (
	"bufio"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

func unixPair(t *testing.T) (*net.UnixConn, *net.UnixConn) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "handoff.sock")
	addr := &net.UnixAddr{Name: path, Net: "unix"}
	listener, err := net.ListenUnix("unix", addr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	accepted := make(chan *net.UnixConn, 1)
	errs := make(chan error, 1)
	go func() {
		conn, err := listener.AcceptUnix()
		if err != nil {
			errs <- err
			return
		}
		accepted <- conn
	}()
	client, err := net.DialUnix("unix", nil, addr)
	if err != nil {
		t.Fatal(err)
	}
	var server *net.UnixConn
	select {
	case server = <-accepted:
	case err := <-errs:
		t.Fatal(err)
	case <-time.After(2 * time.Second):
		t.Fatal("timed out accepting test socket")
	}
	t.Cleanup(func() { _ = client.Close(); _ = server.Close() })
	return client, server
}

func TestRelayOneTransfersActualDescriptor(t *testing.T) {
	sidecar, app := unixPair(t)
	result := make(chan *os.File, 1)
	errors := make(chan error, 1)
	go func() {
		file, err := RelayOne(sidecar, []byte(`{"mtu":1500}`), 2*time.Second)
		if err != nil {
			errors <- err
			return
		}
		result <- file
	}()

	reader := bufio.NewReader(app)
	request, err := reader.ReadString('\n')
	if err != nil {
		t.Fatal(err)
	}
	if request != "OPEN {\"mtu\":1500}\n" {
		t.Fatalf("unexpected OPEN request: %q", request)
	}
	source, err := os.Open("/dev/null")
	if err != nil {
		t.Fatal(err)
	}
	defer source.Close()
	rights := syscall.UnixRights(int(source.Fd()))
	if _, _, err := app.WriteMsgUnix([]byte("OK 17\n"), rights, nil); err != nil {
		t.Fatal(err)
	}
	select {
	case file := <-result:
		defer file.Close()
		if _, err := file.Stat(); err != nil {
			t.Fatalf("received descriptor is not usable: %v", err)
		}
	case err := <-errors:
		t.Fatal(err)
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for transferred descriptor")
	}
}

func TestRelayOneRejectsReplyWithoutDescriptor(t *testing.T) {
	sidecar, app := unixPair(t)
	done := make(chan error, 1)
	go func() {
		_, err := RelayOne(sidecar, []byte("{}"), 2*time.Second)
		done <- err
	}()
	if _, err := bufio.NewReader(app).ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	if _, err := app.Write([]byte("OK 3\n")); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err == nil || !strings.Contains(err.Error(), "exactly one") {
		t.Fatalf("expected missing-fd error, got %v", err)
	}
}

func TestRelayOnePropagatesAndroidError(t *testing.T) {
	sidecar, app := unixPair(t)
	done := make(chan error, 1)
	go func() {
		_, err := RelayOne(sidecar, []byte("{}"), 2*time.Second)
		done <- err
	}()
	if _, err := bufio.NewReader(app).ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	if _, err := app.Write([]byte("ERR TUN_ESTABLISH_FAILED\n")); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err == nil || !strings.Contains(err.Error(), "TUN_ESTABLISH_FAILED") {
		t.Fatalf("expected Android error to propagate, got %v", err)
	}
}

func TestRelayOneRejectsMultilinePayload(t *testing.T) {
	sidecar, _ := unixPair(t)
	if _, err := RelayOne(sidecar, []byte("{}\nOPEN {}"), time.Second); err == nil {
		t.Fatal("expected multiline payload to be rejected")
	}
}
