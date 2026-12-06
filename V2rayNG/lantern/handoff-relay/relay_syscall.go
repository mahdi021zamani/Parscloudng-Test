package handoff

import "syscall"

// Keep these syscall adapters in a GOOS-neutral filename: Go's Android
// target uses GOOS=android, so a _linux.go filename would be omitted from
// the Android sidecar build even though Android provides these Unix APIs.
func syscallParseSocketControlMessage(oob []byte) ([]syscall.SocketControlMessage, error) {
	return syscall.ParseSocketControlMessage(oob)
}

func syscallParseUnixRights(message *syscall.SocketControlMessage) ([]int, error) {
	return syscall.ParseUnixRights(message)
}

func syscallClose(fd int) error {
	return syscall.Close(fd)
}
