# AxiomCap Plugin API 1

[Home](../README.md) · [中文](plugins_CN.md) · [Docs Index](README.md) · [Installing & Using Plugins](rules.md#plugins) · [Bundled Examples](../plugins)

Remote analysis requires separate authorization on the phone (see the [OpenAPI 3.1 contract](design/remote-v1.yaml)). Standalone tools, codecs, inspectors, and session actions can read their own settings. Remote calls run with an empty temporary store—they cannot read local persistent storage, and writes are not retained. Clients must re-fetch action references whenever a plugin's manifest, enabled state, or authorization changes.

## Optional Examples

The following examples are for plugin development and testing and are not bundled inside the APK:

- [Passive Security Checks](../examples/plugins/passive) — read-only passive inspection.
- [Mock Response](../examples/plugins/mock) — replaces JSON returned by the server (requests still hit the server). To answer locally on the phone without contacting the server, use the built-in [Local Mock](#local-responders).
- [Session Report](../examples/plugins/session-report) — summarizes requests by host and exports a Markdown table.

From the repository root, run `./gradlew :app:examplePluginCatalog`, copy the desired `.axplugin` files from `app/build/generated/exampleAssets/examples/` to your phone, and install them via **Tools → Plugin library → Import plugin**. After installing a passive check plugin, view findings under **Toolbox → Passive checks**. Existing findings remain accessible in session lists even after uninstalling the plugin.

## A Minimal Working Plugin

Create two UTF-8 files on your computer, place them directly in the root of a ZIP archive, and rename the extension to `.axplugin`. On your phone, open **Tools → Plugin library → Import plugin**, confirm installation, review permissions, and enable it. Matching HTTP records display a "Slow" or "OK" tag in the list; tap a tag to filter matching records or open **Plugin analysis** in record details to inspect exact timings.

`manifest.json`

```json
{
  "id": "dev.example.timing",
  "name": "Endpoint Timing",
  "version": "1.0.0",
  "apiVersion": 1,
  "author": "Example",
  "description": "Tag requests by duration and inspect HTTP status.",
  "entry": "main.js",
  "scope": { "method": "GET" },
  "permissions": [],
  "settings": [
    { "id": "threshold", "type": "select", "title": "Slow threshold (ms)", "options": ["200", "500", "1000"] }
  ],
  "contributes": {
    "annotations": [{ "id": "speed", "title": "Timing tag" }],
    "inspectors": [{ "id": "info", "title": "Endpoint timing" }]
  }
}
```

`main.js`

```js
axiom.registerAnnotation("speed", ctx => {
    if (!ctx.status) return null;
    const slow = ctx.duration >= Number(axiom.settings.get("threshold"));
    return {text: slow ? "Slow" : "OK", color: slow ? "orange" : "green"};
});

axiom.registerInspector("info", ctx => ({
    sections: [{
        title: ctx.host,
        rows: [
            ["Method", ctx.method],
            ["Status", ctx.status ? String(ctx.status) : "None"],
            ["Duration", ctx.duration + " ms"]
        ]
    }]
}));
```

## Packaging and Lifecycle

- Each AxiomCap instance allows up to 16 installed plugins, keyed by `id` (lowercase dot-separated identifier, at least two segments, each starting with a letter; digits, underscores, and hyphens allowed). Versions follow `1.0.0` or `1.0.0-beta.1`. `entry` defaults to `main.js`.
- Both compressed ZIP and uncompressed total size must stay within 256 KiB and at most 32 entries (including directories). Allowed files are `manifest.json`, `.js`, optional `settings.json`, `README.md`, and `icon.png` (max 256 × 256 px and 32 KiB). Filenames use ASCII letters, digits, dots, underscores, and hyphens separated by `/`—no hidden files, duplicate paths, parent traversal, absolute paths, encrypted entries, or symlinks.
- Internal modules use full paths relative to the **package root** (e.g., `const parse = require("lib/query.js")`) and export via `module.exports` or `exports`. Module caches live only for a single invocation. See [GraphQL Helper](../plugins/graphql).
- Import/install validates only archive layout, manifest, and syntax. Enabling loads the entry script and verifies every contributed item is registered exactly once. Network simulation runs once when toggled on to produce parameters for user confirmation. Top-level code should only register handlers, read settings, and require internal modules—access messages and storage inside callbacks. Every invocation runs in a fresh QuickJS runtime with synchronous JS only (automatic check invocations may batch multiple records). Do not store cross-request state in globals.
- Changing settings or scope disables the plugin automatically. Installing a new package with the same ID prompts to replace and lets you roll back to the previous version. Replace/rollback preserves user-selected scope but does not carry over settings, private storage, or enabled state. Uninstalling deletes the package and its config. Exporting copies the raw ZIP bytes including source and defaults—never embed secrets in a package.
- Plugins run in-process with an 8 MiB JS heap cap and 150 ms per-invocation limit, with no filesystem, timers, networking, Android reflection, or external module loaders. Install code only from trusted sources—especially plugins that rewrite traffic or persist data.

## Extension Points

Each group under `contributes` is an array of items with an `id` and optional `title`. IDs must be unique within their group, start with an ASCII letter, use letters/digits/underscores/hyphens, and be at most 48 characters. One package may declare 1–16 contributions total, registered via `axiom.register…(id, callback)`.

| Group | Registration API | Invocation & Return Value |
| --- | --- | --- |
| `inspectors` | `registerInspector` | Receives `ctx` when the user opens **Plugin analysis** on a record; returns a panel or `null` |
| `annotations` | `registerAnnotation` | Computes [list tags](#list-tags) asynchronously on demand. Receives `ctx`, returns `{text, color}` or `null`. Text max 48 chars; color in `blue`, `green`, `red`, `orange`, `gold`, `gray` |
| `decoders` | `registerDecoder` | Receives `(text, ctx)` in Codec decode actions; returns string or `{base64: "..."}` |
| `encoders` | `registerEncoder` | Same as above, for Codec encode actions. Both chain and undo with built-in steps |
| `tools` | `registerTool` | Standalone tool receiving context with `ctx.params`; returns a panel |
| `analyzers` | `registerAnalyzer` | Requires `session.read`; receives context with `rows`; returns a panel |
| `exporters` | `registerExporter` | Requires `session.read`; receives context with `rows`; returns UTF-8 text saved after user preview. `extension` may be `txt`, `json`, `csv`, `md`, `xml`, or `yaml` |
| `passive` | `registerPassive` | Requires `passive.run`; receives read-only view of one record and returns an array of declared issue IDs (max 1 per package) |
| `networkProfiles` | `registerNetworkProfile` | Requires `network.shape`; returns HTTP shaping parameters on enable. Must be in its own package (max 1) |
| `responders` | `registerResponder` | Requires `response.provide`; returns a local response before forwarding (max 1) |
| `request` | `registerRequest` | Requires `request.write`; modifies `ctx.request` (max 1) |
| `response` | `registerResponse` | Requires `response.write`; modifies `ctx.response` (max 1) |

### List Tags

Tags returned by enabled plugins automatically participate in filtering, statistics, and search without declaring extra extension points or requesting `session.read`. Existing scope and field permissions still apply.

- Users can tap a tag to filter, multi-select under **Filter records → Plugin tags**, or search by tag text and plugin name. **Analysis → Analysis tools → Tag stats** groups by **plugin ID + full tag text** (identical text from the same plugin counts once per record; color does not split groups; different plugins with identical text are counted separately).
- Prefer stable category labels and keep per-request details (like durations or order IDs) inside inspector panels. Because tags appear in lists, search results, and saved filter presets, avoid placing sensitive data in tag text.
- Computed lazily for visible rows during browsing, and batched across unloaded rows in the active session when filtering, searching, or aggregating. In-memory caches invalidate by record and annotation-plugin version. Once remote tag analysis is authorized on the phone, Web and MCP can also scan and read tags via `records_tags`. Callbacks should not rely on call count, execution order, or storage writes.
- Returning `null` omits a tag. If one callback fails, tags already produced remain usable; failed records are excluded from "No plugin tags" and skipped when excluding by tag. Tags never alter HTTP status or user notes/markers.

### Records and Permissions

`scope` supports `app` (package name), `host` (exact host or IP, no port), `method` (HTTP method), and `path` (encoded path starting with `/`, no query string). All specified fields must match the original request. The manifest sets defaults that users can override. Scope applies to inspectors, annotations, session summaries, passive checks, network profiles, local responders, and live rewrites (empty means unrestricted). Local responders require a non-empty host; [network simulation](#network-simulation) requires a single app or exact host and inherits single-app capture targets. Manual codec inputs and standalone tool forms ignore session scope.

Record callbacks (`ctx`) and session analyzer/exporter items (`ctx.rows[]`) include summary fields: `app`, `host`, `protocol`, `method`, `path` (query stripped), `status` (original upstream status, or `0` if none), `duration` (ms), `size`, `at` (Unix ms), and `partial`. `rows` contains summaries of all loaded in-scope records in the session (including connections), unaffected by UI filters and without headers or bodies.

Inspectors, annotations, passive checks, responders, and request/response hooks can also access `ctx.request` and `ctx.response` (`null` if absent), reflecting original request and upstream response with `method`/`status` (and `partial` in analysis views). Additional fields must be declared in `permissions`—write permissions do not imply read permissions.

| Permission | What It Grants |
| --- | --- |
| `request.url.read` | Read `request.url`, including query parameters |
| `request.headers.read`, `response.headers.read` | Read `headers` (lowercase names; string for single value, array for multiple). Sensitive headers (such as `Cookie`, `Authorization`) and hop-by-hop headers are withheld by the engine |
| `request.body.read`, `response.body.read` | Read `body` as complete UTF-8 text (compressed responses are decompressed when possible; binary, compressed requests, partial, or oversized bodies are `null`). Inspectors also get raw `bodyBase64` |
| `request.write`, `response.write` | Modify method or status code in the respective hook; editing full URL, headers, or text body also requires the matching read permission |
| `passive.run` | Run automatic read-only checks on in-scope raw HTTP exchanges (URL/headers/body remain gated by their respective permissions) |
| `headers.metadata` | Read names of non-empty sensitive headers in `message.metadata.present` and boolean attributes in `message.metadata.cookies` (never exposes cookie names, values, paths, or domains) |
| `network.shape` | Apply latency, jitter, per-stream throttling, and pre-send drops to matching HTTP exchanges (reads only its own settings) |
| `response.provide` | Return a local response directly without sending the HTTP request upstream |
| `session.read` | Read in-scope record summaries in session analyzers and exporters |
| `storage` | Use `axiom.storage` for plugin-private data persisted across restarts (writable only from standalone tools, session analyzers, and inspectors) |
| `session.storage` | Use `axiom.session` scoped to the active capture session (writable by live rewrites, readable by analysis callbacks in that session; cleared on disable, session switch, or capture stop) |

Codecs receive only the submitted input: the first argument and `ctx.text` contain UTF-8 text (`null` if not valid UTF-8), while `ctx.base64` always contains standard Base64 of raw bytes. Single-step input and output are each capped at 256 KiB, session text exports at 256 KiB, and total encoded VM input/output (source, params, context, data) at 1 MiB each.

### Passive Checks

The [passive security checks example](../examples/plugins/passive) demonstrates live automatic scanning inspired by [Burp's live passive tasks](https://portswigger.net/burp/documentation/desktop/running-scans/live-tasks). Refer to OWASP's [Information Exposure Through Query Strings](https://community.owasp.org/vulnerabilities/Information_exposure_through_query_strings_in_url) and [Session Management Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Session_Management_Cheat_Sheet.html) when triaging URL and cookie signals.

Below is a manifest snippet declaring a check that requires only summary fields. Rules ship with the plugin and never change engine networking behavior when uninstalled.

```json
{
  "permissions": ["passive.run"],
  "contributes": {
    "passive": [{
      "id": "transport",
      "title": "Check transport protocol",
      "issues": [{
        "id": "plain",
        "title": "Plaintext HTTP",
        "severity": "low",
        "confidence": "certain",
        "location": "request.url",
        "evidence": "The original request URL uses HTTP.",
        "advice": "Verify the environment and use HTTPS for production services."
      }]
    }]
  }
}
```

```js
axiom.registerPassive("transport", ctx => ctx.scheme === "http" ? ["plain"] : []);
```

- `ctx.scheme` comes from the original request URL. Requests may trigger before a response arrives and re-run once the response completes. Return the **complete current list of findings** for that record each time (duplicates are deduplicated). A plugin may declare 1–32 issues; titles, static evidence, and advice are capped at 64, 200, and 240 characters respectively.
- `severity` is `high`, `medium`, `low`, or `info`; `confidence` is `certain`, `firm`, or `tentative`; `location` is `request.url`, `request.headers`, `request.body`, `response.headers`, or `response.body`. The engine accepts only declared IDs and forbids injecting raw dynamic values into evidence, notifications, or tags. Per-record findings across plugins merge and keep the top 24 by severity.
- `headers.metadata` is authorized independently and exposes up to 64 valid `Set-Cookie` attribute entries per side (`secure`, `httpOnly`, `sameSite`, `sameSiteNone`) while keeping raw sensitive headers protected. Review scope before enabling URL or body reads.
- Check workers run separately from live rewrites and manual tools, queuing up to 512 tasks, coalescing per-record updates, and batching up to 12 records (~128 KiB budget per batch; compressed bodies re-budget after bounded decompression; oversized records run solo) without blocking network forwarding. The UI flags incomplete scans if plugins overload or time out. Up to 8 MiB of evicted pending records can be held during capture and written back once checked.
- Auto-checks run only on newly captured HTTP exchanges (including plaintext recovered via eBPF)—never on archive loads, imports, or standalone replays. Manual re-scans check loaded in-scope records in the session. Disabling a plugin halts queued work and drops unpublished results while keeping existing findings readable.

### Network Simulation

[Network simulation](../plugins/weak-network) defines five presets plus a custom profile via plugin settings. The snippet below adds request latency and downstream throttling for one test host:

```json
{
  "scope": {"host":"api.example.test"},
  "permissions": ["network.shape"],
  "settings": [{"id":"delay","type":"integer","title":"Request delay (ms)","max":30000,"default":400}],
  "contributes": {"networkProfiles":[{"id":"slow","title":"Slow network"}]}
}
```

```js
axiom.registerNetworkProfile("slow", () => ({
    delayMs: axiom.settings.get("delay"),
    jitterMs: 100,
    downKiB: 128
}));
```

- Each shaping package declares only `network.shape` and one `networkProfiles` entry; at most one shaping package can be active at once. On enable, the host calls the zero-argument callback once (settings-only—no requests, responses, session, or storage), validates and previews exact parameters/scope, and runs with those confirmed values without executing JS per request.
- Return an object with any subset of the integer fields below (omitted defaults to `0`, at least one non-zero). Jitter is randomized per request clamped at `0` minimum; `stallMs` applies only when a drop triggers.

| Field | Range | Meaning |
| --- | --- | --- |
| `delayMs` | `0–30000` | Base request delay in ms |
| `jitterMs` | `0–10000` | Max random +/- jitter added to delay |
| `upKiB`, `downKiB` | `0–65536` | Per-stream upstream/downstream cap in KiB/s (`0` = unlimited) |
| `dropPercent` | `0–100` | Probability (%) of aborting before upstream send |
| `stallMs` | `0–60000` | Extra stall (ms) before dropping (non-zero only when `dropPercent > 0`) |

- Scope is enforced by the host: in single-app capture, an empty `app` inherits the target app (if set, it must match); in multi-app, exclusion, or all-app capture, at least one in-scope package name or exact host is required. Changing capture scope revokes authorization. Applies only to parsed HTTP in Local VPN / Root Proxy (skips upgrades, passthrough, eBPF, and standalone replays).
- Block rules take precedence. Delay and drop run before local responders, breakpoints, rewrites, and upstream forwarding. Upstream throttling shapes request bodies sent upstream; downstream throttling shapes response bodies delivered to the client (including local responders). Clients may retry.
- Toggling mid-capture affects subsequent requests only. Enabling before capture binds authorization to the next capture with the same backend and targets; stopping capture, changing backend/targets, or restarting the app revokes authorization while keeping settings and scope. Shaping metadata stays recorded on captured entries even if the plugin is uninstalled.

### Local Responders

The [Local mock plugin](../plugins/local-mock) implements fixed responses, sequences, cycling, query matching, and template validation. The host picks the first matching authorized responder and assigns a 1-based per-session `ctx.sequence` per match (including matches later dropped by network simulation or canceled).

```json
{
  "scope": {"host": "api.example.test", "method": "GET", "path": "/items"},
  "permissions": ["response.provide"],
  "contributes": {"responders": [{"id": "example", "title": "Return local test data"}]}
}
```

```js
axiom.registerResponder("example", ctx => ({
  status: 200,
  headers: {"Content-Type": "application/json", "Cache-Control": "no-store"},
  body: JSON.stringify({attempt: ctx.sequence}),
  delayMs: 200
}));
```

- Supports status codes `200–599` (except `206`). `204`, `205`, and `304` must omit bodies; `HEAD` delivers no body. Up to 64 single-value response headers (no hop-by-hop or reserved sensitive headers). UTF-8 body up to 64 KiB. Optional `delayMs` (`0–30000`) is applied by the host after JS returns.
- Matches exact app, host, method, and encoded path on the original request (empty path matches all paths on that host). Block rules run first; once matched, local responders bypass breakpoints, rewrites, upstream forwarding, and fallback plugins. Busy, invalid, or failing plugins return a local error; client cancellation stops delivery. Active only on parsed HTTP in controlled proxy modes.
- Choosing **Fill settings from record** requires explicit user confirmation. `sample` fields accept `response.status`, `response.body`, or `response.headers` on text settings only (readable text bodies up to 4 KiB; copies only `Content-Type` and sets `Cache-Control: no-store`; strips query strings from path). Exported packages never contain user settings.

### Live Rewrites

Run only in controlled captures under Local VPN or Root Proxy. Block rules and manual breakpoints for the same phase run first; Quick Edit, Rule-based rewrites, scripts, and plugins share [rewrite order](rules.md#execution-order). Request and response phases order independently and run only the first enabled matching item (no fallback on no-op, skip, error, or timeout). Streaming transfers, bodies over 64 KiB, and protocol upgrades follow [script limits](rules.md#javascript-scripts). Passive eBPF and standalone replays skip live rewrites.

```js
axiom.registerRequest("page", ctx => {
    ctx.request.url = ctx.request.url.replace("page=1", "page=2");
    axiom.session.set("requests", (axiom.session.get("requests") || 0) + 1);
});
```

The example above requires `{"id":"page"}` under `contributes.request` plus `request.write`, `request.url.read`, and `session.storage`. URL rewrites must keep the same scheme, host, and port. Set headers via `ctx.response.headers["x-debug"] = "demo"` and remove individual headers with `delete` (never delete the `headers` object itself). Writing unauthorized fields, protected headers, or `null` bodies is rejected by Go validation. Response rewrites run after receiving the upstream response, so the original request is still sent. See the [Mock Response example](../examples/plugins/mock).

### Settings, Inputs, and Persistence

Declare `settings` either inline in `manifest.json` or in a root `settings.json` (not both). Standalone tools, analyzers, and exporters may also declare a `fields` array using the same schema:

```json
[
  {"id":"visible","title":"Show variables","type":"boolean","default":true},
  {"id":"count","title":"Count","type":"integer","max":100,"default":10},
  {"id":"field","title":"Field name","type":"text","default":"code"},
  {"id":"content","title":"Input","type":"multiline"},
  {"id":"mode","title":"Mode","type":"select","options":["Full","Brief"]}
]
```

Fields may use `"visibleWhen":{"field":"mode","values":["Full"]}`, referencing only an earlier unconditional `select` field and declared options. Hidden fields retain stored values—plugins should read conditionally based on mode.

Each form holds up to 16 fields (text up to 4 KiB each; `select` 1–16 options; `integer` requires `max` in `1–2147483647` and passes a JS number in `0–max`). Omitted defaults resolve to `false`, `0`, `""`, or the first option. Read settings with `axiom.settings.get("field")` and invocation inputs with `ctx.params.content`. Tools with input fields run when the user taps **Run**; tools without inputs run immediately on open.

Both `axiom.storage` and `axiom.session` provide `get(key)`, `set(key, value)`, and `remove(key)` (keys 1–64 JS chars, JSON-serializable values; up to 128 keys and 16 KiB per store). Writes commit only if validation succeeds and the plugin remains active; concurrent write conflicts drop stale writes. Avoid storing sensitive data—users can clear private storage from plugin details.

### Native Panels

```js
return {
    sections: [
        {title: "Status", badge: "Decoded", text: "Found 2 items"},
        {title: "Notice", warning: "Body is partial"},
        {title: "Fields", rows: [["Name", "Value"], ["page", "2"]]},
        {title: "Variables", json: {page: 2, limit: 10}},
        {title: "Query", code: "query Items { items }", collapsed: true}
    ]
};
```

The host handles collapsing, copying, table pagination, JSON tree navigation, and text rendering. `sections` must be an array of at most 32 sections. Tables total at most 500 rows with 1–8 string cells per row. Each cell or warning is capped at 4 KiB, section text at 16 KiB, title and badge at 256 bytes each. Use either `code` or `json` per section. Total panel payload is capped at 128 KiB with up to 32 levels of JSON nesting. Return `null` when there is nothing to display.
