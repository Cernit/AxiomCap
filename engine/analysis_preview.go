package main

import (
	"context"
	"strings"
)

// Drafts have no IDs, enabled state, saved revision, editable form, ordering
// or plugin binding. Nothing in these operations goes through workspace save.
type ruleDraft struct {
	Action string `json:"action"`
	App    string `json:"app,omitempty"`
	Host   string `json:"host,omitempty"`
	IP     string `json:"ip,omitempty"`
	Method string `json:"method,omitempty"`
	Path   string `json:"path,omitempty"`
	Code   *int   `json:"code,omitempty"`
	Header string `json:"header,omitempty"`
}

type ruleQuery struct {
	recordLookup
	Rule ruleDraft `json:"rule"`
}

type ruleResult struct {
	recordLookup
	Result     string `json:"result"`
	Incomplete bool   `json:"incomplete"`
}

func (c readClient) previewRule(ctx context.Context, q ruleQuery) (ruleResult, error) {
	d := q.Rule
	r := Rule{ID: "preview", Action: d.Action, App: d.App, Host: d.Host, IP: d.IP,
		Method: d.Method, Path: d.Path, Header: d.Header}
	if d.Code != nil {
		// A saved rule uses zero for omission. The public input distinguishes
		// a missing condition from an explicitly supplied invalid status.
		if *d.Code == 0 {
			return ruleResult{}, errReadInvalid
		}
		r.Code = *d.Code
	}
	if len(d.Header) > 4096 || !validRule(savedRule{Rule: r}) {
		return ruleResult{}, errReadInvalid
	}
	name, _, _ := strings.Cut(d.Header, ":")
	if (d.App != "" || d.Host != "" || d.IP != "" || d.Path != "" || strings.EqualFold(strings.TrimSpace(name), "host")) && !c.permits("targets") ||
		d.Header != "" && !c.permits("headers") && !c.canRead("headers") {
		return ruleResult{}, errReadForbidden
	}
	x, gap, err := c.sample(ctx, q.recordLookup)
	if err != nil {
		return ruleResult{}, err
	}
	sample := ruleSample{x.App, x.Host, x.IP, x.Method, x.Path, x.Code}
	return ruleResult{q.recordLookup, sample.preview(r, x.Request), gap}, ctx.Err()
}

type scriptDraft struct {
	Stage  string `json:"stage"`
	Source string `json:"source"`
	pluginScope
}

func (d scriptDraft) script() (Script, error) {
	if d.Stage != "request" && d.Stage != "response" || len(d.Source) > scriptSourceLimit ||
		strings.TrimSpace(d.Source) == "" || strings.ContainsRune(d.Source, 0) || d.pluginScope.validate() != nil {
		return Script{}, errReadInvalid
	}
	return Script{Rule: d.rule(d.Stage), Source: d.Source}, nil
}

type scriptCheck struct {
	Script scriptDraft `json:"script"`
}
type checkResult struct {
	Valid  bool   `json:"valid"`
	Notice string `json:"notice,omitempty"`
}

func checkDraft(ctx context.Context, q scriptCheck) (checkResult, error) {
	s, err := q.Script.script()
	if err != nil {
		return checkResult{}, err
	}
	err = checkScriptContext(ctx, s)
	if ctx.Err() != nil {
		return checkResult{}, ctx.Err()
	}
	if err == errScriptBusy {
		return checkResult{}, errReadBusy
	}
	if err != nil {
		return checkResult{Notice: clipMessage(err.Error(), 512)}, nil
	}
	return checkResult{Valid: true}, nil
}

type scriptTest struct {
	recordLookup
	scriptCheck
}

type draftResult struct {
	recordLookup
	Stage      string        `json:"stage"`
	Incomplete bool          `json:"incomplete"`
	Notice     string        `json:"notice,omitempty"`
	Preview    *draftPreview `json:"preview,omitempty"`
}
type draftPreview struct {
	Before     scriptMessage `json:"before"`
	After      scriptMessage `json:"after"`
	Log        string        `json:"log"`
	Matches    bool          `json:"matches"`
	Changed    bool          `json:"changed"`
	DurationMs int64         `json:"durationMs"`
}

func (c readClient) testDraft(ctx context.Context, q scriptTest) (draftResult, error) {
	// Even a response script can print request data or context to the log.
	// Require all fields before loading a sample, regardless of the stage.
	if !c.permits("targets") || !c.canRead("url") || !c.canRead("headers") || !c.canRead("bodies") {
		return draftResult{}, errReadForbidden
	}
	s, err := q.Script.script()
	if err != nil {
		return draftResult{}, err
	}
	x, gap, err := c.sample(ctx, q.recordLookup)
	if err != nil {
		return draftResult{}, err
	}
	x = x.retainedOriginals()
	out := draftResult{recordLookup: q.recordLookup, Stage: s.Action, Incomplete: gap || x.Partial}
	p, err := x.previewScript(ctx, s)
	if ctx.Err() != nil {
		return draftResult{}, ctx.Err()
	}
	if err == errScriptBusy {
		return draftResult{}, errReadBusy
	}
	if err != nil {
		out.Notice = clipMessage(err.Error(), 512)
		return out, nil
	}
	out.Preview = &draftPreview{p.Before, p.After, p.Log, p.Matches, p.Changed, p.Duration}
	return out, nil
}
