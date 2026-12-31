# Mobile, Web & MCP Feature Matrix

[Home](../README.md) · [中文](features_CN.md) · [Docs Index](README.md)

Use this table to find the desktop Web entry point and corresponding MCP tool for any feature on the phone. **Phone only** indicates an action that must be performed on the Android device. Available operations always follow the `capabilities` returned by the connected phone.

[Connection & Capture](#connection-and-capture) · [Sessions & Files](#sessions-and-files) · [Query & Analysis](#query-and-analysis) · [Rules & Repeater](#rules-and-repeater) · [Tools & Plugins](#tools-and-plugins)

## Connection and Capture

Enable remote access under **Tools → Remote access / AI** on the phone and confirm the 6-digit code per [First-Time Pairing](remote.md#first-time-pairing). Web, MCP, and CLI share the computer's pairing (`connect` and `forget` map to `pair` and `unpair`).

| Phone Feature | Web Entry Point | MCP Tools & Scope |
| --- | --- | --- |
| Remote access / AI <!-- feature REMOTE --> | Connection status, Phone settings → Remote standby | `capabilities` inspects available features; enabling access and confirming pairing happen on the phone |
| Compare capture methods <!-- feature GUIDE --> | Phone settings → Capture backend | `config_get` reads the saved backend. See [Choosing a Capture Method](getting-started.md#choosing-a-capture-method) |
| Capture method <!-- feature METHOD --> | Phone settings → Capture backend, Passive subscription | `config_get` reads `backend` and `observer`; OS authorizations are phone-only |
| Target apps <!-- feature TARGET --> | Phone settings → Next capture settings | `capture_apps` lists apps; `config_get` inspects targets, groups, and scope |
| HTTPS inspection <!-- feature HTTPS --> | Phone settings → HTTPS inspection scope | `config_get` reads `https` settings; certificate installation and trust are phone-only |
| Pinning bypass <!-- feature UNPIN --> | Phone only | Phone only |
| More settings <!-- feature OPTIONS --> | Phone settings → Next capture settings, Display & notifications | `config_get` reads recording quotas; `display` manages theme and notifications; OS permissions are phone-only |
| New session <!-- feature NEW --> | Capture → Start capture | `capture_status`, `capture_preflight`, and `capture_start`. See also [one-shot raw packets](packets.md#starting-from-axiomcap-mcp) |
| Pause, Resume, Add marker, Stop | Capture → Controls above the session | `capture_pause`, `capture_resume`, `capture_mark`, `capture_stop`; notification, QS tile, and floating controls are phone-only |

When updating [phone settings](mcp.md#keeping-phone-and-mcp-settings-in-sync), read the revision with `config_get`, preview with `config_preview`, and commit with `config_apply`. On disconnects mid-operation, poll `operations_get` with the original `operationId` to avoid duplicate submissions.

## Sessions and Files

| Phone Feature | Web Entry Point | MCP Tools & Scope |
| --- | --- | --- |
| History <!-- feature HISTORY --> | History → Search by session ID or date | `sessions_list`, `session_get`; `session_delete` deletes the entire session |
| Practice <!-- feature PRACTICE --> | Import the [same sample files](README.md#sample-files) | Temporary phone practice records stay local; [import the store sample](remote.md#verifying-web-and-mcp-with-the-store-sample) to verify on desktop |
| Import records <!-- feature IMPORT --> | History → Import session | `files_stage` uploads chunks; `session_import` imports a session or single offline HTTP exchange |
| Export records <!-- feature EXPORT --> | Capture → Export → Download file | `session_export` picks scope; `files_read` downloads chunks (whole-source exports ignore filters) |

Both [Web Workspace](remote.md#web-workspace) and MCP can pick a data source: `workingSet` for live in-memory records, `liveHistory` for snapshotted paging during capture, and `closedHistory` for completed archives. See [Import & Export](sessions.md#import-and-export) for formats and limits.

## Query and Analysis

| Phone Feature | Web Entry Point | MCP Tools & Scope |
| --- | --- | --- |
| Filter records <!-- feature FILTER --> | Capture → Filter, Phone settings → Filter presets | `records_list` filters records; presets live in the `analysis` config domain |
| Full-text search <!-- feature SEARCH --> | Filter → Full-text search | `records_list` (`filter.text`) searches retained readable previews |
| Select records <!-- feature SELECT --> | Check rows or select current page | `records_annotate` bulk-tags; `session_export` exports selected items (selection state is local per client) |
| Record details, bodies & notes | Record details → Request, Response, Actions | `records_get`, `records_inspect`, `records_body` (paged bytes), `records_body_export` (save to computer), `records_annotate` |
| Slow requests <!-- feature RANK --> | Analysis → Filtered stats | `records_analyze` aggregates matched latencies (Capture page overview covers only the current page) |
| Request timeline <!-- feature TIMELINE --> | Capture → Waterfall | `records_list` and `records_get` provide timestamps and durations (Web renders current page) |
| Site map <!-- feature SITES --> | Analysis → Filtered stats | `records_analyze` aggregates sites and routes; `records_list` queries details |
| Field index <!-- feature DATA --> | Single-record view in Record details | `records_fields` summarizes field types/counts; `records_explore` inspects fields and message indices for one record |
| Action log <!-- feature OPERATIONS --> | Capture → Add marker, filter by time | `session_get` reads markers; `records_list` filters by time range |
| Capture diagnostics <!-- feature DIAGNOSIS --> | Analysis → Filtered stats, Capture → Status | `records_analyze` and `capture_status` report errors and capture status; OS permissions and network checks stay on phone |
| Message history <!-- feature MESSAGES --> | Extended analysis → Message history | `records_messages` queries by direction, protocol, type, and message preview |
| Compare records <!-- feature COMPARE --> | Check two rows → Compare selected, or mark A in details | `records_compare` supports cross-session diffs (pass `rightSource` and `rightVersion` when the right side differs) |

When [drilling down from a list item](mcp.md#drilling-down-from-a-single-reference) in MCP, pass its complete `ref`, source, and version—re-fetch references after switching snapshots.

## Rules and Repeater

| Phone Feature | Web Entry Point | MCP Tools & Scope |
| --- | --- | --- |
| Breakpoint rules <!-- feature BREAKPOINTS --> | Rules → Breakpoint rules, Record details → Actions | `rules_preview` previews matches; `pending_resolve` resolves waiting items (editing before release requires the phone) |
| Quick edit <!-- feature QUICK --> | Tools → Script check & test | `scripts_test` tests script drafts; the quick-edit form is filled on the phone |
| New script <!-- feature SCRIPT --> | Tools → Script check & test | `scripts_check` validates syntax; `scripts_test` runs against a copy of a chosen exchange |
| Rewrite rules <!-- feature REWRITES --> | Rules → Scripts & rewrite order | `rules_preview` previews matches; editing rules in `extensions` saves disabled first before separate enabling |
| Rewrite order <!-- feature ORDER --> | Rules → Scripts & rewrite order | Configure independent request and response ordering inside `extensions` |
| [Repeater](rules.md#repeater) <!-- feature REPEATER --> | Repeater → Open tab, compare with origin | `records_get` and `records_compare` review and diff exchanges; Web Repeater is read-only—editing drafts and sending happen on the phone |
| Send history <!-- feature REPLAY_HISTORY --> | Repeater → Find related replays | `records_analyze` inspects in-session relationships; sent versions can be restored on the phone |
| Standalone replay | Record details → Actions | `records_replay` resends eligible requests (may duplicate side effects) |

## Tools and Plugins

| Phone Feature | Web Entry Point | MCP Tools & Scope |
| --- | --- | --- |
| Codec <!-- feature DECODER --> | Tools → Bytes transform, Smart decode | `bytes_transform` and `bytes_smart_decode` operate directly on inputs without a session |
| [Protobuf types](grpc.md) <!-- feature PROTOBUF --> | Sessions & files → Protobuf types, Tools → Protobuf messages | `schema_list`, `schema_import`, `schema_select`, `schema_remove`; `protobuf_types` and `records_protobuf` decode messages |
| Plugin library <!-- feature LIBRARY --> | Phone only | Browse and install built-in plugins on the phone |
| Import plugin <!-- feature IMPORT_PLUGIN --> | Phone only | Pick `.axplugin` archives and confirm permissions on the phone |
| My plugins <!-- feature INSTALLED --> | Tools → Plugin actions (shows enabled actions) | `plugins_list` lists plugins; `plugin_configure` updates settings/scope (disables plugin until re-enabled on phone) |
| Plugin tools <!-- feature PLUGIN_TOOLS --> | Tools → Plugin actions | `plugin_actions` lists available actions and required fields |
| JSON toolbox <!-- feature JSON --> | Tools → Plugin actions | Enable the plugin on the phone, then invoke `plugin_tool` or `plugin_transform` |
| Passive checks <!-- feature CHECKS --> | Extended analysis → Passive checks | `records_checks` aggregates existing findings; re-scanning happens on the phone |
| Network simulation <!-- feature WEAK --> | Plugin actions → Network profile | `plugin_actions` lists actions; preview and confirm enabling on the phone |
| Local mock <!-- feature MOCK --> | Plugin actions → Mock response | `plugin_configure` saves settings/scope; confirm enabling on the phone |
| Open source licenses <!-- feature OPEN_SOURCE --> | Phone only | View notices and attribution under **Tools → More options** on the phone |

### Plugin Extension Points

Available plugin actions depend on enabled state, permissions, and scope on the phone—call `plugin_actions` again after updating plugins or settings. See [Plugin Extension Points](plugins.md#extension-points) for input/output specs.

| Plugin Contribution | Web Entry Point | MCP Tool |
| --- | --- | --- |
| Standalone tools `tools` | Plugin actions → Tools | `plugin_tool` |
| Codecs `encoders`, `decoders` | Plugin actions → Encode / Decode | `plugin_transform` |
| Detail inspectors `inspectors` | Analyze with this record → Plugin actions | `plugin_inspect` |
| Session analysis & export `analyzers`, `exporters` | Plugin actions → Session analysis / export | `plugin_session` |
| Traffic tags `annotations` | Extended analysis → Plugin tags | `records_tags` |
| Passive checks `passive` | Extended analysis → Passive checks | `records_checks` |
| Live rewrites `request`, `response`, local `responders`, shaping `networkProfiles` | Prompts to manage on the phone | `plugin_actions` returns `needs_device_action`; toggling and authorization stay on the phone |
