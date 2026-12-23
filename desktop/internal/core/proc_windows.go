//go:build windows

package core

import (
	"os/exec"
	"syscall"
	"time"
)

const exeSuffix = ".exe"

// hideConsole keeps the core processes invisible: no flashing conhost window.
const createNoWindow = 0x08000000

func hideConsole(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: createNoWindow}
}

// configureCoreShutdown bounds pipe drainage after process termination so
// cmd.Wait cannot hang indefinitely on inherited handles.
func configureCoreShutdown(cmd *exec.Cmd) {
	cmd.WaitDelay = 3 * time.Second
}
