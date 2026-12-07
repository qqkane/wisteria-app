//go:build !windows

package core

// TUN without root: the sing-box helper needs CAP_NET_ADMIN to create the
// tun device and install auto_route. Two routes grant it: run the whole app
// as root, or give the sing-box binary the file capability once
// (setcap cap_net_admin=+ep) — the kernel then grants the capability to that
// binary no matter who launched it. Detection mirrors what the kernel will
// do, so the UI can offer the setcap route before the user reaches for sudo.

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

// capNetAdmin is the capability bit TUN setup needs (linux/capability.h).
const capNetAdmin = 12

// TunAvailable reports whether the sing-box helper can set up TUN right
// now: the process is root, or the binary carries cap_net_admin.
func TunAvailable(singbox string) bool {
	_, err := tunGrantHint(singbox)
	return err == nil
}

// tunDeviceAccessible reports whether /dev/net/tun exists and is writable.
func tunDeviceAccessible() error {
	f, err := os.OpenFile("/dev/net/tun", os.O_RDWR, 0)
	if err != nil {
		if os.IsNotExist(err) {
			return fmt.Errorf("TUN: отсутствует /dev/net/tun (в контейнере или ядре не загружен модуль tun)")
		}
		return fmt.Errorf("TUN: нет доступа к /dev/net/tun: %v", err)
	}
	_ = f.Close()
	return nil
}

// tunGrantHint returns "" when TUN can start, otherwise a human hint with
// the exact command that would grant the capability.
func tunGrantHint(singbox string) (string, error) {
	if os.Geteuid() == 0 {
		if err := tunDeviceAccessible(); err != nil {
			return "", err
		}
		return "", nil
	}
	if singbox != "" && binaryHasCapNetAdmin(singbox) {
		if err := tunDeviceAccessible(); err != nil {
			return "", err
		}
		return "", nil
	}
	target := singbox
	if target == "" {
		target = "<путь к sing-box>"
	}
	return "", fmt.Errorf("TUN требует права root либо capability на бинаре sing-box:\n  sudo setcap cap_net_admin=+ep %s\nпосле этого TUN работает без запуска приложения от root", target)
}

// binaryHasCapNetAdmin checks whether bin carries effective CAP_NET_ADMIN via
// `getcap` (if installed) or Linux `security.capability` xattr header.
func binaryHasCapNetAdmin(bin string) bool {
	if getcap, err := exec.LookPath("getcap"); err == nil {
		if out, err := exec.Command(getcap, bin).Output(); err == nil {
			if getcapHasEffectiveCapNetAdmin(string(out)) {
				return true
			}
		}
	}
	return xattrHasCapNetAdmin(bin)
}

// getcapHasEffectiveCapNetAdmin checks that getcap reports cap_net_admin in
// an effective capability clause (e.g. "cap_net_admin=ep" or "...+ep", not "=p").
func getcapHasEffectiveCapNetAdmin(out string) bool {
	txt := strings.ToLower(strings.TrimSpace(out))
	if txt == "" || !strings.Contains(txt, "cap_net_admin") {
		return false
	}
	for _, field := range strings.Fields(txt) {
		if !strings.Contains(field, "cap_net_admin") {
			continue
		}
		idx := strings.IndexAny(field, "=+")
		if idx < 0 {
			continue
		}
		ops := field[idx+1:]
		if strings.ContainsRune(ops, 'e') {
			return true
		}
	}
	return false
}

func xattrHasCapNetAdmin(bin string) bool {
	f, err := os.Open(bin)
	if err != nil {
		return false
	}
	defer f.Close()
	var buf [24]byte
	n, err := syscallGetxattr(int(f.Fd()), "security.capability", buf[:])
	if err != nil || n < 8 {
		return false
	}
	// VFS_CAP_REVISION_2/3: 4-byte magic/version + 4-byte permitted low bits.
	// Bit 0 of magicEtc (VFS_CAP_FLAGS_EFFECTIVE) must be set; permitted-only
	// (+p without +e) leaves CAP_NET_ADMIN inactive and TUN fails with EPERM.
	magicEtc := uint32(buf[0]) | uint32(buf[1])<<8 | uint32(buf[2])<<16 | uint32(buf[3])<<24
	if (magicEtc & 0x01) == 0 {
		return false
	}
	permittedLow := uint32(buf[4]) | uint32(buf[5])<<8 | uint32(buf[6])<<16 | uint32(buf[7])<<24
	return (permittedLow & (1 << capNetAdmin)) != 0
}

func resolvConfUsesResolvedStub(content string) bool {
	for _, line := range strings.Split(content, "\n") {
		fields := strings.Fields(line)
		if len(fields) >= 2 && fields[0] == "nameserver" && fields[1] == "127.0.0.53" {
			return true
		}
	}
	return false
}

func resolvectlHasDefaultRoute(out string) bool {
	for _, line := range strings.Split(strings.ToLower(out), "\n") {
		if strings.Contains(line, "default route:") {
			return strings.Contains(line, "yes")
		}
	}
	return false
}

// tunResolvedDNSWarning detects when systemd-resolved stub (127.0.0.53) is
// active on Linux without a default DNS route on the TUN adapter (typical when
// sing-box runs non-root via cap_net_admin=+ep and Polkit denies resolve1 D-Bus).
func tunResolvedDNSWarning(iface string) string {
	raw, err := os.ReadFile("/etc/resolv.conf")
	if err != nil || !resolvConfUsesResolvedStub(string(raw)) {
		return ""
	}
	resolvectl, err := exec.LookPath("resolvectl")
	if err != nil {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, resolvectl, "status", iface).Output()
	if err != nil {
		return ""
	}
	if resolvectlHasDefaultRoute(string(out)) {
		return ""
	}
	return fmt.Sprintf("ВНИМАНИЕ: systemd-resolved не направил DNS в %s — системный DNS может утекать мимо TUN (нужно правило Polkit для org.freedesktop.resolve1.* или запуск от root)", iface)
}

func syscallGetxattr(fd int, name string, dest []byte) (int, error) {
	p, err := syscall.BytePtrFromString(name)
	if err != nil {
		return 0, err
	}
	var ptr *byte
	if len(dest) > 0 {
		ptr = &dest[0]
	}
	r0, _, e1 := syscall.Syscall6(syscall.SYS_FGETXATTR, uintptr(fd), uintptr(unsafe.Pointer(p)), uintptr(unsafe.Pointer(ptr)), uintptr(len(dest)), 0, 0)
	if e1 != 0 {
		return int(r0), e1
	}
	return int(r0), nil
}
