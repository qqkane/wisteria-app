//go:build !windows

package core

import (
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestTunGrantHintRoot(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("running as root; the hint path is unreachable")
	}
	// The hint text must name the exact setcap command.
	_, err := tunGrantHint("/opt/sing-box/sing-box")
	if err == nil {
		t.Fatal("non-root without capability must produce a hint")
	}
	if !strings.Contains(err.Error(), "sudo setcap cap_net_admin=+ep /opt/sing-box/sing-box") {
		t.Fatalf("hint lacks the setcap command: %v", err)
	}
}

func TestBinaryHasCapNetAdmin(t *testing.T) {
	if _, err := exec.LookPath("getcap"); err != nil {
		t.Skip("getcap not installed")
	}
	// A binary we just created carries no file capabilities.
	plain := filepath.Join(t.TempDir(), "plain")
	if err := os.WriteFile(plain, []byte("#!/bin/sh\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	if binaryHasCapNetAdmin(plain) {
		t.Fatal("freshly created binary must not report cap_net_admin")
	}
}

func TestGetcapEffectiveCapNetAdmin(t *testing.T) {
	if !getcapHasEffectiveCapNetAdmin("/usr/bin/sing-box cap_net_admin=ep\n") {
		t.Fatal("cap_net_admin=ep must pass")
	}
	if !getcapHasEffectiveCapNetAdmin("/usr/bin/sing-box cap_net_admin+ep\n") {
		t.Fatal("cap_net_admin+ep must pass")
	}
	if getcapHasEffectiveCapNetAdmin("/usr/bin/sing-box cap_net_admin=p\n") {
		t.Fatal("permitted-only cap_net_admin=p must NOT pass")
	}
	if getcapHasEffectiveCapNetAdmin("/usr/bin/sing-box cap_net_admin=ip\n") {
		t.Fatal("permitted+inherited without effective must NOT pass")
	}
}

func TestResolvedStubAndRouteHelpers(t *testing.T) {
	if !resolvConfUsesResolvedStub("# comment\nnameserver 127.0.0.53\n") {
		t.Fatal("expected 127.0.0.53 stub detection")
	}
	if resolvConfUsesResolvedStub("nameserver 8.8.8.8\n") {
		t.Fatal("non-stub resolv.conf must not match")
	}
	if !resolvectlHasDefaultRoute("Link 4 (wisteria0)\n     DNS Domain: ~.\n     Default Route: yes\n") {
		t.Fatal("expected Default Route: yes to match")
	}
	if resolvectlHasDefaultRoute("Link 4 (wisteria0)\n     Default Route: no\n") {
		t.Fatal("Default Route: no must not match")
	}
}
