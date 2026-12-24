//go:build !linux

package main

import "time"

// Host builds use the standard Go timer.
func watchElapsed(time.Duration, func()) func() { return nil }
