package main

import (
	"errors"
	"fmt"
	"strings"
)

func validRelaySpec(spec string) bool {
	switch spec {
	case "tcp4", "udp4", "tcp6", "udp6":
		return true
	default:
		return false
	}
}

func parseMultiSpecs(args []string) ([]string, error) {
	if len(args) == 0 || len(args) > 4 {
		return nil, errors.New("invalid relay specs")
	}
	seen := make(map[string]bool, len(args))
	out := make([]string, 0, len(args))
	for _, spec := range args {
		if !validRelaySpec(spec) || seen[spec] {
			return nil, errors.New("invalid relay spec: " + spec)
		}
		seen[spec] = true
		out = append(out, spec)
	}
	return out, nil
}

func formatPortsLine(specs []string, ports map[string]int) string {
	var b strings.Builder
	b.WriteString("PORTS")
	for _, spec := range specs {
		b.WriteByte(' ')
		b.WriteString(spec)
		b.WriteByte('=')
		b.WriteString(fmt.Sprintf("%d", ports[spec]))
	}
	return b.String()
}

func parseCheckCommand(line string) ([]string, bool, error) {
	fields := strings.Fields(line)
	if len(fields) == 0 {
		return nil, false, errors.New("empty command")
	}
	switch fields[0] {
	case "QUIT":
		return nil, true, nil
	case "CHECK":
		if len(fields) == 1 {
			return nil, false, nil
		}
		specs, err := parseMultiSpecs(fields[1:])
		return specs, false, err
	default:
		return nil, false, errors.New("unknown command")
	}
}

func formatCheckedLine(specs []string, results map[string]bool) string {
	var b strings.Builder
	b.WriteString("CHECKED")
	for _, spec := range specs {
		b.WriteByte(' ')
		b.WriteString(spec)
		if results[spec] {
			b.WriteString("=ok")
		} else {
			b.WriteString("=fail")
		}
	}
	return b.String()
}
