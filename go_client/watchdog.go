package main

import (
	"os"
	"sync"
	"time"
)

const shutdownWatchdogTimeout = 5 * time.Second

var (
	shutdownWatchdogMu    sync.Mutex
	shutdownWatchdogTimer *time.Timer // не nil — сторож взведён
	shutdownWatchdogExit  = os.Exit
)

func shutdownWatchdogOnExpire() {
	// Exit directly without blocking on log.Printf when stdout/stderr pipe is full.
	shutdownWatchdogExit(0)
}

func armShutdownWatchdog() {
	shutdownWatchdogMu.Lock()
	defer shutdownWatchdogMu.Unlock()
	if shutdownWatchdogTimer == nil {
		shutdownWatchdogTimer = armShutdownWatchdogWith(shutdownWatchdogTimeout, shutdownWatchdogOnExpire)
	}
}

func armShutdownWatchdogWith(timeout time.Duration, onExpire func()) *time.Timer {
	return time.AfterFunc(timeout, onExpire)
}
