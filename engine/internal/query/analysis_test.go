package query

import (
	"context"
	"errors"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func TestMeasuredAndWaterfall(t *testing.T) {
	base := Row{Origin: "https://one", Method: "GET", Code: 200, State: "已完成", Duration: 10, At: 100}
	var samples []*Sample
	for i, change := range []func(*Row){
		func(r *Row) { r.Duration = 0 },
		func(r *Row) { r.State = "已修改"; r.DeliveredCode = 200; r.Code = 503 },
		func(r *Row) { r.WaitMs = 2000 },
		func(r *Row) { r.Duration = 400 },
		func(r *Row) { r.Simulated = true },
		func(r *Row) { r.TimingMissing = true },
		func(r *Row) { r.Pending = true },
		func(r *Row) { r.Source = "离线明文" },
		func(r *Row) { r.State = "传输中" },
		func(r *Row) { r.Code = 101 },
		func(r *Row) { r.Duration = -1 },
		func(r *Row) { r.Code = 0; r.DeliveredCode = 403 },
	} {
		r := base
		r.ID = string(rune('a' + i))
		r.At += int64(i)
		change(&r)
		if r.Measured() != (i < 4) {
			t.Error("measurement", i)
		}
		samples = append(samples, r.Sample())
	}
	summary := Summarize(samples, true, true, 20)
	l := summary.Latency
	if l.Count != 4 || *l.P50 != 10 || *l.P95 != 400 || *l.Longest != 400 || summary.Span != 2012 ||
		summary.Start != 100 || summary.Failures != 1 || len(summary.Timeline) != len(samples) ||
		!slices.Equal(summary.Ranked, []Ranked{{"d", 400}, {"b", 10}, {"c", 10}, {"a", 0}}) {
		t.Fatal(summary)
	}
	if got := Summarize(samples[4:], false, false, 1); got.Latency != (Latency{}) || len(got.Ranked) != 0 {
		t.Fatal(got)
	}
	base.Origin = ""
	without := []*Sample{base.Sample()}
	if Summarize(without, true, true, 1).HTTP != 0 || Summarize(without, false, true, 1).HTTP != 1 {
		t.Error("mixing waterfall and overview")
	}
}

func TestRouteGroupingAndDiagnosis(t *testing.T) {
	rows := []Row{
		{ID: "a", Origin: "https://a:8443", Method: "GET", Path: "/one%2Ftwo?q=1", Code: 503, DeliveredCode: 200, State: "已修改", Duration: 2, Protocol: "HTTPS/2", App: "app"},
		{ID: "b", Origin: "https://a:8443", Method: "GET", Path: "/one%2Ftwo?q=2", Code: 200, State: "已完成", Duration: 4, Simulated: true, Protocol: "HTTP/2", Skipped: true},
		{ID: "c", Origin: "https://a:8443", Method: "GET", Path: "/one/two", Code: 200, State: "已完成", Duration: 1, Partial: true},
		{ID: "d", Origin: "https://a:8443", Method: "POST", Path: "/one/two/", Code: 200, State: "已完成", Duration: 4, Parent: "c"},
		{ID: "e", Origin: "https://a", Method: "GET", Path: "/one/two", Code: 0, State: "连接失败", TLSReason: "handshake"},
		{ID: "f", Protocol: "TLS", TLSReason: "secret string", MessageCount: 3, FindingCount: 2},
		{ID: "g", Protocol: "TLS", State: "连接结束", TLSReason: "auto_bypass"},
	}
	var samples, masked []*Sample
	for i := range rows {
		s := rows[i].Sample()
		samples = append(samples, s)
		masked = append(masked, rows[i].AnonymousSample(true))
	}
	sites, err := Sites(t.Context(), samples, "", true, 10)
	if err != nil || len(sites) != 2 || sites[0].Count != 4 || len(sites[0].Routes) != 3 {
		t.Fatal(sites, err)
	}
	first := sites[0].Routes[0]
	if first.Count != 2 || first.Failures != 1 || !slices.Equal(first.Codes, []int{200}) ||
		first.Slowest != 4 || *first.Latency.P95 != 2 || first.Latency.Count != 1 || !slices.Equal(first.IDs, []string{"a", "b"}) {
		t.Fatal(first)
	}
	if got := ByLatency(sites); got[0].IDs[0] != "d" || got[3].Latency.P95 != nil {
		t.Fatal(got)
	}
	if got, _ := Sites(t.Context(), samples, " get /ONE%2f ", false, 10); len(got) != 1 || got[0].Count != 2 {
		t.Fatal(got)
	}
	if got, _ := Sites(t.Context(), samples, "a:8443", false, 10); len(got) != 1 || got[0].Count != 4 {
		t.Fatal(got)
	}
	if got, err := GroupSites(t.Context(), masked, 1); err != nil || got.Origins != 2 || got.Routes != 4 || len(got.TopRoutes) != 1 ||
		got.TopRoutes[0].ID != "a" || got.TopSites[0].Count != 4 {
		t.Fatal(got, err)
	}
	d := Diagnose(samples, 1)
	if d["captured"].Count != 6 || d["parsed"].Count != 4 || d["tls"].Count != 3 || len(d["tls"].IDs) != 1 || d["unknownApp"].Count != 5 {
		t.Fatal(d)
	}
	for name, id := range map[string]string{"https": "a", "http": "b", "failure": "a", "skipped": "b", "handshake": "e", "auto_bypass": "g", "partial": "c", "otherTLS": "f"} {
		if !reflect.DeepEqual(d[name], Group{1, []string{id}}) {
			t.Error(name, d[name])
		}
	}
	if _, ok := d["secret string"]; ok {
		t.Fatal("raw TLS key")
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := Sites(ctx, samples, "", false, 2); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	if _, err := GroupSites(ctx, masked, 2); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
}

func TestLinksAcrossMissingParentsAndCycles(t *testing.T) {
	var links []*Link
	for _, p := range [][2]string{{"sibling", "root"}, {"grandchild", "child"}, {"child", "root"}, {"other", "else"}, {"u", "v"}, {"v", "u"}} {
		links = append(links, (&Row{ID: p[0], Parent: p[1]}).Link())
	}
	for _, tc := range []struct {
		id   string
		rows []*Link
		want []string
	}{
		{"grandchild", links, []string{"sibling", "grandchild", "child"}},
		{"grandchild", links[:2], []string{"grandchild"}},
		{"u", links, []string{"u", "v"}},
	} {
		rel, ok := Related(tc.rows, tc.id, 100, false)
		if !ok || !slices.Equal(rel.Replays.IDs, tc.want) || rel.SameRoute.Count != 0 {
			t.Fatal(rel)
		}
	}
	if _, ok := Related(links, "root", 1, false); ok {
		t.Fatal("missing anchor")
	}
}

func TestLinksRequireSameAuthorityAndEscapedPath(t *testing.T) {
	base := Row{ID: "source", Path: "/a%2Fb?q", Method: "GET", Host: "EXAMPLE.test", Port: 443, Protocol: "HTTPS/2", At: 5}
	links := []*Link{base.Link()}
	for i, change := range []func(*Row){
		func(r *Row) { r.Host = "example.test"; r.Protocol = "HTTPS/1.1"; r.At = 9 },
		func(r *Row) { r.Path = "/a%2Fb?q=1" },
		func(r *Row) { r.At = 7 },
		func(r *Row) { r.At = 5 },
		func(r *Row) { r.Host = "" },
		func(r *Row) { r.Origin = "https://example.test" },
		func(r *Row) { r.Port++ },
		func(r *Row) { r.Protocol = "HTTP/2" },
		func(r *Row) { r.Pending = true },
		func(r *Row) { r.Method = "POST" },
		func(r *Row) { r.Path = "/a/b?q" },
		func(r *Row) { r.Parent = "source" },
	} {
		r := base
		r.At = 6
		r.ID = string(rune('a' + i))
		change(&r)
		links = append(links, r.Link())
	}
	got, ok := Related(links, "source", 3, true)
	if !ok || got.SameRoute.Count != 4 || !slices.Equal(got.SameRoute.IDs, []string{"a", "c", "b"}) ||
		!slices.Equal(got.LaterSameTarget.IDs, []string{"c", "a"}) || !slices.Equal(got.Replays.IDs, []string{"l"}) {
		t.Fatal(got)
	}
}

func TestAnalysisTiesAndStableOrder(t *testing.T) {
	var samples []*Sample
	for i, route := range []Site{
		{"https://z", "GET", "/a"}, {"https://z", "POST", "/a"},
		{"https://a", "GET", "/\ue000"}, {"https://a", "GET", "/😀"},
	} {
		r := Row{ID: string(rune('a' + i)), Origin: route.Origin, Method: route.Method, Path: route.Path,
			State: "已完成", Code: 200, At: 1, Size: int64(i)}
		samples = append(samples, r.Sample())
		if r.AnonymousSample(false).site != (Site{}) {
			t.Fatal("ungranted site")
		}
	}
	ordered := OrderSamples(samples, Filter{Order: "size"})
	if got := Summarize(ordered, false, true, 2); got.Ranked[0].ID != "d" || got.Ranked[1].ID != "c" || *got.Latency.P50 != 0 {
		t.Fatal(got)
	}
	sites, err := Sites(t.Context(), ordered, "", false, 10)
	if err != nil || sites[0].origin != "https://a" || sites[0].Routes[0].Scope.Path != "/😀" || sites[1].Routes[0].Scope.Method != "GET" {
		t.Fatal(sites, err)
	}
	top, err := GroupSites(t.Context(), samples, 1)
	if err != nil || top.TopSites[0].ID != "a" || top.TopRoutes[0].ID != "a" || len(top.TopRoutes) != 1 {
		t.Fatal(top, err)
	}
}

func TestVeryLongMissingParent(t *testing.T) {
	parent := strings.Repeat("x", 5000)
	a, b := Row{ID: "a", Parent: parent}, Row{ID: "b", Parent: parent}
	links := []*Link{a.Link(), b.Link()}
	got, ok := Related(links, a.ID, 10, true)
	if !ok || len(links[0].parent) > 128 || got.Replays.Count != 2 {
		t.Fatal(got)
	}
}

// Check cancellation between grouping and reducing routes, even when the
// first phase has already populated the entire index.
type cancelOnReduction struct {
	context.Context
	cancel  context.CancelFunc
	checked bool
}

func (c *cancelOnReduction) Err() error {
	if c.checked {
		c.cancel()
	}
	c.checked = true
	return c.Context.Err()
}

func TestSiteReductionCancellation(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	rows := []*Sample{(&Row{ID: "r", Method: "GET", Origin: "https://host", Path: "/"}).Sample()}
	if sites, err := Sites(&cancelOnReduction{ctx, cancel, false}, rows, "", false, 10); sites != nil || !errors.Is(err, context.Canceled) {
		t.Fatal(sites, err)
	}
}
