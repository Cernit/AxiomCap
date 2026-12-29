package main

import (
	"dev.axiomcap/remote"
	"github.com/google/jsonschema-go/jsonschema"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// Wire types only. In particular, the adapter has no filesystem access, no
// engine command, no raw breakpoint ticket and no phone approval operation.
type sessionOperation struct {
	operation
	Instance string `json:"instanceId"`
	Session  string `json:"sessionId"`
}

type annotate struct {
	sessionOperation
	Source  string `json:"source"`
	Targets []struct {
		Record   string `json:"recordId"`
		Revision string `json:"revision" jsonschema:"Opaque per-row revision from this connection's workingSet page"`
	} `json:"targets"`
	Highlight *string `json:"highlight,omitempty" jsonschema:"Omit to preserve. Empty clears."`
	Comment   *string `json:"comment,omitempty" jsonschema:"One target only. Omit to preserve. Empty clears."`
}

type stagedFile struct {
	Upload string `json:"uploadId" jsonschema:"New random ID per file. Keep unchanged for its chunks."`
	Name   string `json:"name" jsonschema:"Leaf name with .har, .axcap, .json, .http, .https, .proto or .protoset extension"`
	Size   int64  `json:"size" jsonschema:"Original bytes. AxiomCap JSON up to 8 GiB, HAR up to 512 MiB, single HTTP messages up to 1 MiB."`
	Offset int64  `json:"offset" jsonschema:"Byte offset. Start at zero then use next."`
	Data   string `json:"data" jsonschema:"Base64 of up to 196608 bytes from the exported file"`
}

type fileRead struct {
	File   string `json:"fileId" jsonschema:"Issued only by a successful session_export on this connection"`
	Offset int64  `json:"offset" jsonschema:"Byte offset. Use next until it equals size. Each successful chunk renews the 30 minute idle expiry."`
}

type sessionImport struct {
	operation
	File string `json:"fileId" jsonschema:"Completed HAR, AxiomCap or single HTTP message upload from files_stage"`
}

type sessionExport struct {
	sessionOperation
	Source   string    `json:"source"`
	Version  string    `json:"version" jsonschema:"Exact records_list page version for this source"`
	Format   string    `json:"format"`
	IDs      *[]string `json:"recordIds,omitempty" jsonschema:"Explicit, nonempty frozen selection. Never infer whole source from one page."`
	All      bool      `json:"wholeSource,omitempty" jsonschema:"Only when explicitly requested. Ignores all list filters."`
	Query    bool      `json:"includeQuery,omitempty"`
	Bodies   bool      `json:"includeBodies,omitempty"`
	Comments bool      `json:"includeComments,omitempty"`
	Actual   bool      `json:"actual,omitempty" jsonschema:"HAR only. Prefer sent and delivered versions."`
}

type schemaOperation struct {
	operation
	Expected string `json:"expectedRevision" jsonschema:"Exact revision from schema_list"`
}
type schemaImport struct {
	schemaOperation
	Files []string `json:"fileIds" jsonschema:"Completed uploads of .proto files or one .protoset"`
}
type schemaTarget struct {
	schemaOperation
	Group string `json:"groupId"`
}

type trafficOperation struct {
	operation
	Ref      reference `json:"ref"`
	Source   string    `json:"source"`
	Revision string    `json:"revision" jsonschema:"Opaque per-row revision from records_get on this connection"`
}
type pendingResolve struct {
	trafficOperation
	Stage    string `json:"stage"`
	Decision string `json:"decision"`
}
type replay struct {
	trafficOperation
	Variant string `json:"variant" jsonschema:"Exact retained request version listed by records_get"`
}

type installedInput struct {
	page
	IncludeSettings bool `json:"includeSettings,omitempty" jsonschema:"Include editable setting definitions and values. Fields in hidden require the phone."`
}
type configurePlugin struct {
	operation
	Expected string         `json:"expectedRevision" jsonschema:"Version of the latest plugins_list for this computer"`
	PluginID string         `json:"pluginId"`
	Action   string         `json:"action" jsonschema:"settings saves and disables, disable turns off, up moves one position earlier"`
	Scope    *draftScope    `json:"scope,omitempty" jsonschema:"Replace the entire scope. Omit to retain the current scope."`
	Values   map[string]any `json:"values,omitempty" jsonschema:"Only the declared settings to change. Omitted values are preserved."`
}

func mutationSchema(name string, in *jsonschema.Schema) {
	fields := in.Properties
	const id = "^[0-9a-f]{24}$"
	const rev = "^[0-9a-f]{32}$"
	switch name {
	case "records_annotate":
		fields["instanceId"].Pattern = id
		fields["source"].Enum = []any{"workingSet"}
		targets := fields["targets"]
		targets.MinItems, targets.MaxItems, targets.UniqueItems = new(1), new(500), true
		targets.Items.Properties["revision"].Pattern = rev
		targets.Items.Properties["recordId"].Pattern = id
		fields["highlight"].Enum = []any{"", "orange", "red", "green", "blue", "purple"}
		fields["comment"].MaxLength = new(500)
		in.AnyOf = []*jsonschema.Schema{{Required: []string{"highlight"}}, {Required: []string{"comment"}}}
		in.If = &jsonschema.Schema{Required: []string{"comment"}}
		in.Then = &jsonschema.Schema{Properties: map[string]*jsonschema.Schema{"targets": {MaxItems: new(1)}}}
	case "plugin_configure":
		fields["expectedRevision"].Pattern = rev
		fields["pluginId"].Pattern = `^[a-z][a-z0-9_-]*(\.[a-z][a-z0-9_-]*)+$`
		fields["pluginId"].MaxLength = new(96)
		fields["action"].Enum = []any{"settings", "disable", "up"}
		fields["values"].MinProperties = new(1)
		in.If = &jsonschema.Schema{Properties: map[string]*jsonschema.Schema{"action": {Enum: []any{"settings"}}}}
		change := func() *jsonschema.Schema {
			return &jsonschema.Schema{AnyOf: []*jsonschema.Schema{{Required: []string{"scope"}}, {Required: []string{"values"}}}}
		}
		in.Then = change()
		in.Else = &jsonschema.Schema{Not: change()}
	case "files_stage":
		fields["uploadId"].Pattern = "^[A-Za-z0-9_-]{16,64}$"
		fields["size"].Minimum, fields["size"].Maximum = new(1.0), new(float64(remote.SessionFileBytes))
		fields["offset"].Minimum, fields["offset"].Maximum = new(0.0), new(float64(remote.SessionFileBytes-1))
		fileLimit := func(suffix string, size float64) *jsonschema.Schema {
			return &jsonschema.Schema{
				If:   &jsonschema.Schema{Properties: map[string]*jsonschema.Schema{"name": {Pattern: suffix}}},
				Then: &jsonschema.Schema{Properties: map[string]*jsonschema.Schema{"size": {Maximum: &size}}},
			}
		}
		in.AllOf = []*jsonschema.Schema{
			fileLimit(`\.[hH][aA][rR]$`, remote.HARFileBytes),
			fileLimit(`\.[hH][tT][tT][pP][sS]?$`, remote.HTTPFileBytes),
			fileLimit(`\.[pP][rR][oO][tT][oO]$`, remote.ProtoSourceBytes),
			fileLimit(`\.[pP][rR][oO][tT][oO][sS][eE][tT]$`, remote.ProtoSetBytes),
		}
		fields["data"].MinLength, fields["data"].MaxLength = new(4), new(262144)
		fields["name"].Pattern = `^[^/\\:\x00-\x1f]+$`
		fields["name"].MaxLength = new(256)
	case "files_read":
		fields["fileId"].Pattern = id
		fields["offset"].Minimum, fields["offset"].Maximum = new(0.0), new(float64(remote.SessionFileBytes-1))
	case "session_import":
		fields["fileId"].Pattern = id
	case "session_export":
		fields["instanceId"].Pattern = id
		fields["version"].Pattern = rev
		fields["source"].Enum = enumValues(remote.ReadSources())
		fields["format"].Enum = []any{"har", "json"}
		ids := fields["recordIds"]
		ids.MinItems, ids.MaxItems, ids.UniqueItems = new(1), new(500), true
		ids.Items.Pattern = id
		in.OneOf = []*jsonschema.Schema{
			{Required: []string{"recordIds"}},
			{Required: []string{"wholeSource"}, Properties: map[string]*jsonschema.Schema{"wholeSource": {Enum: []any{true}}}},
		}
		in.If = &jsonschema.Schema{Properties: map[string]*jsonschema.Schema{"format": {Enum: []any{"json"}}}}
		in.Then = &jsonschema.Schema{Properties: map[string]*jsonschema.Schema{"actual": {Enum: []any{false}}}}
	case "session_delete":
		fields["instanceId"].Pattern = id
	case "schema_import", "schema_select", "schema_remove":
		fields["expectedRevision"].Pattern = rev
		if name == "schema_import" {
			ids := fields["fileIds"]
			ids.MinItems, ids.MaxItems, ids.UniqueItems = new(1), new(32), true
			ids.Items.Pattern = id
		} else if name == "schema_select" {
			fields["groupId"].Pattern = "^([0-9a-f]{64})?$"
		} else {
			fields["groupId"].Pattern = "^[0-9a-f]{64}$"
		}
	case "pending_resolve", "records_replay":
		fields["source"].Enum = []any{"workingSet"}
		fields["revision"].Pattern = rev
		for _, part := range fields["ref"].Properties {
			part.Pattern = id
		}
		if name == "pending_resolve" {
			fields["stage"].Enum = []any{"request", "response"}
			fields["decision"].Enum = []any{"pass", "abort"}
		} else {
			fields["variant"].Enum = []any{"request", "sent"}
		}
	}
}

func addMutations(s *mcp.Server, p *phone) {
	addOperation[annotate](s, p, "records_annotate", "Update highlights or one comment on explicit request. Verify working-set revisions first.", false)
	addOperation[stagedFile](s, p, "files_stage", "Stage one file chunk on the phone. No local paths. Verify next equals size before import. Successful chunks renew the 30 minute idle timeout.", false)
	addRead[fileRead](s, p, "files_read", "Read one sensitive export chunk only with explicit permission to disclose it to this client.")
	addOperation[sessionImport](s, p, "session_import", "Import staged HAR, AxiomCap data or one offline HTTP message. Check preview.evictions. Poll operations_get while preparing, pending or executing.", false)
	addOperation[sessionExport](s, p, "session_export", "Export original headers. Include bodies, comments or query strings only on explicit request. Poll operations_get while preparing, pending or executing.", false)
	addOperation[sessionOperation](s, p, "session_delete", "Irreversibly delete the entire session and its data. Require explicit consent for this session.", false)
	addRead[installedInput](s, p, "plugins_list", "List installed plugins by priority. Use includeSettings for forms and save version for edits.")
	addOperation[configurePlugin](s, p, "plugin_configure", "Disable, reprioritize or edit an installed plugin. Saving settings disables it and resets its runtime.", false)
	addRead[struct{}](s, p, "schema_list", "List Protobuf groups, active group and revision.")
	addOperation[schemaImport](s, p, "schema_import", "Import and activate a staged Protobuf group.", false)
	addOperation[schemaTarget](s, p, "schema_select", "Select a Protobuf group. An empty groupId disables user types.", false)
	addOperation[schemaTarget](s, p, "schema_remove", "Irreversibly remove a Protobuf group. Removing the active group disables it.", false)
	addOperation[pendingResolve](s, p, "pending_resolve", "Pass unchanged or terminate a pending breakpoint at the exact stage before its deadline.", false)
	addOperation[replay](s, p, "records_replay", "Repeat one external request. Confirm the destination and variant with the user first. May repeat side effects.", false)
}
