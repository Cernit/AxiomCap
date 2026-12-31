# Analyzing and Saving Sessions

[Home](../README.md) · [中文](sessions_CN.md) · [Docs Index](README.md) · [First Capture](getting-started.md#first-capture) · [Repeater & Rules](rules.md) · [Web Workspace & AI](remote.md#web-workspace)

AxiomCap integrates its on-device Go analysis engine straight into the session workspace: **Capture**, **Analysis**, and **Repeater** all share the active session. Without exporting to a computer, you can run endpoint grouping, cross-protocol field tracing, P50/P95 latency breakdowns, and three-way comparisons (exchanges, actions, and sessions). The exact same engine powers the desktop Web UI and AI (MCP) so remote analysis stays fast and token-efficient.

Tap **History** at the top of Capture (or the session title on Analysis/Repeater) to search, rename, import, or switch sessions. While inspecting an older session, a banner indicates if a live capture is still running—tap **Go to capture** to jump straight back.

Reopening AxiomCap lands on **Capture**. If the previously selected session is still on the device, filters, sort order, scroll position, analysis state, and repeater tabs are restored automatically. Opening the app never starts capturing or sends requests on its own.

## Finding Retries After a Failure

Reproduce the left screenshot on the homepage using [shop.har](../tools/fixtures/sessions/shop.har). On your phone, open **History → Import**, choose **HAR 1.2**, check the preview, and confirm importing the 6 records. If you only want to browse the results in Analysis, open **Analysis → Practice → Store practice** and switch to **Inventory and retries**.

1. In the imported record list, tap **Sort → Oldest first**. Records 3 and 4 are both `GET /v2/items?page=2`.
2. Record 3 takes 910 ms and returns HTTP 503 with `"message":"try again"`; the next record takes 254 ms and returns HTTP 200 with page 2 of items.
3. Tap **Select**, check both records in order, and compare them. Placing the failed request as A and the successful one as B shows latency dropped by 656 ms (swapping A and B flips the sign).

This fixture models an explicit retry. In real debugging, two adjacent requests to the same URL might also come from separate user actions—corroborate with action markers, business IDs, and server logs. You can also [verify this exact store sample in Web and MCP](remote.md#verifying-web-and-mcp-with-the-store-sample).

## Comparing Two Coupon Attempts

Both requests in the right screenshot on the homepage return HTTP 200, yet only the second coupon applies. Open **Analysis → Practice → Store practice** to reproduce this dataset.

1. Under **Compare → Exchanges**, tap A and B and select the two `POST /v1/apply` records in chronological order.
2. Choose **Response → Response body** and toggle **Differences only**. The business code `code` changes from `1203` to `0`, and `minSpend` changes from 50 to 30.
3. Switch back to **Request** and compare `voucher`. The order total is 34: the first voucher `SAVE15` misses the minimum spend, while `SAVE8` applies and lowers the total to 26.

## Endpoints, Cross-Protocol Tracing, and Action Markers

- **Endpoint profiles & latency analysis**: Open **Analysis → Endpoints** to browse request and error counts by site and grouped route (numeric/UUID segments merge automatically into `{id}`). Open **Analysis tools → Request timeline** for P50/P95 percentiles, slow-request rankings, and waterfall views.
- **Cross-protocol field index & value tracing**: Open **Analysis → Data** to browse path, query, form, JSON, and decoded message fields across the entire session. Search a business value (such as `SAVE8` or `8721`) to follow it across `offers[].ref`, `voucher`, `applied[].code`, or across HTTP, gRPC, and WebSocket.
- **Action-interval review**: Before performing a UI step, tap **Add marker** on the Capture screen, notification shade, or floating controls (for example, mark "Standard shipping" and then "Switch to next-day" before changing delivery). Floating controls are enabled by default and can be authorized or disabled under **Capture → More settings**. Review every request and stream message in each interval under **Analysis → Actions**.
- **Three-dimensional comparison**: Under **Analysis → Compare**, run **Exchanges** comparison (headers, query params, JSON fields, and raw bytes), **Actions** comparison (all endpoint and field changes between two marked intervals, such as `shippingFee` changing from 0 to 6), and **Sessions** comparison (added/missing endpoints and status changes between two sessions—note any coverage notices on closed archives).

Long-press any record to add color tags and notes. **Analysis tools** in the top right also houses the detailed site map, message history, capture diagnostics, session rule log, plugins, and export shortcuts.

## Long Sessions and Large Bodies

The record list streams from the on-disk archive on demand. While scrolling back through earlier traffic, incoming requests never push your reading position away; tap the new-records indicator to jump back to live traffic. Search and filtering cover all readable records in the session, with body search scanning retained previews.

**Pause list** and **Clear screen** affect only the UI while capture continues in the background—tap **Resume list** to resume live scrolling, or reset filters to bring cleared entries back.

While **Pause capture** is active, new requests are not recorded and will not be backfilled on resume. Pending breakpoints still need resolution, and rewrites or local mock may still apply. Confirming **Stop** ends the capture and cancels any pending breakpoints.

**Adjust limits under Capture → More settings → Record storage (changes take effect on the next capture):**

- **Session archive**: Defaults to 1 GiB per capture, configurable from 32 MiB to 4 GiB (connection streams share this budget). Once full, the live list may still show records not yet written to the archive—watch for storage warnings.
- **HTTP body**: Retains up to 64 MiB per side by default (original request and upstream response counted separately). Detail views preview the first 64 KiB by default; larger retained bodies can be read in pages or exported. Rewritten versions keep previews.
- **Live working set**: Keeps up to **500 records / 16 MiB** in memory; older persisted records remain scrollable directly from disk. When analyzing long captures from desktop or AI, prefer [`liveHistory` or `closedHistory`](mcp.md#reading-full-sessions-during-live-capture).

## Import and Export

Open **History → Import**, pick a format, verify the preview, and confirm. Importing creates an independent local session without sending any network requests. Export an entire session via **⋮ → Export** on its History row; to share only specific records, filter or multi-select first and confirm the source and count in the export preview.

| Format & Size Limit | Best Used For |
| --- | --- |
| **AxiomCap JSON (8 GiB)** | Complete backup and migration, preserving exchange versions, stream messages, color tags, and notes. Supports `.axcap` and `.json`. |
| **HAR 1.2 (512 MiB)** | Exchanging HTTP logs with browsers or other capture tools. Choose between "Original request & upstream" or "Actual sent & delivered". Excludes trailers, stream messages, and binary request bodies. |
| **Plaintext HTTP (1 MiB)** | Importing a single request (optionally paired with its response) as HTTP or HTTPS. |

Both JSON and HAR support up to **150,000 records** per file, with up to 64 MiB each for original request and response bodies. To preserve action markers, wait for the archive to finish closing, export the entire session as JSON, and include notes (plus query strings and bodies as needed; manually selecting all rows does not include action markers). Unsent Repeater drafts stay local to the phone, and raw IP packets must be [exported separately as PCAPNG](packets.md#storage-and-export).

Paired computers and the phone enforce the same per-file limits. For large web transfers, each computer can stage up to 8 GiB each for uploads and downloads, expiring after 30 minutes of inactivity (extended automatically during active transfers). During import, the phone needs room for both the uploaded file and the new archive plus 64 MiB of headroom—see [Transferring Large Sessions on Web](remote.md#transferring-large-sessions-on-web).

> **Review exports before sharing.** Capture data is stored in plaintext inside app-private storage excluded from system backups. Even with query strings, bodies, and notes unchecked, exported files can still expose PII, cookies, or credentials in URL paths or headers. Deleting a session on the phone does not delete previously exported copies.

## Comparing Two Plaintext HTTP Files

1. Copy [items-before.http](../tools/fixtures/http/items-before.http) and [items-after.http](../tools/fixtures/http/items-after.http) verbatim to your phone. Import both via **Tools → Import records → Import a single HTTP exchange**, selecting **HTTP** as the original protocol.
2. At the bottom of the second record's detail screen, tap **Compare**, switch to **All in-memory records**, and pick the record whose query contains `run=before`. If it isn't listed, reopen both records from **History** first.
3. Tap the swap button so A is `before` and B is `after`. Under **Response → Response body**, `items[1].stock` changes from 12 to 9; under **Request → Query parameters**, verify repeated `tag` keys, valueless `flag`, and empty `empty=`.
