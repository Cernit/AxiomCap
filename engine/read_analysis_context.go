package main

import (
	"context"
	"net/url"
	"strings"

	"dev.axiomcap/engine/internal/query"
)

// Only resolve the IDs in the final ranking. In particular, a scan cursor
// never retains host names or paths, and a label cannot change the grouping.
func (p *analysisPage) describeSites(ctx context.Context, rows []query.Row, history *recordingView) error {
	sites := p.Report.Sites
	type label struct{ host, method, path string }
	selected := make(map[string]label, len(sites.TopSites)+len(sites.TopRoutes))
	for _, site := range sites.TopSites {
		selected[site.ID] = label{}
	}
	for _, route := range sites.TopRoutes {
		selected[route.ID] = label{}
	}
	for i := range rows {
		row := &rows[i]
		if _, ok := selected[row.ID]; ok {
			selected[row.ID] = label{row.Host, row.Method, row.Path}
		}
	}
	for id, v := range selected {
		if err := ctx.Err(); err != nil {
			return err
		}
		if history != nil {
			pos, err := history.index.locate(id)
			if err != nil {
				sites.ContextIncomplete = true
				continue
			}
			if pos < 0 {
				x := &history.live.rows[-1-pos]
				v = label{x.Host, x.Method, x.Path}
			} else {
				// The archive index already excludes the query string. Never
				// decode a full payload a second time for display context.
				x, err := history.readIndex(history.f, pos)
				if err != nil {
					// A damaged display index must not discard valid counts.
					sites.ContextIncomplete = true
					continue
				}
				v = label{x.Host, x.Method, x.Path}
			}
		}
		if len(v.host) > 256 || strings.ContainsAny(v.host, "@/\\?#\r\n") {
			v.host = ""
		}
		if v.host == "" || !publicMethod(v.method) {
			sites.ContextIncomplete = true
		}
		selected[id] = v
	}
	for i := range sites.TopSites {
		site := &sites.TopSites[i]
		site.Host = selected[site.ID].host
	}
	for i := range sites.TopRoutes {
		route := &sites.TopRoutes[i]
		v := selected[route.ID]
		route.Host = v.host
		if publicMethod(v.method) {
			route.Method = v.method
			route.Path, route.Masked, route.Truncated = analysisPath(v.path)
		}
	}
	return nil
}

// This is a display label, not an exact filter. Preserve escaped separators
// and empty segments. Decode individual segments only for privacy checks.
func analysisPath(path string) (string, bool, bool) {
	path, _, _ = strings.Cut(path, "?")
	path, _, _ = strings.Cut(path, "#")
	if path == "" {
		return "/", false, false
	}
	if path == "*" {
		return path, false, false
	}
	if !strings.HasPrefix(path, "/") {
		return "{hidden}", true, false
	}
	var out strings.Builder
	var masked, hideNext bool
	for part := range strings.SplitSeq(path[1:], "/") {
		if len(part) > 256 {
			return out.String() + "/…", masked, true
		}
		decoded, err := url.PathUnescape(part)
		switch {
		case part == "":
			// A repeated slash does not end a sensitive field.
		case hideNext || err != nil || strings.ContainsAny(decoded, "@;=\r\n") || strings.Contains(decoded, "/") && privateField(decoded):
			part, masked = "{hidden}", true
		case variableSegment.MatchString(decoded):
			part, masked = "{id}", true
		case len(decoded) >= 32:
			part, masked = "{hidden}", true
		}
		if part != "" {
			hideNext = privateField(decoded)
		}
		if out.Len()+1+len(part) > 256 {
			return out.String() + "…", masked, true
		}
		out.WriteByte('/')
		out.WriteString(part)
	}
	return out.String(), masked, false
}
