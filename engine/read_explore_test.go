package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func TestExploreShopActions(t *testing.T) {
	data, err := os.ReadFile("../tools/fixtures/sessions/shop-actions.axcap")
	if err != nil {
		t.Fatal(err)
	}
	e, root := newEngine(), t.TempDir()
	session := commitImport(t, e, root, "json", data).Session
	report, err := e.localReader(root).explore(t.Context(), exploreQuery{Session: session, Archive: true})
	if err != nil {
		t.Fatal(err)
	}
	marks := e.moments[session]
	if len(report.Rows) != 32 || len(marks) != 12 || report.Connections != 0 || report.Limited || report.Missing != 0 {
		t.Fatalf("rows %d, markers %d, connections %d, limited %t, missing %d", len(report.Rows), len(marks), report.Connections, report.Limited, report.Missing)
	}
	sites := map[string]bool{}
	routes := map[[3]string]bool{}
	protocols := map[string]int{}
	orders := map[string]int{}
	skus := map[string]int{}
	coupon := map[string]string{}
	var refund []int64
	for _, row := range report.Rows {
		if row.Partial {
			t.Fatal(row)
		}
		path := row.Pattern
		if path == "" {
			path = row.Path
		}
		routes[[3]string{row.Origin, row.Method, path}] = true
		sites[row.Origin] = true
		protocols[row.Protocol]++
		if row.Path == "/v2/returns/504" {
			refund = append(refund, row.At)
		}
		fields := row.Fields
		for _, message := range row.Messages {
			if row.Path == "/returns" && message.Index == 3 && !message.Outgoing &&
				slices.Contains(message.Fields, exploreField{Name: "stage", Source: "JSON", Kind: "string", Value: "refunded", Response: true}) {
				refund = append(refund, message.At)
			}
			fields = append(fields, message.Fields...)
		}
		for _, f := range fields {
			switch f.Name {
			case "orderId":
				orders[f.Value]++
			case "lines[].sku":
				skus[f.Value]++
			}
			if f.Value == "SAVE8" && !f.Hidden {
				coupon[f.Name] = row.Path
			}
		}
	}
	if len(sites) != 6 || len(routes) != 20 || protocols["WebSocket"] != 3 || protocols["gRPC"] != 2 || protocols["static"] != 2 ||
		orders["8721"] != 5 || orders["8722"] != 3 {
		t.Fatal(sites, routes, protocols, orders)
	}
	if skus["P-10"] != 2 || skus["T-14"] != 2 || !reflect.DeepEqual(coupon, map[string]string{
		"offers[].ref": "/v1/coupons", "voucher": "/v1/apply", "applied[].code": "/v2/baskets/B-336",
	}) {
		t.Fatal(skus, coupon)
	}
	// Rows are newest-first. The last push belongs between the two polls,
	// even though its connection started before the final marker.
	if len(refund) != 3 || !(marks[11].At < refund[1] && refund[1] < refund[2] && refund[2] < refund[0]) {
		t.Fatal(marks, refund)
	}
}

func TestExploreShop(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	session := importShop(t, e, root)
	before := e.snapshot(0)
	q := exploreQuery{Session: session, Rows: map[string]int64{}}
	for id, x := range e.rows {
		q.Rows[id] = x.changedAt
	}
	raw, _ := json.Marshal(q)
	value, err := e.execute(command{Op: "snapshot_explore", Read: raw, Path: root}, nil)
	if err != nil {
		t.Fatal(err)
	}
	live := value.(exploreReport)
	if live.Total != 6 || live.Missing != 0 || live.Limited || len(live.Rows) != 6 {
		t.Fatal(live)
	}
	first, cart, css := live.Rows[5], live.Rows[1], live.Rows[4]
	if first.Path != "/v2/items" || first.Protocol != "HTTP" || first.Code != 200 || first.Partial ||
		len(first.Fields) < 4 || first.Fields[1].Name != "tag" || first.Fields[2].Name != "tag" || first.Fields[1].Value == first.Fields[2].Value || css.Protocol != "static" {
		t.Fatal(first, css)
	}
	if !slices.Contains(cart.Fields, exploreField{Name: "qty", Source: "Form", Kind: "string", Value: "2"}) ||
		!slices.Contains(cart.Fields, exploreField{Name: "code", Source: "JSON", Kind: "number", Value: "1001", Response: true}) {
		t.Fatal(cart)
	}
	c := e.localReader(root)
	archive, err := c.explore(t.Context(), exploreQuery{Session: session, Archive: true})
	if err != nil {
		t.Fatal(err)
	}
	for i := range archive.Rows {
		archive.Rows[i].Offset = 0
	}
	if !reflect.DeepEqual(archive, live) || !reflect.DeepEqual(before, e.snapshot(0)) {
		t.Fatalf("archive changed the working set or read different records: %+v", archive)
	}
	q.Rows[first.ID]++
	q.Rows["missing"] = 1
	stale, err := c.explore(t.Context(), q)
	if err != nil || stale.Missing != 2 || len(stale.Rows) != 5 {
		t.Fatal(stale, err)
	}
	q.Session = "other"
	wrong, err := c.explore(t.Context(), q)
	if err != nil || wrong.Missing != 7 || len(wrong.Rows) != 0 {
		t.Fatal(wrong, err)
	}
	for _, invalid := range []exploreQuery{{}, {Session: session}, {Session: session, Rows: q.Rows, Archive: true}} {
		if _, err := c.explore(t.Context(), invalid); !errors.Is(err, errReadInvalid) {
			t.Error(invalid, err)
		}
	}
}

func TestExplorePreview(t *testing.T) {
	x := Exchange{
		Summary:  Summary{ID: "a", Path: "/v2/0//items/13/%2F/?q=ok", Method: "GET"},
		Request:  &Message{URL: "https://SHOP.test:443/v2/0//items/13/%2F/?q=ok&test&api_key=example", Headers: http.Header{"X-Test": {"never index"}}},
		Response: &Message{Body: []byte(`{"items":[{"n":0.30},{"n":"abc"}],"items[0]":"literal","nested":{"pwd":"example"}}`)},
	}
	var b explorer
	b.add(&x, 0)
	r := b.Rows[0]
	if r.Pattern != "/v2/{id}//items/{id}/%2F/" || r.Origin != "https://shop.test" || len(r.Fields) != 9 || r.Partial ||
		r.Fields[1].Name != "id#2" || r.Fields[3].Kind != "flag" || r.Fields[5].Name != "items[].n" || r.Fields[5].Value != "0.30" ||
		r.Fields[6].Name != "items[].n" || r.Fields[7].Name != `["items[0]"]` || !r.Fields[4].Hidden || !r.Fields[8].Hidden {
		t.Fatal(r)
	}
	encoded, _ := json.Marshal(r)
	if strings.Contains(string(encoded), "example") || strings.Contains(string(encoded), "never index") {
		t.Fatal(string(encoded))
	}
	x.Request.Body = []byte("last=fo")
	x.Request.Headers.Set("Content-Type", "application/x-www-form-urlencoded")
	x.Request.Size = 9
	x.Response.Partial = true
	b.add(&x, 0)
	if r = b.Rows[1]; !r.Partial || len(r.Fields) != 5 {
		t.Fatal(r)
	}
	x.Request.Body = []byte("complete=" + strings.Repeat("v", 257))
	x.Request.Size = int64(len(x.Request.Body))
	b.add(&x, 0)
	if f := b.Rows[2].Fields[5]; !f.Hidden || f.Value != "" {
		t.Fatal(f)
	}
	b.fields = exploreMaxFields - 1
	b.add(&x, 0)
	if r = b.Rows[3]; !b.Limited || !r.Partial || len(r.Fields) != 1 {
		t.Fatal(r)
	}
}

func TestExploreStream(t *testing.T) {
	x := Exchange{
		Summary: Summary{ID: "w", Application: "WebSocket", Method: "GET", Path: "/prices", MessageCount: 7},
		Request: &Message{URL: "https://shop.test/prices"},
		Messages: []StreamMessage{
			{At: 100, Outgoing: true, Kind: "text", Body: []byte(`{"sku":23}`)},
			{At: 200, Kind: "text", Body: []byte(`{"stock":1}`)},
			{At: 300, Kind: "text", Partial: true, Body: []byte(`{"stock":2}`)},
		},
	}
	var b explorer
	b.add(&x, 0)
	r := b.Rows[0]
	if r.Protocol != "WebSocket" || !r.Partial || len(r.Messages) != 3 || r.Messages[0].Index != 5 || r.Messages[0].Fields[0].Response ||
		!r.Messages[1].Fields[0].Response || r.Messages[1].Fields[0].Value != "1" || len(r.Messages[2].Fields) != 0 {
		t.Fatal(r)
	}
	b.messages = exploreMaxMessages - 1
	b.add(&x, 0)
	if !b.Limited || len(b.Rows[1].Messages) != 1 || b.Rows[1].Messages[0].Index != 7 {
		t.Fatal(b.Rows[1])
	}
}

func TestExploreRPC(t *testing.T) {
	e := newEngine()
	var b explorer
	x := Exchange{
		Summary: Summary{ID: "rpc", Method: "POST", Application: "gRPC", Path: "/prices"},
		Request: &Message{URL: "https://shop.test/prices?q=a", Headers: http.Header{"Content-Type": {"application/grpc+json"}}, Body: rpcPacket(0, []byte(`{"sku":1}`))},
	}
	b.add(&x, 0)
	if r := b.Rows[0]; r.Protocol != "gRPC" || r.Partial || len(r.Fields) != 2 || r.Fields[1].Name != "sku" {
		t.Fatal(r)
	}
	data, err := e.parseHTTP([]byte("POST /netlab.v1.Inventory/Watch HTTP/1.1\r\nHost: shop.test\r\nContent-Type: application/protobuf\r\nContent-Length: 2\r\n\r\n\x08\x01"), "https")
	if err != nil {
		t.Fatal(err)
	}
	b.add(&data, 0)
	if r := b.Rows[1]; !r.Partial || len(r.Fields) > 0 {
		t.Fatal(r)
	}
	_, b.schema, err = importSchema([]schemaFile{netlabSchema(t)})
	if err != nil {
		t.Fatal(err)
	}
	b.add(&data, 0)
	if r := b.Rows[2]; r.Partial || len(r.Fields) != 1 || r.Fields[0].Name != "id" || r.Fields[0].Value != "1" || r.Fields[0].Source != "Protobuf" {
		t.Fatal(r)
	}
}
