//go:build !windows

package core

import (
	"os/exec"
	"syscall"
	"time"
)

const exeSuffix = ""

// hideConsole puts the core into its own process group: it stops receiving
// the app's terminal signals (Ctrl+C) and can be killed as a group later.
func hideConsole(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
}

// configureCoreShutdown overrides exec.CommandContext's default immediate
// SIGKILL with a graceful SIGTERM to the process group and a 3s WaitDelay
// escalation. sing-box needs that window to tear down auto_route (ip rule,
// nftables table, systemd-resolved DNS) cleanly instead of leaving stale
// routing rules behind.
func configureCoreShutdown(cmd *exec.Cmd) {
	cmd.WaitDelay = 3 * time.Second
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return nil
		}
		if err := syscall.Kill(-cmd.Process.Pid, syscall.SIGTERM); err == nil {
			return nil
		}
		return cmd.Process.Signal(syscall.SIGTERM)
	}
}
