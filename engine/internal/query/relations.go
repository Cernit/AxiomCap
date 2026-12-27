package query

import (
	"cmp"
	"slices"
	"strconv"
	"strings"
)

// Links are built for exactly one session, independently of the active
// list filter. Do not retain the request target across archive scan steps.
type Link struct {
	ID, parent    string
	at            int64
	route, target string
	replay        bool
}

func (r *Row) Link() *Link {
	l := &Link{ID: r.ID, parent: r.Parent, at: r.At, replay: IsReplay(r.Parent, r.Source)}
	// On-disk record IDs are 24 characters. Bound even malformed imported
	// parent fields while retaining sibling equality.
	if len(l.parent) > 128 {
		l.parent = ":" + digest(l.parent)
	}
	if strings.TrimSpace(l.parent) == "" {
		l.parent = ""
	}
	path, _, _ := strings.Cut(r.Path, "?")
	if r.Pending || strings.TrimSpace(r.Method) == "" || strings.TrimSpace(path) == "" {
		return l
	}
	authority := "origin:" + r.Origin
	if r.Origin == "" {
		if r.Host == "" {
			return l
		}
		scheme, _, _ := strings.Cut(r.Protocol, "/")
		authority = "socket:" + digest(fold(r.Host)) + digest(scheme) + strconv.Itoa(r.Port)
	}
	l.route = digest(digest(authority) + digest(r.Method) + path)
	l.target = digest(r.Path)
	return l
}

type Relations struct {
	SameRoute       Group `json:"sameRoute"`
	LaterSameTarget Group `json:"laterSameTarget"`
	Replays         Group `json:"replays"`
}

// A missing parent still connects siblings. Do not follow a missing
// intermediate link by guessing from URLs. Cycles terminate via visited.
func Related(rows []*Link, id string, limit int, newest bool) (Relations, bool) {
	byID := make(map[string]int, len(rows))
	children := make(map[string][]string)
	for i, r := range rows {
		byID[r.ID] = i
		if r.parent != "" {
			children[r.parent] = append(children[r.parent], r.ID)
		}
	}
	pos, ok := byID[id]
	if !ok {
		return Relations{}, false
	}
	anchor := rows[pos]
	family := map[string]bool{id: true}
	queue := []string{id}
	add := func(member string) {
		if member != "" && !family[member] {
			family[member] = true
			queue = append(queue, member)
		}
	}
	for len(queue) > 0 {
		current := queue[0]
		queue = queue[1:]
		if i, found := byID[current]; found {
			add(rows[i].parent)
		}
		for _, child := range children[current] {
			add(child)
		}
	}
	out := Relations{Group{IDs: []string{}}, Group{IDs: []string{}}, Group{IDs: []string{}}}
	// Never reorder the scan's backing storage. Cancellation must leave
	// the previously committed prefix available to the same cursor.
	order := make([]int, len(rows))
	for i := range order {
		order[i] = i
	}
	if newest {
		slices.SortFunc(order, func(a, b int) int { return cmp.Or(cmp.Compare(rows[b].at, rows[a].at), cmp.Compare(b, a)) })
	}
	var later []int
	for _, i := range order {
		r := rows[i]
		if r.replay {
			if family[r.ID] && r.parent != "" {
				out.Replays.add(r.ID, limit)
			}
		} else if r.ID != id && anchor.route != "" && r.route == anchor.route {
			out.SameRoute.add(r.ID, limit)
			if r.target == anchor.target && r.at > anchor.at {
				later = append(later, i)
			}
		}
	}
	slices.SortStableFunc(later, func(a, b int) int { return cmp.Compare(rows[a].at, rows[b].at) })
	for _, i := range later {
		out.LaterSameTarget.add(rows[i].ID, limit)
	}
	return out, true
}
