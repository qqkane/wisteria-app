//go:build !windows

package core

import (
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

// TestLinuxShortcutsAndAutostart lives in a !windows file: it references the
// XDG autostart path helper, which does not exist on Windows, and the test
// must not break `go test ./...` compilation there (the Windows bundle job
// builds and tests this package).
func TestLinuxShortcutsAndAutostart(t *testing.T) {
	if runtime.GOOS != "linux" {
		t.Skip("Linux XDG autostart and desktop shortcuts")
	}
	tmp := t.TempDir()
	t.Setenv("XDG_CONFIG_HOME", filepath.Join(tmp, "config"))
	t.Setenv("XDG_DATA_HOME", filepath.Join(tmp, "share"))
	t.Setenv("HOME", tmp)
	if err := os.MkdirAll(filepath.Join(tmp, "Desktop"), 0o755); err != nil {
		t.Fatal(err)
	}

	if err := SetAutostart(true); err != nil {
		t.Fatalf("SetAutostart(true): %v", err)
	}
	if !AutostartEnabled() {
		t.Fatal("AutostartEnabled() should be true")
	}
	// The entry must carry the fields the login session actually needs:
	// a valid Exec, TryExec for missing-target detection, a registered
	// category and the WM class Wails really uses (the executable name).
	entryPath, err := autostartFile()
	if err != nil {
		t.Fatal(err)
	}
	entry, err := os.ReadFile(entryPath)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"Exec=", "TryExec=", "StartupWMClass=WisteriaDesktop", "Categories=Network;", "X-GNOME-Autostart-enabled=true"} {
		if !strings.Contains(string(entry), want) {
			t.Fatalf("autostart entry missing %q:\n%s", want, entry)
		}
	}
	if strings.Contains(string(entry), "VPN;") {
		t.Fatalf("Categories must not contain the unregistered VPN value:\n%s", entry)
	}
	if err := SetAutostart(false); err != nil {
		t.Fatalf("SetAutostart(false): %v", err)
	}
	if AutostartEnabled() {
		t.Fatal("AutostartEnabled() should be false after disable")
	}
	// A user-disabled entry still exists on disk; Hidden=true must count as
	// disabled, or the app would re-enable login start behind the user's back.
	if err := os.WriteFile(entryPath, []byte("[Desktop Entry]\nType=Application\nHidden=true\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if AutostartEnabled() {
		t.Fatal("Hidden=true entry must count as disabled")
	}
	_ = os.Remove(entryPath)

	deskPath, err := InstallLinuxShortcuts(true)
	if err != nil {
		t.Fatalf("InstallLinuxShortcuts(true): %v", err)
	}
	if _, err := os.Stat(deskPath); err != nil {
		t.Fatalf("desktop shortcut missing at %s: %v", deskPath, err)
	}
	menuPath := filepath.Join(tmp, "share", "applications", "wisteria-desktop.desktop")
	data, err := os.ReadFile(menuPath)
	if err != nil {
		t.Fatalf("menu shortcut missing at %s: %v", menuPath, err)
	}
	if !strings.Contains(string(data), "Icon=wisteria-desktop") {
		t.Fatalf("desktop entry missing Icon field:\n%s", string(data))
	}
}
