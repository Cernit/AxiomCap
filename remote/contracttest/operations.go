// Package contracttest compares independently discovered phone and MCP
// operations with the same public contract. It is used only from tests.
package contracttest

import (
	"os"
	"regexp"
	"slices"
	"testing"
)

// Operations checks membership as well as duplicates. Pairing is a local
// desktop workflow. All other v1 operations must have a matching MCP tool.
func Operations(t *testing.T, path string, names []string) {
	t.Helper()
	spec, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var want []string
	for _, m := range regexp.MustCompile(`(?m)^  /v1/([a-z_]+):\s*$`).FindAllSubmatch(spec, -1) {
		if name := string(m[1]); name != "pair" && name != "unpair" {
			want = append(want, name)
		}
	}
	got := slices.Clone(names)
	slices.Sort(got)
	slices.Sort(want)
	if len(want) == 0 || !slices.Equal(got, want) {
		t.Fatalf("v1 operations differ\nwant %v\n got %v", want, got)
	}
}
