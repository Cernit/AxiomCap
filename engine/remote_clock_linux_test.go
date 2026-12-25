package main

import (
	"testing"
	"time"
)

func TestElapsedTimer(t *testing.T) {
	fired := make(chan struct{}, 2)
	notify := func() { fired <- struct{}{} }
	cancel := watchElapsed(50*time.Millisecond, notify)
	if cancel == nil {
		t.Fatal("cannot arm CLOCK_BOOTTIME")
	}
	cancel()
	select {
	case <-fired:
		t.Fatal("cancelled timer fired")
	case <-time.After(100 * time.Millisecond):
	}
	cancel = watchElapsed(10*time.Millisecond, notify)
	if cancel == nil {
		t.Fatal("cannot rearm CLOCK_BOOTTIME")
	}
	defer cancel()
	select {
	case <-fired:
	case <-time.After(2 * time.Second):
		t.Fatal("elapsed timer did not fire")
	}
}
