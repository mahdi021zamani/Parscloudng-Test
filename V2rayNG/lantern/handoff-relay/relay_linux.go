package handoff

import (
	"syscall"
)

func syscallParseSocketControlMessage(oob []byte) ([]syscall.SocketControlMessage, error) {
	return syscall.ParseSocketControlMessage(oob)
}

func syscallParseUnixRights(message *syscall.SocketControlMessage) ([]int, error) {
	return syscall.ParseUnixRights(message)
}

func syscallClose(fd int) error {
	return syscall.Close(fd)
}
