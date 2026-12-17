package main

import (
	"errors"
	"slices"
	"time"
)

var errUnknownFrame = errors.New("unrecognized message framing")

// Completed application messages are distinct from the HTTP upgrade exchange.
// The retained tail is bounded by both count and bytes, including on idle,
// long-lived connections with a large number of zero-length messages.
type StreamMessage struct {
	At       int64
	Outgoing bool
	Kind     string
	Size     int64
	Body     []byte `json:",omitempty"`
	Partial  bool   `json:",omitempty"`
	Encoding string `json:",omitempty"`
	Topic    string `json:",omitempty"`
}

func (m StreamMessage) weight() int {
	return len(m.Body) + len(m.Topic) + len(m.Kind) + len(m.Encoding)
}

func (e *Engine) addMessage(id string, m StreamMessage) {
	e.mu.Lock()
	defer e.mu.Unlock()
	x, ok := e.rows[id]
	if !ok || x.Session != e.session || e.cfg.Mode != "debug" {
		return
	}
	m.At = time.Now().UnixMilli()
	x.MessageCount++
	x.Duration = m.At - x.At
	if !m.Outgoing {
		x.Size += m.Size
	}
	// Keep the old slice immutable for concurrent details and archive readers.
	budget := bodyLimit - m.weight()
	i := len(x.Messages)
	for i > 0 && len(x.Messages)-i < 63 && x.Messages[i-1].weight() <= budget {
		i--
		budget -= x.Messages[i].weight()
	}
	x.Messages = append(slices.Clone(x.Messages[i:]), m)
	e.putLocked(x)
}

func (e *Engine) endMessages(id string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	x, ok := e.rows[id]
	if !ok || x.Session != e.session {
		return
	}
	x.State = "连接结束"
	x.Duration = time.Now().UnixMilli() - x.At
	e.putLocked(x)
}
