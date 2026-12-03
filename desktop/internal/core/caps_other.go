//go:build !windows

package core

// TUN without root: the sing-box helper needs CAP_NET_ADMIN to create the
// tun device and install auto_route. Two routes grant it: run the whole app
// as root, or give the sing-box binary the file capability once
// (setcap cap_net_admin=+ep) — the kernel then grants the capability to that
// binary no matter who launched it. Detection mirrors what the kernel will
// do, so the UI can offer the setcap route before the user reaches for sudo.

import (
	"fmt"
	"os"
	"os/exec"
	"strings"
	"syscall"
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

// tunGrantHint returns "" when TUN can start, otherwise a human hint with
// the exact command that would grant the capability.
func tunGrantHint(singbox string) (string, error) {
	if os.Geteuid() == 0 {
		return "", nil
	}
	if singbox != "" && binaryHasCapNetAdmin(singbox) {
		return "", nil
	}
	target := singbox
	if target == "" {
		target = "<путь к sing-box>"
	}
	return "", fmt.Errorf("TUN требует права root либо capability на бинаре sing-box:\n  sudo setcap cap_net_admin=+ep %s\nпосле этого TUN работает без запуска приложения от root", target)
}

// binaryHasCapNetAdmin checks whether bin carries CAP_NET_ADMIN via
// `getcap` (if installed) or Linux `security.capability` xattr header.
func binaryHasCapNetAdmin(bin string) bool {
	if getcap, err := exec.LookPath("getcap"); err == nil {
		if out, err := exec.Command(getcap, bin).Output(); err == nil {
			txt := strings.ToLower(string(out))
			if strings.Contains(txt, "cap_net_admin") {
				return true
			}
		}
	}
	return xattrHasCapNetAdmin(bin)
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
	// VFS_CAP_REVISION_2/3: 4-byte magic/version + 4-byte permitted/effective low bits.
	// CAP_NET_ADMIN is bit 12 (1 << 12 = 0x1000).
	permittedLow := uint32(buf[4]) | uint32(buf[5])<<8 | uint32(buf[6])<<16 | uint32(buf[7])<<24
	return (permittedLow & (1 << capNetAdmin)) != 0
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
