package main

// RestartAsAdmin relaunches the app via the UAC prompt ("runas") and quits
// the current (unelevated) instance. Used by the TUN settings row.

import (
	"fmt"
	"os"
	"path/filepath"
	"syscall"
	"unsafe"

	"github.com/wailsapp/wails/v2/pkg/runtime"
	"golang.org/x/sys/windows"
)

var shell32 = windows.NewLazySystemDLL("shell32.dll")

func (a *App) RestartAsAdmin() error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	verb, err := syscall.UTF16PtrFromString("runas")
	if err != nil {
		return err
	}
	exePtr, err := syscall.UTF16PtrFromString(exe)
	if err != nil {
		return err
	}
	paramsPtr, err := syscall.UTF16PtrFromString(fmt.Sprintf("--wait-pid=%d", os.Getpid()))
	if err != nil {
		return err
	}
	// lpDirectory: the elevated instance must start in the app directory —
	// it is where bin/ and the portable layout live, and an inherited
	// working directory (e.g. System32 for an elevated launch) made core
	// resolution and relative paths behave differently from a normal start.
	dirPtr, err := syscall.UTF16PtrFromString(filepath.Dir(exe))
	if err != nil {
		return err
	}
	a.quitting.Store(true)
	if a.svc != nil {
		a.svc.Stop()
	}
	ret, _, callErr := shell32.NewProc("ShellExecuteW").Call(
		0,
		uintptr(unsafe.Pointer(verb)),
		uintptr(unsafe.Pointer(exePtr)),
		uintptr(unsafe.Pointer(paramsPtr)),
		uintptr(unsafe.Pointer(dirPtr)),
		1, // SW_SHOWNORMAL
	)
	if ret <= 32 {
		a.quitting.Store(false)
		return fmt.Errorf("перезапуск отменён: %v", callErr)
	}
	a.logf("перезапуск от администратора...")
	runtime.Quit(a.ctx)
	return nil
}
