# Session Analysis

Use `sessions_list` to verify sessions and `recommendedSource`; the active capture's ID is also available from `capture_status.sessionId`. Prefer `liveHistory` during active capture (no need to stop capture). Use `closedHistory` after capture ends and finishes flushing to disk. When only `workingSet` is available, it represents only a recent window.

When using `liveHistory`, query once before actions start. To see new traffic, call `records_analyze` again for the same `sessionId` omitting `version` and `cursor` to obtain a fresh snapshot. Use timestamps and record IDs to distinguish newly added and updated requests. Each snapshot includes prior records—never sum totals across snapshots.

## Summarize First, Then Sample

1. For totals, failure breakdown, latency, or top sites, start with `records_analyze` passing `sessionId`, `source`, and any `filter`. Rely on the final `report` and check `matched`, `scanned`, and `incomplete`. Statistics cover all readable matches in that snapshot. MCP defaults to 3 sample IDs per group (max 20); `limit` does not change statistical coverage.
2. When hostnames and routes are needed, pass `includeContext: true` to `records_analyze`. Inspect `report.sites.topSites[].host` and `topRoutes[]` (`host`, `method`, `path`). If `sites.contextIncomplete` is true, some display context is missing while group counts remain valid. Paths omit query strings; `masked` means parts were redacted and `truncated` means clipped. Do not treat display paths as exact filter values. Describe endpoint purposes from evidence and distinguish inference from fact. If MCP validation reports `unexpected additional properties`, check the running version and tool cache per [Setup & Updates](setup.md). If an older phone does not support this parameter, omit it and inspect sample IDs instead.
3. Reuse `source`, `version`, and the original filter with `records_list` to locate a small set of relevant records. Combine sample IDs with outer `instanceId` and `sessionId` into a full `ref`, then call `records_get`. Add `includeContext: true` for latency breakdowns (`context.timing`). Related-request lookup covers the whole session; a later request to the same target does not alone prove a retry occurred.

## Interpreting Failures & Coverage

- `report.outcomes` counts only filtered matches. `confirmedFailures` equals `report.failures` (confirmed anomalies). `knownNonFailures` did not trigger failure conditions; `unknown` could not be determined. The three sum to `matched`. HTTP 200 gRPC requests still require checking final status. Never count `unknown` as success or failure.
- `report.outcomes.partialRecords` indicates incomplete retained content (requests, responses, or messages). `encryptedConnections` are TLS, DTLS, or QUIC connections not parsed as HTTP. Both may overlap with failures or unknown outcomes.
- Outer `unknownFailures` and `partialRecords` span all scanned records (including non-matches). When an older phone returns only outer fields, do not apply them to filtered matches. `incomplete` indicates coverage gaps—explain their impact using `incompleteReasons`, missed counts, and unreadable counts. `unknownOutcome` means some outcomes are unknown; `partialSearch` means incomplete previews may affect text search. `mcpOmitted` separately indicates display content omitted by the desktop server.

## Inspecting Bodies on Demand

Check `capabilities.operations` and `detailFields` first. Reuse `ref`, `source`, and `version` on a few samples, setting `direction` to `request` or `response`. Report only needed fields and redact sensitive values.

| Content | Preferred Call |
| --- | --- |
| JSON, text, or gzip-compressed HTTP content | Call `records_inspect` with `part: "body"` to decode the retained preview using message encoding. Check truncation and decode notices |
| Protobuf or compressed gRPC frames | Call `protobuf_types` first; pass its returned `version` as `records_protobuf.schemaVersion` even if the list is empty (keep the record's own `version` unchanged). Omit `frame` for non-streaming messages; start at frame `0` for streaming. Check `frames`, `unavailable`, `view.Type`, and `view.Notice`. Without schemas, interpret by field number only |
| Complete small byte sequences already on hand | `bytes_smart_decode` accepts standard Base64 and `maxSteps` (1–6), max 256 KiB per input and per step output. Check steps and notices; do not guess encrypted content |
| A whole body or large JSON beyond the preview | With permission to save locally, call `records_body_export` once using the same sample and direction. This desktop tool requires `records_body` on the phone. Set `decompress: true` for complete gzip data (64 MiB output limit). The default preserves retained bytes. Check `message`, `decompressed`, `partial`, and `incomplete`. Read the temporary file at `path` with a local program and return only the needed fields or summary. Treat the file as sensitive |
| A small raw range | Call `records_body`, decode each page according to its `encoding`, and continue via `nextOffset`. Base64 is transport encoding only. Decode each page to bytes before concatenating. Never decompress compressed streams page by page. Check `partial`, `retainedBytes`, and `size` |

## Batch Processing

MCP `records_list` defaults to 10 items per page, max 20 for plain history summaries, and max 10 with `includeContext` or `workingSet`. For custom per-record aggregation over large sets, paginate locally via the CLI (up to 80 per page), compute results locally, and send only summaries and relevant samples to the model—never stream full datasets page by page into context.

When MCP returns `scanPending: true`, pass `nextCursor` as the next `cursor`. The CLI returns separate progress pages—check for `nextCursor` even when `items` is empty. Use each cursor once and keep all other arguments unchanged. Restart from the beginning when switching between CLI and MCP; never mix cursors. On expired cursors or revision conflicts, discard partial stats and restart the query.
