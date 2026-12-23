package main

import (
	"errors"
	"fmt"
	"slices"
	"strings"
	"time"
	"unicode/utf8"
)

// Markers are session metadata, independent of the retention budget, capture
// counts, rules, search, plugins and HAR output. Never create a fake packet.
const maxMoments = 128

type moment struct {
	ID, Label string
	At        int64
}

func validMomentLabel(label string) bool {
	label = strings.TrimSpace(label)
	return utf8.ValidString(label) && utf8.RuneCountInString(label) <= 60 && !strings.ContainsAny(label, "\r\n\x00")
}

func (e *Engine) markMoment(session, label string) (moment, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.control.active != nil {
		return moment{}, errReadBusy
	}
	return e.markMomentLocked(session, label)
}

func (e *Engine) markMomentLocked(session, label string) (moment, error) {
	label = strings.TrimSpace(label)
	if !validMomentLabel(label) {
		return moment{}, errors.New("标记名称限一行、60 个字符")
	}
	if e.cfg.Mode != "debug" || session == "" || session != e.session {
		return moment{}, errors.New("本次抓包已结束")
	}
	marks := e.moments[session]
	if len(marks) >= maxMoments {
		return moment{}, errors.New("每次抓包最多 128 个时间标记")
	}
	if label == "" {
		label = fmt.Sprintf("标记 %d", len(marks)+1)
	}
	m := moment{ID: uid(), Label: label, At: time.Now().UnixMilli()}
	// No shared slices are mutated after publication to the async writer.
	marks = append(slices.Clip(marks), m)
	e.moments[session] = marks
	if r := e.recordings[session]; r != nil {
		r.moments.Store(&marks)
	}
	return m, nil
}

func (e *Engine) pruneMomentsLocked(id string) {
	if len(e.moments[id]) == 0 || (e.cfg.Mode == "debug" && id == e.session) {
		return
	}
	for _, x := range e.rows {
		if x.Session == id {
			return
		}
	}
	delete(e.moments, id)
}

type archiveData struct {
	Version int
	Rows    []Exchange
	Moments []moment `json:",omitempty"`
}
