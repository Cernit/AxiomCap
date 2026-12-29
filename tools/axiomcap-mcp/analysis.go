package main

import (
	"dev.axiomcap/remote"
	"github.com/google/jsonschema-go/jsonschema"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// Offline tools use only client-provided bytes or one exact retained sample.
// These are distinct from the configuration and traffic operation inputs.
type byteTransform struct {
	Action string `json:"action"`
	Data   string `json:"data" jsonschema:"Padded standard Base64, up to 256 KiB decoded"`
}
type smartDecode struct {
	Data     string `json:"data" jsonschema:"Padded standard Base64, up to 256 KiB decoded"`
	MaxSteps int    `json:"maxSteps"`
}
type sample struct {
	Ref     reference `json:"ref"`
	Source  string    `json:"source"`
	Version string    `json:"version" jsonschema:"Snapshot version"`
}
type protobufSample struct {
	sample
	Direction     string `json:"direction"`
	Actual        bool   `json:"actual,omitempty" jsonschema:"Prefer Sent or Delivered. Check message in result."`
	Frame         *int   `json:"frame,omitempty" jsonschema:"Zero-based gRPC data frame index. Omit for plain Protobuf."`
	SchemaVersion string `json:"schemaVersion" jsonschema:"Version from protobuf_types"`
	Type          string `json:"type,omitempty" jsonschema:"Active fully qualified type name. Omit for automatic selection."`
}
type draftScope struct {
	App    string `json:"app,omitempty"`
	Host   string `json:"host,omitempty"`
	Method string `json:"method,omitempty"`
	Path   string `json:"path,omitempty" jsonschema:"Encoded path beginning with / without query"`
}
type ruleSample struct {
	sample
	Rule struct {
		draftScope
		Action string `json:"action"`
		IP     string `json:"ip,omitempty"`
		Code   *int   `json:"code,omitempty"`
		Header string `json:"header,omitempty" jsonschema:"Request header name or name: value"`
	} `json:"rule"`
}
type scriptCheck struct {
	Script struct {
		draftScope
		Stage  string `json:"stage"`
		Source string `json:"source" jsonschema:"JavaScript, up to 32768 UTF-8 bytes"`
	} `json:"script"`
}
type scriptSample struct {
	sample
	scriptCheck
}
type pluginTool struct {
	ActionRef string         `json:"actionRef"`
	Params    map[string]any `json:"params,omitempty" jsonschema:"Only the fields advertised for this action. Omitted values use their defaults."`
}
type pluginTransform struct {
	ActionRef string `json:"actionRef"`
	Data      string `json:"data" jsonschema:"Padded standard Base64, up to 256 KiB decoded"`
}
type pluginSample struct {
	sample
	ActionRef string `json:"actionRef"`
}
type pluginSession struct {
	pluginTool
	InstanceID string `json:"instanceId"`
	SessionID  string `json:"sessionId"`
	Source     string `json:"source"`
	Version    string `json:"version" jsonschema:"Snapshot version"`
}

func analysisSchema(name string, in *jsonschema.Schema) {
	f := in.Properties
	directions := []any{"request", "response"}
	switch name {
	case "bytes_transform":
		f["action"].Enum = []any{
			"url.encode", "url.decode", "form.encode", "form.decode", "base64.encode", "base64.decode",
			"base64url.encode", "base64url.decode", "hex.encode", "hex.decode", "gzip.encode", "gzip.decode",
			"zlib.encode", "zlib.decode", "html.encode", "html.decode", "json.encode", "json.decode",
			"json.pretty", "json.compact", "sha256", "html.text", "xml.pretty", "ndjson.pretty", "form.pretty", "zip.list",
		}
	case "bytes_smart_decode":
		f["maxSteps"].Minimum, f["maxSteps"].Maximum = new(1.0), new(6.0)
	case "protobuf_types", "plugin_actions":
		f["limit"].Minimum, f["limit"].Maximum = new(0.0), new(80.0)
	case "records_protobuf":
		f["direction"].Enum = directions
		f["frame"].Minimum, f["frame"].Maximum = new(0.0), new(31.0)
	case "rules_preview", "scripts_check", "scripts_test":
		scope := f["script"]
		if name == "rules_preview" {
			scope = f["rule"]
			r := scope.Properties
			r["action"].Enum = []any{"request", "response", "block", "allow"}
			r["code"].Minimum, r["code"].Maximum = new(100.0), new(599.0)
			r["header"].MaxLength = new(4096)
			scope.If = &jsonschema.Schema{Required: []string{"code"}}
			scope.Then = &jsonschema.Schema{Properties: map[string]*jsonschema.Schema{"action": {Enum: []any{"response"}}}}
		} else {
			scope.Properties["stage"].Enum = directions
			scope.Properties["source"].MinLength, scope.Properties["source"].MaxLength = new(1), new(32768)
		}
		for field, size := range map[string]int{"host": 255, "app": 256, "method": 32, "path": 2048} {
			scope.Properties[field].MaxLength = new(size)
		}
	case "plugin_tool", "plugin_session", "plugin_configure":
		params := f["params"]
		if name == "plugin_configure" {
			params = f["values"]
		}
		params.MaxProperties = new(16)
		params.PropertyNames = &jsonschema.Schema{Pattern: "^[a-zA-Z][a-zA-Z0-9_-]{0,47}$",
			Not: &jsonschema.Schema{Enum: []any{"constructor"}}}
		params.AdditionalProperties = &jsonschema.Schema{AnyOf: []*jsonschema.Schema{
			{Type: "boolean"}, {Type: "string", MaxLength: new(4096)}, {Type: "integer", Minimum: new(0.0), Maximum: new(2147483647.0)},
		}}
	case "plugin_transform", "plugin_inspect":
	default:
		return
	}
	if data := f["data"]; data != nil {
		data.MaxLength = new(349528)
		data.Pattern = "^([A-Za-z0-9+/]{4})*([A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$"
	}
	const id = "^[0-9a-f]{24}$"
	if ref := f["ref"]; ref != nil {
		for _, part := range ref.Properties {
			part.Pattern = id
		}
	}
	if name == "plugin_session" {
		f["instanceId"].Pattern, f["sessionId"].Pattern = id, id
	}
	if source := f["source"]; source != nil {
		source.Enum = enumValues(remote.ReadSources())
	}
	for _, key := range []string{"version", "schemaVersion", "actionRef"} {
		if field := f[key]; field != nil {
			field.Pattern = "^[0-9a-f]{32}$"
		}
	}
}

func addAnalysisTools(s *mcp.Server, p *phone) {
	addRead[byteTransform](s, p, "bytes_transform", "Transform supplied bytes once, up to 256 KiB decoded. Empty steps indicate failure.")
	addRead[smartDecode](s, p, "bytes_smart_decode", "Try up to six decoding steps on supplied bytes. Check notices and the 256 KiB per-step limit.")
	addRead[page](s, p, "protobuf_types", "List active Protobuf types and schema version for records_protobuf.")
	addRead[protobufSample](s, p, "records_protobuf", "Decode a retained Protobuf message or compressed gRPC frame. Get schemaVersion from protobuf_types even without a schema.")
	addRead[ruleSample](s, p, "rules_preview", "Preview an unsaved rule on one record. Unknown means insufficient evidence.")
	addRead[scriptCheck](s, p, "scripts_check", "Validate a draft script without saving or running it.")
	addRead[scriptSample](s, p, "scripts_test", "Only on explicit request, test a draft against one retained sample in isolation.")
	addRead[page](s, p, "plugin_actions", "Discover enabled plugin actions. Refresh on revision changes. Never invoke automatically.")
	addRead[pluginTool](s, p, "plugin_tool", "Run a requested standalone plugin tool using a current actionRef.")
	addRead[pluginTransform](s, p, "plugin_transform", "Run a requested plugin transform on supplied bytes with a current actionRef.")
	addRead[pluginSample](s, p, "plugin_inspect", "Run a requested plugin inspector on one record, including host and query-free path.")
	addRead[pluginSession](s, p, "plugin_session", "Run a requested plugin action on session summaries, ignoring UI filters. Check coverage (500 rows, 8 MiB).")
}
