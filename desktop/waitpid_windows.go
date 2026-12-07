//go:build windows

package main

import (
	"time"

	"golang.org/x/sys/windows"
)

func waitForPID(pid int, timeout time.Duration) {
	if pid <= 0 {
		return
	}
	h, err := windows.OpenProcess(windows.SYNCHRONIZE, false, uint32(pid))
	if err != nil {
		return
	}
	defer windows.CloseHandle(h)
	ms := uint32(timeout.Milliseconds())
	if ms == 0 {
		ms = 1
	}
	_, _ = windows.WaitForSingleObject(h, ms)
}
