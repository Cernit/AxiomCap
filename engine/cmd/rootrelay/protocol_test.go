package main

import (
	"reflect"
	"testing"
)

func TestParseMultiSpecs(t *testing.T) {
	got, err := parseMultiSpecs([]string{"udp4", "tcp6", "udp6"})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	want := []string{"udp4", "tcp6", "udp6"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
	for _, bad := range [][]string{
		nil,
		{"udp4", "udp4"},
		{"icmp4"},
		{"tcp4", "udp4", "tcp6", "udp6", "tcp4"},
	} {
		if _, err := parseMultiSpecs(bad); err == nil {
			t.Fatalf("expected error for %v", bad)
		}
	}
}

func TestMultiWireFormatting(t *testing.T) {
	ports := formatPortsLine([]string{"udp4", "tcp6", "udp6"}, map[string]int{"udp4": 40001, "tcp6": 0, "udp6": 40003})
	if ports != "PORTS udp4=40001 tcp6=0 udp6=40003" {
		t.Fatalf("unexpected ports line: %q", ports)
	}
	specs, quit, err := parseCheckCommand("CHECK udp4 udp6")
	if err != nil || quit || !reflect.DeepEqual(specs, []string{"udp4", "udp6"}) {
		t.Fatalf("unexpected parseCheckCommand: specs=%v quit=%v err=%v", specs, quit, err)
	}
	_, quit, err = parseCheckCommand("QUIT")
	if err != nil || !quit {
		t.Fatalf("expected QUIT, got quit=%v err=%v", quit, err)
	}
	checked := formatCheckedLine([]string{"udp4", "udp6"}, map[string]bool{"udp4": true, "udp6": false})
	if checked != "CHECKED udp4=ok udp6=fail" {
		t.Fatalf("unexpected checked line: %q", checked)
	}
}
