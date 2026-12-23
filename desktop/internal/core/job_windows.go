//go:build windows

package core

// keepCoreInJob puts a freshly started core subprocess into a single
// process-wide kill-on-close job object so a core can never outlive the GUI:
// if the app crashes or is killed from the Task Manager, teardown never runs,
// and without this the core keeps running as an orphan (holding the SOCKS
// port, logging traffic). The shared job handle is kept open for the lifetime
// of the GUI process (no per-connect handle leak); Windows closes it and
// terminates every assigned child when the GUI process exits.

import (
	"sync"
	"unsafe"

	"golang.org/x/sys/windows"
)

var (
	coreJobMu sync.Mutex
	coreJob   windows.Handle
)

func getCoreJob() (windows.Handle, error) {
	coreJobMu.Lock()
	defer coreJobMu.Unlock()
	if coreJob != 0 {
		return coreJob, nil
	}
	job, err := windows.CreateJobObject(nil, nil)
	if err != nil {
		return 0, err
	}
	info := windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION{}
	info.BasicLimitInformation.LimitFlags = windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
	if _, err := windows.SetInformationJobObject(job, windows.JobObjectExtendedLimitInformation,
		uintptr(unsafe.Pointer(&info)), uint32(unsafe.Sizeof(info))); err != nil {
		_ = windows.CloseHandle(job)
		return 0, err
	}
	coreJob = job
	return coreJob, nil
}

func keepCoreInJob(pid int) error {
	job, err := getCoreJob()
	if err != nil {
		return err
	}
	h, err := windows.OpenProcess(windows.PROCESS_SET_QUOTA|windows.PROCESS_TERMINATE, false, uint32(pid))
	if err != nil {
		return err
	}
	defer windows.CloseHandle(h)
	return windows.AssignProcessToJobObject(job, h)
}
