package main

import (
	"encoding/json"
	"strconv"
	"testing"
)

func (f listFixture) noteTargets(ids ...string) []recordTarget {
	f.t.Helper()
	raw, _ := json.Marshal(map[string]any{"IDs": ids})
	got, err := f.execute(command{Op: "sessionTargets", Path: f.root, Session: f.id, Read: raw}, nil)
	if err != nil {
		f.t.Fatal(err)
	}
	rows := got.(map[string]any)["Rows"].([]listTarget)
	targets := make([]recordTarget, len(rows))
	for i, row := range rows {
		if row.ID != ids[i] || row.Session != f.id {
			f.t.Fatal(row)
		}
		targets[i] = recordTarget{row.ID, strconv.FormatInt(row.RowVersion, 10)}
	}
	return targets
}

func TestSessionNotesBeyondMemory(t *testing.T) {
	f := newListFixture(t)
	first := f.insert(0)
	original := f.noteTargets(first.ID)
	var last Exchange
	for i := 1; i <= 1120; i++ {
		last = f.insert(i)
	}
	color, note := "red", "  first note  "
	apply := func(q annotationRequest, want int, wantErr error) {
		t.Helper()
		raw, _ := json.Marshal(q)
		got, err := f.execute(command{Op: "records_annotate", Path: f.root, Read: raw}, nil)
		if err != wantErr {
			t.Fatalf("got %v, want %v", err, wantErr)
		}
		if err == nil {
			r := got.(mutationResult)
			if r.State != "succeeded" || r.Changed == nil || *r.Changed != want {
				t.Fatal(r)
			}
		}
	}
	before := f.captureDropped
	q := annotationRequest{ID: uid(), Session: f.id, Source: "session", Targets: original, Comment: &note}
	apply(q, 1, nil)
	apply(q, 1, nil) // same receipt
	q.ID = uid()
	apply(q, 0, errReadRevision)
	q = annotationRequest{ID: uid(), Session: f.id, Source: "session", Targets: f.noteTargets(first.ID, last.ID), Highlight: &color}
	apply(q, 2, nil)
	if x := f.detail(first.ID); x.Comment != "first note" || x.Highlight != "red" || x.Path != first.Path {
		t.Fatal(x.Summary)
	}
	if _, ok := f.rows[first.ID]; ok || f.rows[last.ID].Highlight != "red" || f.captureDropped != before {
		t.Fatal("working set disturbed")
	}
	first.State = "已结束"
	f.updateCapture(first)
	if x := f.detail(first.ID); x.Comment != "first note" || x.Highlight != "red" || x.State != "已结束" {
		t.Fatal(x.Summary)
	}
	stopDisk(t, f.Engine)
	f.Engine = newEngine()
	if x := f.detail(first.ID); x.Comment != "first note" || x.Highlight != "red" {
		t.Fatal(x.Summary)
	}
	blue := "blue"
	stale := annotationRequest{ID: uid(), Session: f.id, Source: "session", Targets: f.noteTargets(last.ID, first.ID), Highlight: &blue}
	apply(annotationRequest{ID: uid(), Session: f.id, Source: "session", Targets: f.noteTargets(first.ID), Highlight: &blue}, 1, nil)
	apply(stale, 0, errReadRevision)
	if x := f.detail(last.ID); x.Highlight != "red" {
		t.Fatal("partially changed stale batch")
	}
	f.Engine = newEngine()
	if x := f.detail(first.ID); x.Comment != "first note" || x.Highlight != "blue" {
		t.Fatal(x.Summary)
	}
	if len(f.rows) != 0 {
		t.Fatal("restored rows into another session")
	}
	q.Instance = f.reads.instance
	if err := (readClient{e: f.Engine, clientID: "paired"}).validateAnnotation(&q); err != errReadScope {
		t.Fatal(err)
	}
}
