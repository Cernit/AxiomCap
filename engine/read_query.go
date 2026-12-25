package main

import (
	"regexp"
	"slices"
	"strings"

	"dev.axiomcap/engine/internal/query"
)

// Extra field grants are issued by Android, independently for each peer.
// Even a count or an empty page can disclose which values occur in a field.
var queryFields = []string{"targets", "annotations", "headers", "bodies", "messages"}

func (c readClient) permits(fields ...string) bool {
	for _, field := range fields {
		if !c.local && !slices.Contains(c.queryFields, field) {
			return false
		}
	}
	return true
}

func (c readClient) authorizeFilter(f recordFilter) error {
	// Only a method token that could itself appear in the public summary
	// may be tested by an unprivileged client.
	if !c.local {
		for _, method := range f.Methods {
			if !publicMethod(method) {
				return errReadInvalid
			}
		}
	}
	if f.Tags != nil || f.Text != nil && f.Text.Scope == "tags" {
		// Remote tags require a separate grant and the records_tags operation.
		return errReadScope
	}
	if (f.Target != "" || f.Host != "" || f.Mime != "" || f.Site != nil || f.Scope != nil || f.HideStatic ||
		f.WithParameters || f.Query != "") && !c.permits("targets") ||
		(f.Annotation != "" || f.Query != "") && !c.permits("annotations") ||
		f.Inline && !c.permits(queryFields...) {
		return errReadForbidden
	}
	if f.Text == nil {
		return nil
	}
	var allowed bool
	switch f.Text.Scope {
	case "all":
		allowed = c.permits(queryFields...)
	case "request", "response":
		allowed = c.permits("targets", "headers", "bodies")
	case "headers":
		allowed = c.permits("headers")
	case "requestBody", "responseBody":
		allowed = c.permits("bodies")
	case "messages":
		allowed = c.permits("messages")
	case "comment":
		allowed = c.permits("annotations")
	default:
		return errReadInvalid
	}
	if !allowed {
		return errReadForbidden
	}
	return nil
}

// A status/time-only v1.0 archive request streams in reverse observation
// order. New selectors default to the same global order as the workspace,
// even when a v1.1 caller omits the order field.
func orderedHistory(f recordFilter) bool {
	return f.Order != "" || f.Category != "" || f.Minutes != 0 || f.Query != "" ||
		f.Target != "" || f.Host != "" || len(f.Methods) != 0 || len(f.Protocols) != 0 ||
		f.Status != 0 || f.Content != "" || f.Breakpoint || f.Annotation != "" || f.Mime != "" ||
		f.Site != nil || f.Scope != nil || f.WithResponse || f.WithParameters || f.HideStatic ||
		f.MinMillis != 0 || f.MinBytes != 0 || f.Text != nil
}

type recordPlan struct {
	*query.Plan
	inline, text           *regexp.Regexp
	needsOrigin, needsMIME bool
}

func (c readClient) compileFilter(f recordFilter) (recordPlan, error) {
	if err := c.authorizeFilter(f); err != nil {
		return recordPlan{}, err
	}
	plan, err := query.Compile(f, query.Results{})
	if err != nil {
		return recordPlan{}, errReadInvalid
	}
	p := recordPlan{Plan: plan,
		needsOrigin: f.Query != "" || f.WithParameters || f.Site != nil || f.Scope != nil,
		needsMIME:   f.Query != "" || f.Mime != ""}
	if f.Inline {
		p.inline, err = (searchOptions{Term: strings.TrimSpace(f.Query), Scope: "all"}).compile()
		if err != nil {
			return recordPlan{}, errReadInvalid
		}
	}
	if t := f.Text; t != nil {
		p.text, err = (searchOptions{Term: t.Term, Scope: t.Scope, CaseSensitive: t.CaseSensitive, Regex: t.Regex}).compile()
		if err != nil {
			return recordPlan{}, errReadInvalid
		}
	}
	return p, nil
}

func (p recordPlan) searches() bool { return p.inline != nil || p.text != nil }

// Reuse the existing preview and RE2 semantics. Only the boolean result
// crosses into the query package. Excerpts never leave a restricted reader.
func (p recordPlan) find(x Exchange, text *query.TextQuery) bool {
	if text == nil {
		return findInExchange(x, "all", p.inline, nil) != nil
	}
	return findInExchange(x, text.Scope, p.text, nil) != nil
}
