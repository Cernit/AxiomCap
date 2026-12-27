package main

import (
	"encoding/json"
	"slices"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/query"
)

func TestSessionListExportPinsSelection(t *testing.T) {
	f := newListFixture(t)
	ids := make([]string, 0, 5200)
	var last Exchange
	for i := range 5200 {
		last = f.insert(i)
		ids = append(ids, last.ID)
		if i%400 == 0 {
			deadline := time.Now().Add(10 * time.Second)
			for f.recordings[f.id].pending.Load() > 0 && time.Now().Before(deadline) {
				time.Sleep(time.Millisecond)
			}
		}
	}
	page := f.run("sessionIDs", listQuery{Filter: query.Filter{Order: "oldest"}})
	if page.More || !slices.Equal(ids, page.IDs) {
		t.Fatal(page.More, len(page.IDs), page.Unreadable)
	}
	q := exportRequest{Session: f.id, Format: "json", IDs: page.IDs, Comments: true, Bodies: true}
	if err := (readClient{}).validateExport(q); err != errReadInvalid {
		t.Fatal("paired selection limit changed")
	}
	cmd, review := reviewPhoneExport(t, f.Engine, phoneExport(t, f.root, "sessionList", q))
	if review.Count != len(ids) || review.Source != "session" || !review.ExceedsImportLimits {
		t.Fatal(review)
	}
	for i := 0; i < 580; i++ {
		f.insert(6000 + i)
	}
	// The original last row has left RAM. Its committed revision and all
	// other selected rows are stable despite these new arrivals.
	verify := func(data []byte) {
		t.Helper()
		var archive struct {
			Rows []struct {
				ID       string
				Response *Message
			}
		}
		if err := json.Unmarshal(data, &archive); err != nil || len(archive.Rows) != len(ids) {
			t.Fatal(err, len(archive.Rows))
		}
		for i, r := range archive.Rows {
			if r.ID != ids[i] || r.Response == nil || len(r.Response.Body) == 0 {
				t.Fatal(i, r.ID, ids[i])
			}
		}
	}
	verify(writeReviewedExport(t, f.Engine, cmd, review))
	cmd, _ = reviewPhoneExport(t, f.Engine, phoneExport(t, f.root, "sessionSelection", q))
	last.Code = 503
	f.updateCapture(last)
	assertStaleExport(t, f.Engine, cmd)
	stopDisk(t, f.Engine)
	f.Engine = newEngine()
	slices.Reverse(ids)
	q.IDs = ids
	cmd, review = reviewPhoneExport(t, f.Engine, phoneExport(t, f.root, "sessionSelection", q))
	if review.Count != len(ids) || review.Source != closedHistory {
		t.Fatal(review)
	}
	verify(writeReviewedExport(t, f.Engine, cmd, review))
	q.Format = "har"
	q.IDs = ids[:700]
	cmd, review = reviewPhoneExport(t, f.Engine, phoneExport(t, f.root, "sessionList", q))
	if review.Count != 700 {
		t.Fatal(review)
	}
	var har struct {
		Log struct {
			Entries []struct{ Request struct{ URL string } }
		}
	}
	data := writeReviewedExport(t, f.Engine, cmd, review)
	if err := json.Unmarshal(data, &har); err != nil || len(har.Log.Entries) != 700 || har.Log.Entries[0].Request.URL != "https://example.test/list/5199" {
		t.Fatal("wrong HAR order", err, len(har.Log.Entries))
	}
}
