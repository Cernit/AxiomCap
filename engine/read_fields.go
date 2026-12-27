package main

import (
	"cmp"
	"context"
	"slices"
	"strings"
)

// Paginate the same projection used by Android's interface and field browser.
// The local archive offset is never a remote identifier.
type fieldsQuery struct {
	recordLookup
	pageRequest
}

type fieldItem struct {
	Name         string `json:"name"`
	Source       string `json:"source"`
	Kind         string `json:"kind"`
	Response     bool   `json:"response"`
	Hidden       bool   `json:"hidden"`
	Value        string `json:"value,omitempty"`
	MessageIndex int    `json:"messageIndex,omitempty"`
}

type fieldsPage struct {
	pageInfo
	Ref           recordRef   `json:"ref"`
	Source        string      `json:"source"`
	Origin        string      `json:"origin,omitempty"`
	Method        string      `json:"method,omitempty"`
	Path          string      `json:"path,omitempty"`
	Pattern       string      `json:"pattern,omitempty"`
	Protocol      string      `json:"protocol,omitempty"`
	SchemaVersion string      `json:"schemaVersion,omitempty"`
	Partial       bool        `json:"partial"`
	Incomplete    bool        `json:"incomplete"`
	Items         []fieldItem `json:"items"`
}

func (c readClient) fields(ctx context.Context, q fieldsQuery) (fieldsPage, error) {
	if q.Version == "" || !q.valid() {
		return fieldsPage{}, errReadInvalid
	}
	state := &c.e.reads
	if err := state.acquire(ctx); err != nil {
		return fieldsPage{}, err
	}
	defer state.release()
	b := explorer{schema: c.e.schemas.active.Load()}
	out := fieldsPage{pageInfo: pageInfo{Version: q.Version}, Ref: q.Ref, Source: q.Source, Items: []fieldItem{}}
	if b.schema != nil {
		out.SchemaVersion = b.schema.version
	}
	key := readDigest(c.clientID, c.root, "fields", q.recordLookup, q.size(), out.SchemaVersion)
	start, err := state.resume(q.Cursor, key)
	if err != nil {
		return fieldsPage{}, err
	}
	x, _, gap, err := c.messageRows(ctx, messageQueryOptions{Source: q.Source, Version: q.Version}, q.Ref, q.Ref)
	if err != nil {
		return fieldsPage{}, err
	}
	b.add(&x, 0)
	out.Incomplete = gap || b.Limited || b.Missing > 0
	if len(b.Rows) == 0 {
		out.Protocol, out.Partial = exploreProtocol(&x), x.Partial
		return out, ctx.Err()
	}
	row := b.Rows[0]
	out.Origin, out.Method, out.Path, out.Pattern, out.Protocol = row.Origin, row.Method, row.Path, row.Pattern, row.Protocol
	out.Partial = row.Partial
	add := func(fields []exploreField, message int) {
		for _, f := range fields {
			if out.Total >= start && len(out.Items) < q.size() {
				out.Items = append(out.Items, fieldItem{f.Name, f.Source, f.Kind, f.Response, f.Hidden, f.Value, message})
			}
			out.Total++
		}
	}
	add(row.Fields, 0)
	for _, m := range row.Messages {
		add(m.Fields, m.Index)
	}
	if next := start + len(out.Items); next < out.Total {
		out.Next = state.nextVersion(key, next, q.Version)
	}
	return out, ctx.Err()
}

// Bound group cardinality independently of the number of records scanned.
// Keep names, counts and a single example reference, never a field value.
const fieldGroupLimit = 2048

type fieldGroupQuery struct {
	extensionQuery
	Name string `json:"name,omitempty"`
}

type fieldKey struct {
	Name     string `json:"name"`
	Source   string `json:"source"`
	Kind     string `json:"kind"`
	Response bool   `json:"response"`
	Message  bool   `json:"message"`
}

type fieldGroup struct {
	fieldKey
	Records      int    `json:"records"`
	Occurrences  int    `json:"occurrences"`
	Hidden       int    `json:"hidden"`
	RecordID     string `json:"recordId"`
	MessageIndex int    `json:"messageIndex,omitempty"`
	last         string
}

type fieldReport struct {
	SchemaVersion string       `json:"schemaVersion,omitempty"`
	Connections   int          `json:"connections"`
	Missing       int          `json:"missing"`
	Partial       int          `json:"partial"`
	Groups        int          `json:"groups"`
	Truncated     bool         `json:"truncated"`
	Items         []fieldGroup `json:"items"`
	seen          map[fieldKey]int
}

func (c readClient) readFieldGroups(ctx context.Context, q fieldGroupQuery) (extensionPage, error) {
	if len(q.Name) > 256 {
		return extensionPage{}, errReadInvalid
	}
	p := extensionPlan{kind: "fields", schema: c.e.schemas.active.Load(), fieldName: q.Name}
	if p.schema != nil {
		p.schemaVersion = p.schema.version
	}
	return c.extensions(ctx, q.extensionQuery, readDigest(p.fieldName, p.schemaVersion), p)
}

func (g *fieldReport) add(x *Exchange, p extensionPlan) {
	b := explorer{schema: p.schema}
	b.add(x, 0)
	g.Connections += b.Connections
	g.Missing += b.Missing
	if len(b.Rows) == 0 {
		return
	}
	r := b.Rows[0]
	if b.Limited || r.Partial {
		g.Partial++
	}
	count := func(fields []exploreField, index int) {
		for _, f := range fields {
			if p.fieldName != "" && p.fieldName != f.Name {
				continue
			}
			key := fieldKey{f.Name, f.Source, f.Kind, f.Response, index > 0}
			i, known := g.seen[key]
			if !known {
				if len(g.Items) >= fieldGroupLimit {
					g.Truncated = true
					continue
				}
				// A short name can otherwise pin a large parsed message.
				key.Name = strings.Clone(key.Name)
				i = len(g.Items)
				g.seen[key] = i
				g.Items = append(g.Items, fieldGroup{fieldKey: key, RecordID: x.ID, MessageIndex: index})
			}
			item := &g.Items[i]
			if item.last != x.ID {
				item.Records++
				item.last = x.ID
			}
			item.Occurrences++
			if f.Hidden {
				item.Hidden++
			}
		}
	}
	count(r.Fields, 0)
	for _, m := range r.Messages {
		count(m.Fields, m.Index)
	}
}

func (g *fieldReport) finish() {
	g.seen = nil
	g.Groups = len(g.Items)
	slices.SortStableFunc(g.Items, func(a, b fieldGroup) int {
		return cmp.Or(cmp.Compare(b.Records, a.Records), cmp.Compare(b.Occurrences, a.Occurrences), cmp.Compare(a.Name, b.Name))
	})
}
