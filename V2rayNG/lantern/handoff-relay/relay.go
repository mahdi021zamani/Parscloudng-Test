// Package handoff implements the app-facing half of the private Lantern TUN
// handoff protocol. It is intentionally independent of Radiance internals so
// the descriptor transport can be tested before sidecar integration.
package handoff

import (
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"time"
)

const maxReplyBytes = 256

// RelayOne sends one engine OPEN payload to the connected Android app and
// receives its response. The TUN descriptor must arrive as SCM_RIGHTS attached
// to the same Unix stream message as the OK line; the numeric fd is diagnostic
// text only and is never used as the received descriptor.
//
// The returned *os.File owns the received descriptor. The caller must close it
// after the engine has stopped using the TUN.
func RelayOne(conn *net.UnixConn, payload []byte, timeout time.Duration) (*os.File, error) {
	if conn == nil {
		return nil, fmt.Errorf("nil handoff connection")
	}
	if timeout <= 0 {
		return nil, fmt.Errorf("timeout must be positive")
	}
	if len(payload) == 0 || len(payload) > 64*1024 {
		return nil, fmt.Errorf("OPEN payload length is invalid")
	}
	if strings.ContainsAny(string(payload), "\r\n") {
		return nil, fmt.Errorf("OPEN payload must be a single line")
	}
	deadline := time.Now().Add(timeout)
	if err := conn.SetDeadline(deadline); err != nil {
		return nil, fmt.Errorf("set handoff deadline: %w", err)
	}
	defer conn.SetDeadline(time.Time{})

	request := append([]byte("OPEN "), payload...)
	request = append(request, '\n')
	if err := writeAll(conn, request); err != nil {
		return nil, fmt.Errorf("send OPEN request: %w", err)
	}

	data := make([]byte, maxReplyBytes)
	oob := make([]byte, 256)
	n, oobn, flags, _, err := conn.ReadMsgUnix(data, oob)
	if err != nil {
		return nil, fmt.Errorf("receive Android TUN reply: %w", err)
	}
	fds, parseErr := parseRights(oob[:oobn])
	if flags&(0x08|0x20) != 0 { // MSG_CTRUNC | MSG_TRUNC on Linux.
		closeFDs(fds)
		return nil, fmt.Errorf("Android TUN reply was truncated")
	}
	if parseErr != nil {
		closeFDs(fds)
		return nil, parseErr
	}
	line := string(data[:n])
	if n == 0 || !strings.HasSuffix(line, "\n") || strings.Count(line, "\n") != 1 || strings.ContainsRune(line, '\r') {
		closeFDs(fds)
		return nil, fmt.Errorf("malformed Android reply line")
	}
	line = strings.TrimSuffix(line, "\n")
	if strings.HasPrefix(line, "ERR ") {
		closeFDs(fds)
		code := strings.TrimPrefix(line, "ERR ")
		if !validToken(code) {
			return nil, fmt.Errorf("malformed Android error reply")
		}
		return nil, fmt.Errorf("Android rejected TUN request: %s", code)
	}
	if !strings.HasPrefix(line, "OK ") {
		closeFDs(fds)
		return nil, fmt.Errorf("unexpected Android reply")
	}
	diagnostic := strings.TrimPrefix(line, "OK ")
	if diagnostic == "" {
		closeFDs(fds)
		return nil, fmt.Errorf("missing diagnostic fd number")
	}
	if _, err := strconv.ParseUint(diagnostic, 10, 31); err != nil {
		closeFDs(fds)
		return nil, fmt.Errorf("invalid diagnostic fd number")
	}
	if len(fds) != 1 {
		closeFDs(fds)
		return nil, fmt.Errorf("Android reply must carry exactly one SCM_RIGHTS descriptor; got %d", len(fds))
	}
	file := os.NewFile(uintptr(fds[0]), "lantern-tun")
	if file == nil {
		closeFDs(fds)
		return nil, fmt.Errorf("could not wrap received TUN descriptor")
	}
	return file, nil
}

func writeAll(conn *net.UnixConn, data []byte) error {
	for len(data) > 0 {
		n, err := conn.Write(data)
		if err != nil {
			return err
		}
		if n == 0 {
			return fmt.Errorf("short write to handoff socket")
		}
		data = data[n:]
	}
	return nil
}

func parseRights(oob []byte) ([]int, error) {
	if len(oob) == 0 {
		return nil, nil
	}
	messages, err := syscallParseSocketControlMessage(oob)
	if err != nil {
		return nil, fmt.Errorf("parse SCM_RIGHTS control message: %w", err)
	}
	var fds []int
	for _, message := range messages {
		received, err := syscallParseUnixRights(&message)
		if err != nil {
			closeFDs(fds)
			return nil, fmt.Errorf("parse received descriptor rights: %w", err)
		}
		fds = append(fds, received...)
	}
	return fds, nil
}

func validToken(value string) bool {
	if len(value) == 0 || len(value) > 96 {
		return false
	}
	for _, r := range value {
		if !(r >= 'A' && r <= 'Z') && !(r >= '0' && r <= '9') && r != '_' {
			return false
		}
	}
	return true
}

func closeFDs(fds []int) {
	for _, fd := range fds {
		_ = syscallClose(fd)
	}
}
