package handoff

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"sync/atomic"
	"time"
)

var (
	ErrBrokerClosed = errors.New("TUN handoff broker is closed")
	ErrNoListener   = errors.New("TUN handoff request timed out waiting for the Android app")
)

const defaultQueueCapacity = 4

type brokerReply struct {
	file *os.File
	err  error
}

type brokerRequest struct {
	payload  []byte
	deadline time.Time
	reply    chan brokerReply
}

// Broker connects Radiance's engine-driven OpenTun callback to one
// long-lived Android app connection. Requests are serialized on that
// connection; a replacement app connection may call Serve again after a
// previous connection has ended.
type Broker struct {
	requests chan *brokerRequest
	done     chan struct{}
	closed   atomic.Bool
	serving  atomic.Bool
}

func NewBroker() *Broker {
	return &Broker{
		requests: make(chan *brokerRequest, defaultQueueCapacity),
		done:     make(chan struct{}),
	}
}

// Request queues one engine OPEN payload and waits for the Android-owned TUN
// descriptor. The returned file owns the received descriptor; its caller
// must close it only after the engine has stopped using the TUN.
func (b *Broker) Request(payload []byte, timeout time.Duration) (*os.File, error) {
	if b == nil || b.closed.Load() {
		return nil, ErrBrokerClosed
	}
	if timeout <= 0 {
		return nil, fmt.Errorf("timeout must be positive")
	}
	if len(payload) == 0 || len(payload) > 64*1024 {
		return nil, fmt.Errorf("OPEN payload length is invalid")
	}
	for _, value := range payload {
		if value == '\r' || value == '\n' {
			return nil, fmt.Errorf("OPEN payload must be a single line")
		}
	}

	deadline := time.Now().Add(timeout)
	req := &brokerRequest{
		payload:  append([]byte(nil), payload...),
		deadline: deadline,
		reply:    make(chan brokerReply),
	}
	timer := time.NewTimer(time.Until(deadline))
	defer timer.Stop()

	select {
	case b.requests <- req:
	case <-timer.C:
		return nil, ErrNoListener
	case <-b.done:
		return nil, ErrBrokerClosed
	}

	select {
	case result := <-req.reply:
		return result.file, result.err
	case <-timer.C:
		return nil, fmt.Errorf("Android did not answer the TUN request before its deadline")
	case <-b.done:
		return nil, ErrBrokerClosed
	}
}

// Serve handles sequential OPEN requests for the lifetime of conn. It
// returns on connection failure; callers may accept a fresh app connection
// and call Serve again. The response channel is unbuffered so a descriptor
// cannot be orphaned if the waiting engine request has already timed out.
func (b *Broker) Serve(ctx context.Context, conn *net.UnixConn) error {
	if b == nil || b.closed.Load() {
		return ErrBrokerClosed
	}
	if conn == nil {
		return fmt.Errorf("nil handoff connection")
	}
	if !b.serving.CompareAndSwap(false, true) {
		return fmt.Errorf("a TUN handoff connection is already being served")
	}
	defer b.serving.Store(false)

	for {
		var req *brokerRequest
		select {
		case req = <-b.requests:
		case <-ctx.Done():
			return ctx.Err()
		case <-b.done:
			return ErrBrokerClosed
		}

		remaining := time.Until(req.deadline)
		if remaining <= 0 {
			continue // the engine caller already timed out while queued
		}
		file, err := RelayOne(conn, req.payload, remaining)
		reply := brokerReply{file: file, err: err}

		timer := time.NewTimer(time.Until(req.deadline))
		delivered := false
		select {
		case req.reply <- reply:
			delivered = true
		case <-timer.C:
		case <-ctx.Done():
			if !timer.Stop() && file != nil {
				_ = file.Close()
			} else if file != nil {
				_ = file.Close()
			}
			return ctx.Err()
		case <-b.done:
			if !timer.Stop() && file != nil {
				_ = file.Close()
			} else if file != nil {
				_ = file.Close()
			}
			return ErrBrokerClosed
		}
		timer.Stop()
		if !delivered && file != nil {
			_ = file.Close()
		}
		if err != nil {
			return err
		}
	}
}

// Close stops the broker and releases callers waiting for a request or reply.
// The active Serve call should be paired with closing its connection so a
// blocking socket operation is interrupted promptly.
func (b *Broker) Close() {
	if b == nil || !b.closed.CompareAndSwap(false, true) {
		return
	}
	close(b.done)
}
