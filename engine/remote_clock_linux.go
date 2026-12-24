package main

import (
	"os"
	"time"

	"golang.org/x/sys/unix"
)

// Android's Go timers use CLOCK_MONOTONIC, which pauses in suspend.
// CLOCK_BOOTTIME includes sleep without waking the device. A non-blocking
// descriptor lets Go's poller release the reader on either expiry or Close.
// The ordinary timer and deadline checks also work if timerfd is unavailable.
func watchElapsed(remaining time.Duration, stop func()) func() {
	fd, err := unix.TimerfdCreate(unix.CLOCK_BOOTTIME, unix.TFD_NONBLOCK|unix.TFD_CLOEXEC)
	if err != nil {
		return nil
	}
	spec := unix.ItimerSpec{Value: unix.NsecToTimespec(max(1, remaining.Nanoseconds()))}
	if err := unix.TimerfdSettime(fd, 0, &spec, nil); err != nil {
		_ = unix.Close(fd)
		return nil
	}
	timer := os.NewFile(uintptr(fd), "remote-expiry")
	go func() {
		var ticks [8]byte
		if _, err := timer.Read(ticks[:]); err == nil {
			stop()
		}
	}()
	return func() { _ = timer.Close() }
}
