package remote

// Wire names shared by the phone's capability discovery and the desktop
// tool schemas. Keep mutating operations restricted to their own sources.
const (
	WorkingSet         = "workingSet"
	ClosedHistory      = "closedHistory"
	LiveHistory        = "liveHistory"
	BodyPageBytes      = 64 << 10
	MaxStoredBodyBytes = 8 << 20
)

func ReadSources() []string { return []string{WorkingSet, ClosedHistory, LiveHistory} }
func ConfigDomains() []string {
	return []string{"backend", "https", "rules", "analysis", "extensions", "sources", "display", "observer", "guard", "standby"}
}

// Nil means "leave this field unchanged". These fields preserve explicit
// false and empty values across the MCP, HTTP and Android preference adapters.
type DisplayOptions struct {
	Appearance       *string `json:"appearance,omitempty" jsonschema:"SYSTEM, LIGHT or DARK"`
	CompactRows      *bool   `json:"compactRows,omitempty"`
	ShowRate         *bool   `json:"showRate,omitempty"`
	FloatingControls *bool   `json:"floatingControls,omitempty" jsonschema:"Requires Android overlay permission to turn on"`
	PendingAlerts    *bool   `json:"pendingAlerts,omitempty" jsonschema:"Breakpoint alerts require Android notification permission"`
}

type ObserverOptions struct {
	AutoObserver *bool `json:"autoObserver,omitempty" jsonschema:"Use the existing managed observer on the next observer capture. False selects a manual local subscription."`
	ObserverPort *int  `json:"observerPort,omitempty" jsonschema:"Manual subscription port on loopback, 1–65535"`
}

type GuardOptions struct {
	GuardTarget *string `json:"guardTarget,omitempty" jsonschema:"Single package or explicit empty string for all apps. Independent of capture. Unavailable while protection is active or suspended."`
}

type StandbyOptions struct {
	Standby *bool `json:"standby,omitempty" jsonschema:"Use the visible foreground notification while remote access is open. Cannot open remote access or grant permissions."`
}

// A preview always changes exactly one document. The empty name is the
// original capture settings document and is represented by omitting domain.
func ConfigFields(domain string) []string {
	switch domain {
	case "":
		return []string{"target", "groups", "recording"}
	case "backend":
		return []string{"backend"}
	case "https":
		return []string{"httpsPolicy"}
	case "rules":
		return []string{"rules"}
	case "analysis":
		return []string{"scope", "presets"}
	case "extensions":
		return []string{"scripts", "rewriteOrder"}
	case "sources":
		return []string{"sources"}
	case "display":
		return []string{"appearance", "compactRows", "showRate", "floatingControls", "pendingAlerts"}
	case "guard":
		return []string{"guardTarget"}
	case "observer":
		return []string{"observerPort", "autoObserver"}
	case "standby":
		return []string{"standby"}
	}
	return nil
}

// Request bounds apply equally to the phone, stdio tools, CLI and web proxy.
// A full Android scope can contain 64 long rules. A configuration may hold
// 16 scripts, each up to 32 KiB before JSON escaping.
const (
	DefaultInput  = 4096
	ConfigInput   = 1 << 20
	FilterInput   = 256 << 10
	MutationInput = 64 << 10
	FileInput     = 257 << 10
)

func InputLimit(op string) int {
	switch op {
	case "config_preview", "plugin_configure":
		return ConfigInput
	case "files_stage":
		return FileInput
	case "records_list", "records_analyze", "records_messages", "records_checks", "records_fields", "records_tags":
		return FilterInput
	case "records_annotate", "session_export":
		return MutationInput
	case "bytes_transform", "bytes_smart_decode", "plugin_transform":
		return 344 << 10
	case "scripts_check", "scripts_test", "plugin_tool", "plugin_session":
		return 128 << 10
	case "rules_preview":
		return 16 << 10
	}
	return DefaultInput
}
