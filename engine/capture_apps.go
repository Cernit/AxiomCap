package main

import (
	"errors"
	"slices"
)

// Single-app and all-app configurations retain the original Target field.
// An explicit list is never interpreted as "all", even if it is empty.
type captureApps struct {
	Mode     string
	Packages []string
}

func (c Config) validateApps() error {
	if c.Target == "dev.axiomcap" {
		return errors.New("不能选择 AxiomCap 自身")
	}
	a := c.Apps
	if a == nil {
		return nil
	}
	if c.Target != "" || c.Mode == "guard" || len(a.Packages) == 0 || (a.Mode != "include" && a.Mode != "exclude") {
		return errors.New("请重新选择抓包应用")
	}
	seen := make(map[string]bool, len(a.Packages))
	for _, id := range a.Packages {
		if id == "dev.axiomcap" || (id != "android" && !androidProcess.MatchString(id)) || seen[id] {
			return errors.New("抓包应用名单无效")
		}
		seen[id] = true
	}
	return nil
}

func (a *captureApps) allows(target, app string) bool {
	if app == "dev.axiomcap" {
		return false
	}
	if a == nil {
		return target == "" || app == target
	}
	if app == "" || len(a.Packages) == 0 {
		return false
	}
	match := slices.Contains(a.Packages, app)
	return a.Mode == "include" && match || a.Mode == "exclude" && !match
}

func (a *captureApps) equal(other *captureApps) bool {
	// The Android client serializes each set in package name order.
	return a == other || a != nil && other != nil && a.Mode == other.Mode && slices.Equal(a.Packages, other.Packages)
}
