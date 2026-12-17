package main

import (
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

func TestMessageHistoryPageAndSnapshot(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	_, session, _ := e.config()
	for i := 0; i < 2; i++ {
		x := e.record(flow{Application: "WebSocket"}, session)
		e.put(x)
		for j := 0; j < 70; j++ {
			e.addMessage(x.ID, StreamMessage{Kind: "文本", Size: 1, Body: []byte("a"), Outgoing: j%2 == 0})
		}
	}
	latest, err := e.messageHistory(session, messageQuery{})
	if err != nil || latest.Count != 128 || latest.Total != 140 || latest.Pages != 2 || latest.Retained != 128 ||
		len(latest.Items) != 100 || latest.Items[0].Index != 70 {
		t.Fatalf("unexpected results: %+v %v", latest, err)
	}
	oldest, err := e.messageHistory(session, messageQuery{Oldest: true, Page: 999})
	if err != nil || len(oldest.Items) != 28 || oldest.Page != 1 || oldest.Items[27] != latest.Items[0] {
		t.Fatalf("clamp and order: %+v %v", oldest, err)
	}
	out, err := e.messageHistory(session, messageQuery{IDs: []string{latest.Items[0].ID}, Direction: "out"})
	if err != nil || out.Total != 70 || out.Count != 32 || out.Items[0].Index != 69 || !out.Items[0].Outgoing {
		t.Fatalf("filtered: %+v %v", out, err)
	}
	empty, _ := e.messageHistory(session, messageQuery{IDs: []string{}})
	if empty.Count != 0 || empty.Total != 0 {
		t.Fatal("empty selection widened")
	}
	if other, _ := e.messageHistory("another", messageQuery{}); other.Count != 0 {
		t.Fatal("cross-session result")
	}
	if _, err := e.messageHistory(session, messageQuery{Direction: "unknown"}); err == nil {
		t.Fatal("invalid direction accepted")
	}
	if _, err := e.messageHistory(session, messageQuery{Search: searchOptions{Term: "[", Regex: true}}); err == nil {
		t.Fatal("invalid regex accepted")
	}

	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < 200; i++ {
			e.addMessage(latest.Items[0].ID, StreamMessage{Kind: "文本", Body: []byte("new")})
		}
	}()
	for range 50 {
		if _, err := e.messageHistory(session, messageQuery{Search: searchOptions{Term: "new"}}); err != nil {
			t.Fatal(err)
		}
	}
	select {
	case <-done:
	case <-ctx.Done():
		t.Fatal("unexpected cancellation")
	case <-time.After(2 * time.Second):
		t.Fatal("blocked capture")
	}
}

func TestMessageProtocolAndKindChoices(t *testing.T) {
	e := newEngine()
	for i, f := range []flow{{Protocol: "MQTT/5.0"}, {Application: "WebSocket"}} {
		x := e.record(f, "session")
		x.MessageCount = i + 2
		x.Messages = []StreamMessage{{Kind: []string{"PUBLISH", "文本"}[i]}}
		e.put(x)
	}
	result, err := e.messageHistory("session", messageQuery{Protocol: "MQTT"})
	if err != nil || result.Count != 1 || result.Total != 2 || result.Connections != 1 ||
		result.Items[0].Kind != "PUBLISH" || !slices.Equal(result.Kinds["WebSocket"], []string{"文本"}) ||
		!slices.Equal(result.Kinds["MQTT"], []string{"PUBLISH"}) || len(result.Kinds[""]) != 2 {
		t.Fatalf("protocol counts and filter choices: %+v, %v", result, err)
	}
	if _, err := e.messageHistory("session", messageQuery{Protocol: "http"}); err == nil {
		t.Error("invalid message protocol accepted")
	}
}

func TestMessageHistorySearchBoundsAndBinary(t *testing.T) {
	e := newEngine()
	x := e.record(flow{Protocol: "MQTT/5.0"}, "s")
	x.MessageCount = 10
	x.Messages = []StreamMessage{
		{Kind: "PUBLISH", At: 123, Topic: strings.Repeat("中文", 200) + "orders", Body: []byte("notice")},
		{Kind: "PUBLISH", At: 125, Topic: "local", Body: []byte(strings.Repeat("🍊", 500) + "Orders 99"), Partial: true},
		{Kind: "二进制", At: 124, Body: []byte("\x00orders")},
		{Kind: "文本", At: 123, Body: []byte("orders"), Encoding: "permessage-deflate"},
	}
	e.put(x)
	res, err := e.messageHistory("s", messageQuery{Search: searchOptions{Term: "orders"}})
	if err != nil || res.Count != 2 || !strings.Contains(res.Items[1].Topic, "orders") || !strings.Contains(res.Items[0].Preview, "Orders") ||
		len(res.Items[0].Preview) > 512 || !utf8.ValidString(res.Items[0].Preview) || res.Items[0].Index != 8 || !res.Items[0].Partial {
		t.Fatalf("message search: %+v %v", res, err)
	}
	res, err = e.messageHistory("s", messageQuery{Kind: "PUBLISH", Search: searchOptions{Term: "orders", CaseSensitive: true}})
	if err != nil || res.Count != 1 || res.Items[0].Index != 7 {
		t.Fatalf("match: %+v %v", res, err)
	}
}

func TestWebSocketCloseDetailsAreSearchableWithoutChangingCapturedBytes(t *testing.T) {
	e := newEngine()
	x := e.record(flow{Application: "WebSocket"}, "session")
	x.MessageCount = 9
	x.Messages = []StreamMessage{
		{Kind: "Close", Body: []byte("\x03\xe8done\n再见"), Outgoing: true},
		{Kind: "Close", Body: []byte("\x03\xe8")},
	}
	e.put(x)
	const want = `1000 · "done\n再见"`
	list, err := e.messageHistory("session", messageQuery{Search: searchOptions{Term: "Done"}})
	if err != nil || list.Count != 1 || list.Items[0].Index != 8 || list.Items[0].Preview != want {
		t.Fatalf("close search: %+v %v", list, err)
	}
	result, err := e.search("session", searchOptions{Term: "1000", Scope: "messages"})
	if err != nil || len(result.Matches) != 1 || result.Matches[0].MessageIndex != 8 {
		t.Fatalf("full search: %+v %v", result, err)
	}
	detail, err := e.execute(command{Op: "detail", ID: x.ID}, nil)
	if err != nil {
		t.Fatal(err)
	}
	frames := detail.(Exchange).Messages
	if frames[0].CloseInfo != want || frames[1].CloseInfo != "1000" || string(frames[0].Body) != "\x03\xe8done\n再见" {
		t.Fatal("incorrect close detail", frames)
	}
	stored, _ := e.lookup(x.ID)
	if stored.Messages[0].CloseInfo != "" || stored.Messages[1].CloseInfo != "" {
		t.Fatal("derived fields leaked into archive")
	}
	for _, m := range []StreamMessage{
		{Kind: "Close"}, {Kind: "Close", Body: []byte{3}}, {Kind: "Close", Body: make([]byte, 126)},
		{Kind: "Close", Body: []byte{3, 232}, Partial: true}, {Kind: "二进制", Body: []byte{3, 232}},
	} {
		if m.closeInfo() != "" {
			t.Fatal("invalid close preview", m)
		}
	}
	if (StreamMessage{Kind: "Close", Body: []byte{3, 232, 255}}).closeInfo() != "1000" {
		t.Fatal("invalid reason should not appear")
	}
}

func TestTextSearchComplementAndParameterFlag(t *testing.T) {
	e := newEngine()
	for i, s := range []string{"?q=1", "?", "", ""} {
		x := e.record(flow{}, "history")
		x.Method = "POST"
		x.Request = &Message{URL: "https://api.example.test/items" + s}
		if i == 2 || i == 3 {
			x.Request.Headers = http.Header{"Content-Type": {"application/x-www-form-urlencoded; charset=utf-8"}}
		}
		if i == 2 {
			x.Request.Body = []byte("q=test")
		}
		e.put(x)
		y, _ := e.lookup(x.ID)
		if y.HasParameters != (i == 0 || i == 2) {
			t.Errorf("parameters for #%d = %v", i, y.HasParameters)
		}
	}
	found, err := e.search("history", searchOptions{Scope: "request", Term: "q="})
	if err != nil || found.Count != 4 || len(found.Matches) != 2 || len(found.Unmatched) != 2 {
		t.Fatalf("incomplete partition: %+v, %v", found, err)
	}
	for _, hit := range found.Matches {
		for _, other := range found.Unmatched {
			if hit.ID == other {
				t.Fatal("overlap")
			}
		}
	}
}
