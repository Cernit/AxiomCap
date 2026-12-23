package workspace

import (
	"reflect"
	"strings"
	"testing"
)

func TestImportScopeAndGuard(t *testing.T) {
	old := Legacy{Target: "dev.old", AppGroups: `[{},{"Name":"保留","Packages":["dev.b","dev.a"]},{"Name":"保留","Packages":["dev.c"]}]`,
		BudgetMiB: 128, BodyKiB: 7}
	s, guard := old.Import()
	if guard != "dev.old" || !reflect.DeepEqual(s.Target, Selection{"include", []string{"dev.old"}}) ||
		s.Recording != (Limits{128, 8192}) || !reflect.DeepEqual(s.Groups, []Group{{"保留", []string{"dev.b", "dev.a"}}}) {
		t.Fatal(s, guard)
	}
	old.GuardTarget = new("dev.guard")
	old.CaptureApps = new(`{"Mode":"exclude","Packages":["dev.b","dev.a"]}`)
	if s, _ := old.Import(); s.Target.Valid() {
		t.Fatal("allowed conflicting legacy forms")
	}
	old.Target = ""
	s, guard = old.Import()
	if guard != "dev.guard" || !reflect.DeepEqual(s.Target, Selection{"exclude", []string{"dev.a", "dev.b"}}) {
		t.Fatal(s, guard)
	}
	for _, raw := range []string{"", "null", "invalid", "{}", `{"Mode":"all","Packages":[]}`,
		`{"Mode":"exclude","Packages":[]}`, `{"Mode":"include","Packages":[null]}`,
		`{"Mode":"include","Packages":["dev.a","dev.a"]}`, `{"Mode":"exclude","Packages":["dev.axiomcap"]}`} {
		old.CaptureApps = &raw
		s, _ := old.Import()
		if s.Target.Valid() || s.Target.Mode == "all" {
			t.Fatalf("widened %s", raw)
		}
	}
	s, guard = (Legacy{Target: "dev.test:worker"}).Import()
	if guard == "" || s.Target.Valid() {
		t.Fatal("damaged preferences became unrestricted")
	}
}

func TestPatchValidationAndIsolation(t *testing.T) {
	s, _ := (Legacy{Target: "dev.a"}).Import()
	groups := []Group{{"二", []string{"dev.b", "dev.a"}}, {"一", []string{"android"}}}
	next, ok := s.Apply(Patch{Groups: &groups})
	if !ok || !reflect.DeepEqual(next.Groups, groups) || !reflect.DeepEqual(s.Target, next.Target) || len(s.Groups) != 0 {
		t.Fatal(next)
	}
	for _, g := range []Group{{" ", []string{"dev.a"}}, {" 验证", []string{"dev.a"}}, {"无", nil},
		{strings.Repeat("🪶", 17), []string{"dev.a"}}, {"一", []string{"dev.a"}}, {"多", []string{"dev.a", "dev.a"}}} {
		if _, ok := s.Apply(Patch{Groups: &[]Group{groups[1], g}}); ok {
			t.Fatal(g)
		}
	}
	for _, p := range []Patch{{}, {Target: &Selection{Mode: "all"}}, {Target: &Selection{"exclude", []string{}}},
		{Target: &Selection{"include", []string{"dev.axiomcap"}}}, {Recording: &Limits{256, 7}}, {Recording: &Limits{33, 64}}} {
		if _, ok := s.Apply(p); ok {
			t.Fatal(p)
		}
	}
}
