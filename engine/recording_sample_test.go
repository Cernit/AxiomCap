package main

import (
	"os"
	"slices"
	"testing"
)

func TestBundledSamplesStayClosedUntilOpened(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	for range rowLimit {
		e.put(e.record(flow{Host: "original.test"}, "original"))
	}
	order := slices.Clone(e.order)
	for _, tc := range []struct {
		asset, format, source string
		rows, moments         int
	}{
		{"shop-actions.axcap", "json", jsonSource, 32, 12},
		{"shop.har", "har", harSource, 6, 0},
		{"netlab.axcap", "json", jsonSource, 7, 2},
	} {
		data, err := os.ReadFile("../tools/" + tc.asset)
		if err != nil {
			t.Fatal(err)
		}
		cmd := command{Op: "recordSample", Path: root, Action: tc.format, ID: tc.asset, Data: data}
		if _, err := e.execute(cmd, nil); err != nil {
			t.Fatal(err)
		}
		if !slices.Equal(order, e.order) || e.dropped != 0 || len(e.moments) != 0 || len(e.history.stores) != 0 {
			t.Fatal("installing a sample changed the working set")
		}
		cold := newEngine()
		list := diskCall(t, cold, command{Op: "recordList", Path: root})["Items"].([]recordingStatus)
		i := slices.IndexFunc(list, func(m recordingStatus) bool { return m.Sample == tc.asset })
		if i < 0 || list[i].Count != tc.rows || list[i].Source != tc.source || list[i].Active || list[i].Issue != "" {
			t.Fatalf("incorrect sample metadata for %s: %+v", tc.asset, list)
		}
		id := list[i].ID
		diskCall(t, cold, command{Op: "recordOpen", Path: root, Session: id})
		if len(cold.rows) != tc.rows || len(cold.moments[id]) != tc.moments {
			t.Fatalf("incomplete sample %s", tc.asset)
		}
		for _, row := range cold.rows {
			if row.Session != id || row.Source != tc.source || !row.ReadOnly || row.CanReplay || row.Ticket != "" {
				t.Fatalf("unexpected row from %s: %+v", tc.asset, row.Summary)
			}
		}
	}
	if e.history.revision != 3 {
		t.Fatal("installations were not published to history")
	}
}

func TestSampleProvenanceIsLocalToTheArchive(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	cmd := command{Op: "recordSample", Path: root, ID: "shop.har", Action: "har", Data: []byte("{}")}
	if _, err := e.execute(cmd, nil); err == nil {
		t.Fatal("saved an invalid sample")
	}
	cmd.Data = sampleHAR(t)
	if _, err := e.execute(cmd, nil); err != nil {
		t.Fatal(err)
	}
	// An ordinary import of the same data must remain a separate user document.
	user := commitImport(t, e, root, "har", cmd.Data).Session
	list := diskCall(t, e, command{Op: "recordList", Path: root})["Items"].([]recordingStatus)
	if len(list) != 2 {
		t.Fatal(list)
	}
	for _, m := range list {
		if m.ID == user {
			if m.Sample != "" {
				t.Fatal("document inherited sample label")
			}
		} else {
			if m.Sample != cmd.ID {
				t.Fatal("lost sample label")
			}
			deleteRecording(t, e, root, m.ID)
		}
	}
	list = diskCall(t, e, command{Op: "recordList", Path: root})["Items"].([]recordingStatus)
	if len(list) != 1 || list[0].ID != user || len(e.rows) != 6 {
		t.Fatal("deleting the example affected the imported document")
	}
}

func TestSampleIdentitySurvivesPersonalNotes(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	cmd := command{Op: "recordSample", Path: root, ID: "shop.har", Action: "har", Data: sampleHAR(t)}
	if _, err := e.execute(cmd, nil); err != nil {
		t.Fatal(err)
	}
	list := command{Op: "recordList", Path: root}
	id := diskCall(t, e, list)["Items"].([]recordingStatus)[0].ID
	open := command{Op: "recordOpen", Path: root, Session: id}
	diskCall(t, e, open)
	row := e.order[0]
	if err := e.annotate(id, row, "blue", "my note"); err != nil {
		t.Fatal(err)
	}
	if err := e.waitChanges(id); err != nil {
		t.Fatal(err)
	}
	cold := newEngine()
	items := diskCall(t, cold, list)["Items"].([]recordingStatus)
	if len(items) != 1 || items[0].ID != id || items[0].Sample != cmd.ID {
		t.Fatal("personal edits changed the example's identity")
	}
	diskCall(t, cold, open)
	if cold.rows[row].Comment != "my note" || cold.rows[row].Highlight != "blue" {
		t.Fatal("personal note or highlight lost after reopening the example")
	}
}
