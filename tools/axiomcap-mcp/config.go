package main

import (
	"fmt"

	"dev.axiomcap/remote"
)

// Zygisk 3.0.5 limits unpinning only. The phone API exposes the capture
// selection, but neither the independent unpin settings nor the filtered
// package count. Never turn this advisory into a capture blocker.
const maxUnpinApps = 3

func addUnpinScopeWarning(name string, out map[string]any) {
	var mode string
	var count int
	switch name {
	case "config_get", "config_preview":
		config, _ := out["config"].(map[string]any)
		if name == "config_preview" {
			// The saved config still describes the old selection.
			change, _ := out["change"].(map[string]any)
			config, _ = change["patch"].(map[string]any)
		}
		target, _ := config["target"].(map[string]any)
		mode, _ = target["mode"].(string)
		packages, _ := target["packages"].([]any)
		count = len(packages)
	case "capture_preflight", "capture_status":
		if out["backend"] == "ecapture" {
			return
		}
		mode, _ = out["targetMode"].(string)
		n, _ := out["packageCount"].(float64)
		count = int(n)
	default:
		return
	}

	var code, message string
	switch {
	case mode == "all":
		code, message = "all_apps", "已选择全部应用。若 Zygisk 证书固定绕过跟随抓包目标，绕过将不生效。"
	case mode == "exclude":
		code, message = "exclude_mode", "已选择排除模式。若 Zygisk 证书固定绕过跟随抓包目标，绕过将不生效。"
	case mode == "include" && count > maxUnpinApps:
		code = "package_count_over_limit"
		message = fmt.Sprintf("已选 %d 个应用。若 Zygisk 证书固定绕过跟随抓包目标，且过滤后有效应用超过 %d 个，绕过将对所有目标失效。", count, maxUnpinApps)
	default:
		return
	}
	out["mcpUnpinWarning"] = map[string]any{
		"code": code, "maxApps": maxUnpinApps,
		"message": message + "普通抓包不受此限制。",
	}
}

// Deliberately mirrors the public document fields, never the JNI command,
// running config, plugin grants or device resources.
type configGet struct {
	Domain string `json:"domain,omitempty" jsonschema:"Omit for next-capture apps/groups/limits."`
}

type configRule struct {
	ID        string
	Action    string
	Enabled   bool
	Name      string `json:",omitempty"`
	App       string `json:",omitempty"`
	Host      string `json:",omitempty"`
	IP        string `json:",omitempty"`
	Path      string `json:",omitempty"`
	Method    string `json:",omitempty"`
	Header    string `json:",omitempty"`
	Code      int    `json:",omitempty"`
	ChangedAt int64  `json:",omitempty"`
}

type configPreset struct {
	Name       string
	Category   int      `json:",omitempty"`
	Order      string   `json:",omitempty"`
	Query      string   `json:",omitempty"`
	Target     string   `json:",omitempty"`
	Host       string   `json:",omitempty"`
	Exact      bool     `json:",omitempty"`
	Minutes    int      `json:",omitempty"`
	Status     int      `json:",omitempty"`
	Protocols  []string `json:",omitempty"`
	Methods    []string `json:",omitempty"`
	Content    int      `json:",omitempty"`
	Breakpoint bool     `json:",omitempty"`
	Annotation string   `json:",omitempty"`
	Mime       string   `json:",omitempty"`
	Response   bool     `json:",omitempty"`
	Parameters bool     `json:",omitempty"`
	Static     bool     `json:",omitempty"`
	Millis     int64    `json:",omitempty"`
	Bytes      int64    `json:",omitempty"`
	Tags       *struct {
		Tagged bool
		Keys   []struct{ Plugin, Text string }
	} `json:",omitempty"`
	Site *struct{ Origin, Method, Path string } `json:",omitempty"`
	Text *struct {
		Term, Field string
		Case        bool `json:",omitempty"`
		Regex       bool `json:",omitempty"`
		Negative    bool `json:",omitempty"`
	} `json:",omitempty"`
}

type configRewrite struct {
	Kind  string
	Key   string `json:",omitempty"`
	Value string `json:",omitempty"`
	Index int    `json:",omitempty"`
}
type configPacket struct {
	Body    *string `json:",omitempty"`
	Headers []configRewrite
	Source  string `json:",omitempty"`
}
type configScript struct {
	ID, Name, Action string
	Enabled          bool
	App              string                                    `json:",omitempty"`
	Host             string                                    `json:",omitempty"`
	IP               string                                    `json:",omitempty"`
	Header           string                                    `json:",omitempty"`
	Path             string                                    `json:",omitempty"`
	Method           string                                    `json:",omitempty"`
	Source           string                                    `json:",omitempty"`
	Changes          []configRewrite                           `json:",omitempty"`
	PacketPlugin     *struct{ Request, Response configPacket } `json:",omitempty"`
}

type configDocuments struct {
	remote.DisplayOptions
	remote.ObserverOptions
	remote.StandbyOptions
	Backend string `json:"backend,omitempty"`
	HTTPS   *struct {
		Bypass        bool
		AutoBypass    *bool `json:"AutoBypass,omitempty"`
		Only, Exclude []string
	} `json:"httpsPolicy,omitempty"`
	Rules   *[]configRule   `json:"rules,omitempty"`
	Presets *[]configPreset `json:"presets,omitempty"`
	Scripts *[]configScript `json:"scripts,omitempty"`
	Order   *struct {
		Request  []string `json:"request"`
		Response []string `json:"response"`
	} `json:"rewriteOrder,omitempty"`
}
