// Package workspace normalizes the saved settings for the next capture.
// It has no Android, storage, transport or running-engine dependencies.
package workspace

import (
	"encoding/json"
	"regexp"
	"slices"
	"strings"
	"unicode"
	"unicode/utf16"
)

type Selection struct {
	Mode     string   `json:"mode"`
	Packages []string `json:"packages"`
}

type Group struct {
	Name     string   `json:"name"`
	Packages []string `json:"packages"`
}

type Limits struct {
	BudgetMiB int `json:"budgetMiB"`
	BodyKiB   int `json:"bodyKiB"`
}

type Settings struct {
	Target    Selection `json:"target"`
	Groups    []Group   `json:"groups"`
	Recording Limits    `json:"recording"`
}

// Fields are independently replaceable. In particular saving a group
// never changes the selection that was copied from it.
type Patch struct {
	Target    *Selection `json:"target,omitempty"`
	Groups    *[]Group   `json:"groups,omitempty"`
	Recording *Limits    `json:"recording,omitempty"`
}

var packageName = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`)

func ValidPackage(id string) bool {
	return id != "dev.axiomcap" && (id == "android" || packageName.MatchString(id))
}

func validPackages(ids []string) bool {
	seen := make(map[string]bool, len(ids))
	for _, id := range ids {
		if !ValidPackage(id) || seen[id] {
			return false
		}
		seen[id] = true
	}
	return len(ids) > 0
}

func (s Selection) Valid() bool {
	if s.Mode == "all" {
		return s.Packages != nil && len(s.Packages) == 0
	}
	return (s.Mode == "include" || s.Mode == "exclude") && validPackages(s.Packages)
}

func (g Group) valid() bool {
	return g.Name != "" && len(g.Name) <= 128 && strings.TrimSpace(g.Name) == g.Name &&
		!strings.ContainsFunc(g.Name, unicode.IsControl) &&
		len(utf16.Encode([]rune(g.Name))) <= 32 && validPackages(g.Packages)
}

var budgets = []int{32, 128, 256, 512, 1024, 2048, 4096}
var bodies = []int{64, 256, 1024, 2048, 4096, 8192}

// Apply is shared by local edits, remote previews and commits. Preserve
// group order and member order, normalize only the unordered capture set.
func (s Settings) Apply(p Patch) (Settings, bool) {
	if p.Target == nil && p.Groups == nil && p.Recording == nil {
		return Settings{}, false
	}
	if p.Target != nil {
		if !p.Target.Valid() {
			return Settings{}, false
		}
		s.Target = Selection{p.Target.Mode, slices.Clone(p.Target.Packages)}
		slices.Sort(s.Target.Packages)
	}
	if p.Groups != nil {
		seen := make(map[string]bool)
		for _, g := range *p.Groups {
			if !g.valid() || seen[g.Name] {
				return Settings{}, false
			}
			seen[g.Name] = true
		}
		s.Groups = *p.Groups
	}
	if p.Recording != nil {
		if !slices.Contains(budgets, p.Recording.BudgetMiB) || !slices.Contains(bodies, p.Recording.BodyKiB) {
			return Settings{}, false
		}
		s.Recording = *p.Recording
	}
	return s, true
}

// Legacy is populated only by the trusted preference adapter. An absent
// captureApps differs from a present but unreadable list. Guard was once
// shared with the single target and must be frozen before any edits.
type Legacy struct {
	Target, AppGroups, Revision string
	CaptureApps, GuardTarget    *string
	BudgetMiB, BodyKiB          int
}

func (l Legacy) Import() (Settings, string) {
	guard := l.Target
	if l.GuardTarget != nil {
		guard = *l.GuardTarget
	}
	if guard != "" && !ValidPackage(guard) {
		guard = "!" // Block protection until a valid selection is made on the phone.
	}
	s := Settings{Target: Selection{"include", []string{}}, Groups: []Group{}, Recording: Limits{1024, 8192}}
	if l.CaptureApps == nil {
		if l.Target == "" {
			s.Target.Mode = "all"
		} else if ValidPackage(l.Target) {
			s.Target.Packages = []string{l.Target}
		}
	} else if l.Target == "" {
		var target Selection
		if json.Unmarshal([]byte(*l.CaptureApps), &target) == nil && target.Mode != "all" && target.Valid() {
			s.Target = target
			slices.Sort(s.Target.Packages)
		}
	}
	var items []json.RawMessage
	if json.Unmarshal([]byte(l.AppGroups), &items) == nil {
		seen := make(map[string]bool)
		for _, raw := range items {
			var g Group
			if json.Unmarshal(raw, &g) == nil && g.valid() && !seen[g.Name] {
				s.Groups = append(s.Groups, g)
				seen[g.Name] = true
			}
		}
	}
	if slices.Contains(budgets, l.BudgetMiB) {
		s.Recording.BudgetMiB = l.BudgetMiB
	}
	if slices.Contains(bodies, l.BodyKiB) {
		s.Recording.BodyKiB = l.BodyKiB
	}
	return s, guard
}
