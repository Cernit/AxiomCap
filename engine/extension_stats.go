package main

import (
	"cmp"
	"slices"
	"strings"

	"dev.axiomcap/engine/internal/query"
)

// Local drill-downs include the complete bounded working set. Remote
// reports retain only examples, with exact counts even for large archives.
type exampleRank struct {
	key    query.Key
	pos    uint32
	oldest bool
}

func (a exampleRank) compare(b exampleRank) int {
	return a.key.Compare(b.key, a.pos, b.pos, a.oldest)
}

type example struct {
	id    string
	rank  exampleRank
	local bool
}

type examples struct {
	Count int      `json:"count"`
	IDs   []string `json:"ids,omitempty"`
	ranks []exampleRank
}

func (g *examples) add(x example) {
	g.Count++
	if x.local {
		// Already ordered by snapshot_select.
		g.IDs = append(g.IDs, x.id)
		return
	}
	i := len(g.ranks)
	for i > 0 && x.rank.compare(g.ranks[i-1]) < 0 {
		i--
	}
	if i >= extensionExamples {
		return
	}
	if len(g.ranks) < extensionExamples {
		g.IDs = append(g.IDs, "")
		g.ranks = append(g.ranks, exampleRank{})
	}
	copy(g.IDs[i+1:], g.IDs[i:])
	copy(g.ranks[i+1:], g.ranks[i:])
	g.IDs[i], g.ranks[i] = x.id, x.rank
}

type tagCount struct {
	query.Tag
	examples
}

type tagReport struct {
	Unscanned examples   `json:"unscanned"`
	Failed    examples   `json:"failed"`
	Tagged    examples   `json:"tagged"`
	Untagged  examples   `json:"untagged"`
	Selected  examples   `json:"selected"`
	Counts    []tagCount `json:"counts"`
	Groups    int        `json:"groups"`
	Truncated bool       `json:"truncated"`
	index     map[query.TagKey]int
}

func (r *tagReport) add(x example, t query.RowTags, scanned, selected bool) {
	if !scanned {
		r.Unscanned.add(x)
		return
	}
	if t.Failed {
		r.Failed.add(x)
	}
	if len(t.Labels) > 0 {
		r.Tagged.add(x)
	} else if !t.Failed {
		r.Untagged.add(x)
	}
	if !selected {
		return
	}
	r.Selected.add(x)
	for _, label := range t.Labels {
		if r.index == nil {
			r.index = make(map[query.TagKey]int)
		}
		pos, ok := r.index[label.TagKey]
		if !ok {
			if !x.local && len(r.Counts) >= 4096 {
				r.Truncated = true
				continue
			}
			pos = len(r.Counts)
			r.index[label.TagKey] = pos
			r.Counts = append(r.Counts, tagCount{Tag: label})
		}
		r.Counts[pos].add(x)
	}
}

func (r *tagReport) finish() {
	r.index = nil
	r.Groups = len(r.Counts)
	slices.SortFunc(r.Counts, func(a, b tagCount) int {
		return cmp.Or(b.Count-a.Count, cmp.Compare(a.Source, b.Source), cmp.Compare(a.Text, b.Text), cmp.Compare(a.PluginID, b.PluginID))
	})
}

type checkGroup struct {
	Issue finding `json:"issue"`
	Host  string  `json:"host,omitempty"`
	examples
}

type checkReport struct {
	Checked    int          `json:"checked"`
	Clean      int          `json:"clean"`
	Pending    int          `json:"pending"`
	Unscanned  int          `json:"unscanned"`
	Failed     int          `json:"failed"`
	Incomplete int          `json:"incomplete"`
	Limited    int          `json:"limited"`
	Skipped    int          `json:"skipped"`
	Flagged    int          `json:"flagged"`
	High       int          `json:"high"`
	Findings   int          `json:"findings"`
	Groups     int          `json:"groups"`
	Items      []checkGroup `json:"items"`
	Truncated  bool         `json:"truncated"`
	index      map[[4]string]int
}

func (r *checkReport) add(x example, host, ip, scan string, partial bool, issues []finding, groups bool) {
	switch scan {
	case "done":
		r.Checked++
		if len(issues) == 0 {
			r.Clean++
		}
	case "pending":
		r.Pending++
	case "failed", "cancelled", "partial", "skipped":
		r.Incomplete++
		if scan == "failed" {
			r.Failed++
		}
		if scan == "skipped" {
			r.Skipped++
		}
	default:
		r.Unscanned++
	}
	if partial && scan != "" {
		r.Limited++
	}
	if len(issues) == 0 {
		return
	}
	r.Flagged++
	r.Findings += len(issues)
	if slices.ContainsFunc(issues, func(i finding) bool { return i.Severity == "high" }) {
		r.High++
	}
	if !groups {
		return
	}
	if strings.TrimSpace(host) == "" {
		host = ip
	}
	if strings.TrimSpace(host) == "" {
		host = "未知目标"
	}
	target := host
	if !x.local {
		// Equality only. A finding grant never returns the raw destination.
		target, host = readDigest(host), ""
	}
	if r.index == nil {
		r.index = make(map[[4]string]int)
	}
	for i, issue := range issues {
		if !x.local && (i >= maxFindings || issue.weight() > 4096) {
			r.Truncated = true
			break
		}
		key := [4]string{issue.Plugin, issue.Version, issue.ID, target}
		pos, ok := r.index[key]
		if !ok {
			if !x.local && len(r.Items) >= 1024 {
				r.Truncated = true
				continue
			}
			pos = len(r.Items)
			r.index[key] = pos
			r.Items = append(r.Items, checkGroup{Issue: issue, Host: host})
		}
		r.Items[pos].add(x)
	}
}

func (r *checkReport) finish() {
	r.index = nil
	r.Groups = len(r.Items)
	slices.SortStableFunc(r.Items, func(a, b checkGroup) int {
		severity := slices.Index(severities, a.Issue.Severity) - slices.Index(severities, b.Issue.Severity)
		if severity != 0 || len(a.ranks) == 0 {
			return severity
		}
		return a.ranks[0].compare(b.ranks[0])
	})
}
