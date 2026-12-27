package main

import (
	"context"
	"encoding/json"
	"slices"
)

// Match the phone's bounded protection log. In particular no paths, payloads,
// request headers, or capture references are available from a guard event.
type guardItem struct {
	ID       string `json:"id"`
	App      string `json:"app,omitempty"`
	IP       string `json:"ip,omitempty"`
	Host     string `json:"host,omitempty"`
	Port     int    `json:"port,omitempty"`
	Protocol string `json:"protocol,omitempty"`
	State    string `json:"state,omitempty"`
	At       int64  `json:"atMs"`
	Code     int    `json:"clientCode,omitempty"`
	Rule     string `json:"ruleName,omitempty"`
	Hits     []Hit  `json:"hits"`
}

type guardPage struct {
	toolPage[guardItem]
	Evicted    int64 `json:"evicted"`
	Incomplete bool  `json:"incomplete"`
}

func (c readClient) guardEvents(ctx context.Context, q pageRequest) (guardPage, error) {
	if !q.valid() {
		return guardPage{}, errReadInvalid
	}
	e := c.e
	e.mu.Lock()
	rev, events := e.guardRev, slices.Clone(e.guardLog)
	e.mu.Unlock()
	// The next page ends at an absolute sequence position. Arrivals do not
	// duplicate a row or shift a page. Fail if the ring has already lost it.
	key := readDigest(c.clientID, "guard_events", q.size())
	end, err := e.reads.resume(q.Cursor, key)
	if err != nil {
		return guardPage{}, err
	}
	dropped := rev - int64(len(events))
	if q.Cursor == "" {
		end = len(events)
	} else {
		if int64(end) <= dropped || int64(end) > rev {
			return guardPage{}, errReadCursor
		}
		end -= int(dropped)
	}
	out := guardPage{Evicted: dropped, Incomplete: dropped > 0}
	out.Version, out.Total = readDigest(e.reads.instance, "guard", rev), len(events)
	out.Items = []guardItem{}
	left := 960 << 10
	for end > 0 && len(out.Items) < q.size() {
		if err := ctx.Err(); err != nil {
			return guardPage{}, err
		}
		v := events[end-1]
		item := guardItem{v.ID, v.App, v.IP, v.Host, v.Port, v.Protocol, v.State, v.At, v.DeliveredCode, v.RuleName, append([]Hit{}, v.Hits...)}
		raw, err := json.Marshal(item)
		if err != nil || len(raw) > left {
			if len(out.Items) == 0 {
				return guardPage{}, errOutputLimit
			}
			break
		}
		out.Items = append(out.Items, item)
		end--
		left -= len(raw) + 1
	}
	if end > 0 {
		out.Next = e.reads.next(key, int(dropped)+end)
	}
	return out, ctx.Err()
}
