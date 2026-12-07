package main

import (
	"strconv"
	"strings"
)

// parseWaitPID extracts a positive parent PID from --wait-pid=<pid> (or
// --wait-pid <pid>) so a relaunched instance can wait for the previous
// instance to release SingleInstanceLock before wails.Run starts.
func parseWaitPID(args []string) int {
	for i := 0; i < len(args); i++ {
		a := args[i]
		if v, ok := strings.CutPrefix(a, "--wait-pid="); ok {
			if n, err := strconv.Atoi(strings.TrimSpace(v)); err == nil && n > 0 {
				return n
			}
			return 0
		}
		if a == "--wait-pid" && i+1 < len(args) {
			if n, err := strconv.Atoi(strings.TrimSpace(args[i+1])); err == nil && n > 0 {
				return n
			}
			return 0
		}
	}
	return 0
}
