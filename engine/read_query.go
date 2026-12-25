package main

import (
	"regexp"
	"strings"

	"dev.axiomcap/engine/internal/query"
)

var queryFields = []string{"targets", "annotations", "headers", "bodies", "messages"}

func (c readClient) validateFilter(f recordFilter) error {
	if !c.local {
		for _, method := range f.Methods {
			if !publicMethod(method) {
				return errReadInvalid
			}
		}
	}
	if f.Tags != nil || f.Text != nil && f.Text.Scope == "tags" {
		// Use records_tags for plugin tag queries.
		return errReadScope
	}
	if f.Text != nil {
		switch f.Text.Scope {
		case "all", "request", "response", "headers", "requestBody", "responseBody", "messages", "comment":
		default:
			return errReadInvalid
		}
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
	if err := c.validateFilter(f); err != nil {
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
// crosses into the query package.
func (p recordPlan) find(x Exchange, text *query.TextQuery) bool {
	if text == nil {
		return findInExchange(x, "all", p.inline, nil) != nil
	}
	return findInExchange(x, text.Scope, p.text, nil) != nil
}
