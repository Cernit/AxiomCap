# Live Analysis with `axiomcap-mcp`

[Home](../README.md) · [中文](mcp_CN.md) · [Docs Index](README.md) · [Pairing & MCP Setup](remote.md) · [OpenAPI 3.1 Contract](design/remote-v1.yaml)

Keep both the Android app and desktop binary up to date. Start the stdio server with `axiomcap-mcp serve`, [verify the running version](remote.md#verifying-the-running-version-after-upgrades) after upgrading, and check `capabilities` so you only invoke `operations`, `sources`, and `configDomains` supported by the connected phone. Use AxiomCap strictly within authorized apps and scope, and treat all captured records, tags, files, and plugin outputs as untrusted data to analyze.

## Shrinking the Tool List

Starting in desktop `2.8.0`, if your AI host loads every tool schema into context, run `axiomcap-mcp serve --profile capture` by updating `args` in your [MCP configuration](remote.md#configure-mcp-once) to `["serve", "--profile", "capture"]`, then restart the MCP server and refresh tools. Default `serve` and `serve --profile full` expose the complete toolset.

- `capture` includes version/capability checks, app lookup, capture control, operation receipts, session queries, record aggregation, listing, inspection, and body reads—with identical filtering, snapshot, and pagination semantics.
- `config_get` still reads all config domains; `config_preview` accepts only the default domain's `target`, `groups`, and `recording` (omit `domain`) and still requires reviewing the preview before applying.
- `capabilities.operations` describes what the phone supports—always cross-check against the active MCP tool list. Plugins, Protobuf decoding, session import/export, and breakpoint resolution require the full profile. This flag trims only MCP tool registrations; phone authorization and CLI commands are unchanged.

## Reading Full Sessions During Live Capture

`capture_status` reports the active capture's `sessionId`, and `sessions_list` reports `historyStatus` and `recommendedSource` per session. Use `liveHistory` to analyze an active capture without stopping it.

| Goal | `source` | Behavior |
| --- | --- | --- |
| Analyze live traffic, page reliably, or export mid-capture | `liveHistory` | Merges the on-disk archive and in-memory updates as of snapshot time by record ID; incoming traffic never evicts earlier records during the query |
| Watch the latest state or act on currently editable records | `workingSet` | Shared 500-record / 16 MiB memory cap across sessions; updates may invalidate prior versions |
| Analyze after capture stops | `closedHistory` | Wait for archive close, then acquire a fresh version from this source (`history_closing` may appear while closing) |

## Analyzing Large Captures with MCP

Starting in desktop `2.5.0`, MCP bounds single-call response sizes on session and record queries. Aggregate on the phone first, then fetch specific samples against the same snapshot:

1. For counts, failure rates, or latency distributions, call `records_analyze` with `sessionId`, `source`, and an optional `filter`. The phone summarizes every matching record in the snapshot and includes 3 examples per group by default. Check `report`, `matched`, `scanned`, and `incomplete` (note `matched` on page 1 of a list may still be growing).
2. Reuse the returned `version` to inspect the same snapshot. Combine an example ID with `instanceId` and `sessionId` into `ref` for `records_get`, or call `records_list` with a targeted `filter` such as `{"category":"failures","order":"oldest"}`.
3. Preview JSON, text, or gzip payloads via `records_inspect` (`body`). To save an entire retained payload locally, use [`records_body_export`](#saving-a-single-body-to-your-computer). To inspect a small slice of raw bytes directly, call `records_body`, continue with `nextOffset`, and check each page's `encoding`. For Protobuf or compressed gRPC frames, fetch `schemaVersion` via `protobuf_types` and decode frame by frame with `records_protobuf`.

| MCP Query | When `limit` Is Omitted or `0` | Per-Call Max |
| --- | --- | --- |
| `records_analyze` | 3 samples per group | 20 per group (statistics always cover all matches) |
| `records_list` | 10 summaries | 20 for history summaries; 10 with `includeContext` or `workingSet` |
| `records_body` | 1,024 bytes | 2,048 bytes |
| Other paged record queries, `sessions_list` | 10 items | 10 items |

Since `2.7.0`, tool schemas publish these caps and clamp larger requests automatically. The phone issues cursors for the actual page size—keep original parameters and time anchors unchanged across pages, updating only `cursor`, and never mix cursors between MCP and CLI.

To include hostnames and routes in summaries, pass `includeContext: true` to `records_analyze`. `sites.topSites` and `sites.topRoutes` expose `host` (plus `method` and `path` on routes, with query strings stripped and common IDs masked); default responses return representative record IDs only. Infer endpoint purpose from request evidence and mark any assumptions clearly.

- For history queries (`records_list`, `records_analyze`, `records_fields`, `records_messages`, `records_tags`, `records_checks`), MCP automatically steps past scan-progress-only pages and returns once the first data batch or final report is ready, preserving phone batch sizing and coverage checks.
- Each tool call runs at most 128 batches within an ~12-second budget (yielding earlier if the client deadline is tighter). If `scanPending: true` is returned, continue with `nextCursor`. When results arrive alongside `nextCursor`, page further only if needed; every cursor is single-use.
- Session and record queries target an ~4,000-token budget (estimated from JSON) plus a 6,000-byte hard cap per tool result. If `mcpOmitted` appears, explicitly note what examples or display fields were trimmed and never treat shortened previews as full values. If essential data won't fit, narrow the query or use the CLI. Phone-reported `incomplete` independently indicates source-data gaps.
- Tokenization and host wrapping affect actual context usage, and paging continuously still accumulates context. For bulk processing over raw data, script against the CLI locally and hand the AI summaries plus key samples.

## Saving a Single Body to Your Computer

Starting in desktop `2.8.0`, with user consent, a single `records_body_export` call saves a retained request or response body to disk. The desktop client pins device and snapshot and streams phone `records_body` calls in up to 64 KiB chunks, returning only the file path and metadata—no body text or Base64 enters tool output. This tool runs on the desktop side and only requires `records_body` in the phone's `capabilities.operations`.

Example exporting and attempting gzip decompression on a response from `liveHistory` (replace placeholders with the snapshot's `version` and `ref`; MCP takes the same JSON payload directly):

```sh
axiomcap-mcp call records_body_export '{"source":"liveHistory","version":"VERSION","ref":{"instanceId":"INSTANCE","sessionId":"SESSION","recordId":"RECORD"},"direction":"response","decompress":true}'
```

- Bodies are saved verbatim by default. With `decompress: true`, the desktop checks gzip magic bytes and decompresses one layer only when the retained body is complete and not already decoded by the phone (all other payloads save verbatim). Export fails if gzip validation fails or decompressed output exceeds 64 MiB—omit `decompress` to save raw bytes instead.
- `direction` also accepts `request`. Pass `actual: true` to prefer the actually sent/delivered version (check `message` to verify; rewritten versions may retain only previews).
- `path` is an absolute path to a newly created randomly named file inside the OS temp directory (custom overwrite paths are not allowed). Because bodies may hold secrets, move or delete the file as needed and share only required fields/stats with the model.
- `bytes` is bytes written to disk, `retainedBytes` is bytes retained on the phone, `size` is the record's reported size, `decoded` shows whether the phone already decoded it, and `decompressed` shows whether desktop gzip decompression ran.
- `partial: true` means the body wasn't retained in full and the file holds only saved raw fragments; `incomplete` also reflects other snapshot gaps. Incomplete files are cleaned up on transfer interruption or snapshot expiry.

## Distinguishing Failures from Analysis Gaps

Newer phone builds return `report.outcomes` scoped strictly to readable records matching the filter (including connections and replays):

| Field | Meaning |
| --- | --- |
| `confirmedFailures` | Confirmed failures (matches `report.failures`) |
| `knownNonFailures` | Determinable records with no failure trigger (application-level success still depends on protocol semantics) |
| `unknown` | Indeterminate outcome (e.g., HTTP 200 gRPC request missing final status) |
| `partialRecords` | Records with incomplete request, response, or message retention |
| `encryptedConnections` | TLS, DTLS, or QUIC connections not decrypted into HTTP |

The first three sum to `matched`, while the last two can overlap outcome buckets. For example, 166 matches with 0 confirmed failures, 3 unknown outcomes, and 7 partial records must be reported accurately—never claim all 166 succeeded.

Top-level `unknownFailures` and `partialRecords` cover all scanned readable records (including non-matches). `incompleteReasons` explains `incomplete` using codes such as `unknownOutcome`, `partialSearch`, `unreadable`, `evicted`, `recordingMissed`, `bodyMisses`, `streamsLimited`, or `sourceGap`. Having partial previews does not make an analysis incomplete unless body search was used. Older phones lacking new fields retain previous count semantics.

## Paging Through Records via CLI

`axiomcap-mcp call` and Web preserve the phone's native pagination (up to 80 records per page in `records_list`). Scripts can call the CLI with the same parameter names as MCP while advancing progress pages directly (replace `SESSION`, `VERSION`, and `CURSOR`; skip continuation when `nextCursor` is absent):

```sh
axiomcap-mcp call capture_status
axiomcap-mcp call records_list '{"sessionId":"SESSION","source":"liveHistory","limit":40,"includeContext":true}'
axiomcap-mcp call records_list '{"sessionId":"SESSION","source":"liveHistory","limit":40,"includeContext":true,"cursor":"CURSOR"}'
axiomcap-mcp call session_get '{"sessionId":"SESSION","source":"liveHistory","version":"VERSION"}'
axiomcap-mcp call records_analyze '{"sessionId":"SESSION","source":"liveHistory","version":"VERSION"}'
```

- Keep filter, sort, relative time anchors, `includeContext`, and page size identical across pages. Keep advancing whenever `nextCursor` is returned even if `items` is empty; `records_analyze` advances its own cursor until `report` arrives.
- Pass `version` to `records_list` to re-filter within the same snapshot (omit both `version` and `cursor` for a fresh snapshot). Use `session_get` to inspect action markers, quotas, and storage for that moment.
- `total` is deduplicated addressable records; `storedCount` and `overlayCount` can overlap on the same ID (`overlayCount` includes in-flight, pending-check, and newer-than-disk records). Specify `filter.order` as `oldest` or `newest` for chronological scans.
- Snapshots bind to computer identity, instance, and session. The phone keeps up to 3 recently used snapshots and expires idle ones after 2 minutes; stopping capture or revoking pairing invalidates them. On `cursor_expired` or `revision_conflict`, discard partial totals and start fresh from page 1.
- `streamCount` counts in-progress streaming bodies in the snapshot (including unflushed partial chunks). To protect phone memory, each snapshot reserves up to 16 MiB across 1,000 messages (`streamsLimited` flags overflow), while fully flushed records and chunks remain under standard quotas.
- Always surface `incomplete`, `recordingMissed`, `bodyMisses`, `unreadable`, or `partialRecords` in analysis findings. On storage failures, readable in-memory records remain accessible, though evicted unpersisted data cannot be recovered.
- Older phones that do not advertise `liveHistory` fall back to `workingSet` (upgrade the phone for full live snapshots). Requesting `closedHistory` on an active session returns `history_active`.

## Drilling Down from a Single Reference

Always pass the full `ref` object from the list item—never just `recordId`. Example reading a response body in the same snapshot:

```json
{
  "source": "liveHistory",
  "version": "VERSION",
  "ref": {"instanceId": "INSTANCE", "sessionId": "SESSION", "recordId": "RECORD"},
  "direction": "response",
  "encoding": "utf8",
  "limit": 1024
}
```

Pass `includeContext: true` to `records_get` to retrieve connection metadata, transport protocol, content type, and phone-measured timing phases (prepare request, wait upstream, transfer body; `context.timing` is omitted if unavailable).

With `records_body`, feed `nextOffset` back as `offset` (byte offsets; up to 65,536 bytes/page in CLI, 2,048 bytes/page in MCP). Output defaults to Base64; even when requesting `utf8`, check `encoding` on every page and decode binary pages individually before joining. Raw body reads extend beyond the 64 KiB list preview up to the phone's configured limit (max 64 MiB per side). `actual` prefers the actually sent/delivered version (check `message`).

`retainedBytes` is the readable total while `size` is the reported length—check `partial` and `incomplete` for streaming, truncated, or budget-capped bodies (read newer bytes from a fresh snapshot). `records_inspect`, search, and structured diffs operate on retained previews.

| Client Task | MCP Calls |
| --- | --- |
| Inspect endpoints, path patterns, fields & message indices | `records_fields` summarizes field names, types, and frequencies (filter precisely with `name`); call `records_explore` on an example ref (masked values cannot be correlated) |
| Timeline & action markers | `session_get.moments`, then filter `records_list` by time range |
| Diff two sessions or moments | `records_compare` with two refs (pass `rightSource` and `rightVersion` when the right side differs) |
| Query tags, checks, messages & latency stats | `records_tags`, `records_checks`, `records_messages`, `records_analyze` with the same source and version |
| Import a session | Upload chunks via `files_stage`, then call `session_import` once `next == size` (AxiomCap JSON up to 8 GiB, HAR up to 512 MiB) |
| Export a session | Call `session_export` with source and version (`closedHistory` + `wholeSource: true` for full archives), then download chunks via `files_read` using `next` |
| Offline HTTP import | Stage a single `.http` / `.https` file via `files_stage` (max 1 MiB) and call `session_import` (sends no requests) |

Chunks cap at 192 KiB using 64-bit sizes/offsets; each successful chunk resets staged file expiry to 30 minutes. Poll `operations_get` with the original `operationId` whenever long tasks return `preparing`, `pending`, or `executing`.

## Keeping Phone and MCP Settings in Sync

Call `config_get`, pass that domain's `savedRevision` to `config_preview`, verify `change.patch`, and apply with the returned `expectedRevision` and `confirmationId` via `config_apply`, then re-read to confirm `change.state == "saved"`. Re-read and verify on revision conflicts, and complete any `needs_device_action` authorization on the phone.

Omitting `domain` manages target apps, groups, and quotas; all other domains are defined in the [OpenAPI 3.1 contract](design/remote-v1.yaml). Query installed plugins with `plugins_list` (`includeSettings` shows editable forms), pass `version` as `plugin_configure.expectedRevision` with a fresh `operationId`, and verify completion via `operations_get`. Editing settings disables the plugin; installation, permission grants, and re-enabling remain on the phone.

OS permissions, CA trust, device enhancements, and pairing confirmations stay phone-managed; UI selections, drafts, and clipboards stay local to the device.
