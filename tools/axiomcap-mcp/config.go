package main

import "dev.axiomcap/remote"

// Deliberately mirrors the public document fields, never the JNI command,
// running config, signed catalog cache, plugin grants or device resources.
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
	Scope      bool     `json:",omitempty"`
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
	Path             string                                    `json:",omitempty"`
	Method           string                                    `json:",omitempty"`
	Source           string                                    `json:",omitempty"`
	Changes          []configRewrite                           `json:",omitempty"`
	PacketPlugin     *struct{ Request, Response configPacket } `json:",omitempty"`
}

type configDocuments struct {
	remote.DisplayOptions
	remote.ObserverOptions
	remote.GuardOptions
	remote.StandbyOptions
	Backend string `json:"backend,omitempty"`
	HTTPS   *struct {
		Bypass        bool
		Only, Exclude []string
	} `json:"httpsPolicy,omitempty"`
	Rules *[]configRule `json:"rules,omitempty"`
	Scope *[]struct {
		Address  string
		Exclude  bool  `json:",omitempty"`
		Children bool  `json:",omitempty"`
		Exact    bool  `json:",omitempty"`
		Enabled  *bool `json:",omitempty"`
	} `json:"scope,omitempty"`
	Presets *[]configPreset `json:"presets,omitempty"`
	Scripts *[]configScript `json:"scripts,omitempty"`
	Order   *struct {
		Request  []string `json:"request"`
		Response []string `json:"response"`
	} `json:"rewriteOrder,omitempty"`
	Sources *[]struct {
		URL     string `json:"url"`
		Key     string `json:"key"`
		Refresh bool   `json:"refresh,omitempty"`
	} `json:"sources,omitempty"`
}
