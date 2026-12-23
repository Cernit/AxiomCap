package query

import (
	"errors"
	"slices"
	"strings"
	"unicode/utf16"
)

// Preset is the existing Android "analysis" preference format. Keep this
// whitelist separate from Filter/Results: no clock, fixed interval, rules,
// record IDs, tag scan results, selection or excerpts belong in preferences.
type Preset struct {
	Name                                string
	Category                            int
	Query, Target, Host                 string
	Exact                               bool
	Minutes, Status                     int
	Protocols, Methods                  []string
	Content                             int
	Breakpoint                          bool
	Annotation, Mime, Order             string
	Scope, Response, Parameters, Static bool
	Millis, Bytes                       int64
	Tags                                *presetTags `json:",omitempty"`
	Site                                *presetSite `json:",omitempty"`
	Text                                *presetText `json:",omitempty"`
}

type presetTags struct {
	Tagged bool
	Keys   []presetKey
}
type presetKey struct{ Plugin, Text string }
type presetSite struct{ Origin, Method, Path string }
type presetText struct {
	Term, Field           string
	Case, Regex, Negative bool
}

// Android stores the length of a String in UTF-16 code units.
func tooLong(value string, limit int) bool {
	for _, c := range value {
		limit -= utf16.RuneLen(c)
		if limit < 0 {
			return true
		}
	}
	return false
}

func (f Filter) Preset(name string) (Preset, error) {
	if strings.TrimSpace(name) == "" || tooLong(name, 32) ||
		!slices.Contains([]int{0, 5, 15, 60}, f.Minutes) || f.UpstreamCode != nil || f.ClientCode != nil ||
		f.GRPCStatus != nil || f.IsFailure != nil || f.Inline {
		return Preset{}, errors.New("请检查预设名称和条件")
	}
	// The active scope and relative clock are resolved afresh on each use.
	inScope := f.Scope != nil
	minutes := f.Minutes
	f.SinceMs, f.UntilMs, f.Minutes, f.NowMs, f.TimeZone, f.Scope = 0, 0, 0, 0, "", nil
	if f.Category == "" {
		f.Category = "all"
	}
	if f.Order == "" {
		f.Order = "newest"
	}
	if _, err := Compile(f, Results{}); err != nil {
		return Preset{}, err
	}
	p := Preset{
		Name: name, Category: slices.Index(categories, f.Category), Query: f.Query, Target: f.Target,
		Host: f.Host, Exact: f.ExactHost, Minutes: minutes, Status: f.Status,
		Protocols: append([]string{}, f.Protocols...), Methods: append([]string{}, f.Methods...),
		Content: slices.Index(contents, f.Content), Breakpoint: f.Breakpoint,
		Annotation: f.Annotation, Mime: f.Mime, Order: strings.ToUpper(f.Order),
		Scope: inScope, Response: f.WithResponse, Parameters: f.WithParameters, Static: f.HideStatic,
		Millis: f.MinMillis, Bytes: f.MinBytes,
	}
	if t := f.Tags; t != nil {
		p.Tags = &presetTags{Tagged: t.Tagged, Keys: make([]presetKey, len(t.Keys))}
		for i, k := range t.Keys {
			p.Tags.Keys[i] = presetKey{k.PluginID, k.Text}
		}
	}
	if s := f.Site; s != nil {
		p.Site = &presetSite{s.Origin, s.Method, s.Path}
	}
	if t := f.Text; t != nil {
		p.Text = &presetText{t.Term, t.Scope, t.CaseSensitive, t.Regex, t.Negative}
	}
	return p, nil
}
