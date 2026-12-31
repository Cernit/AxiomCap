# Repeater, Rules, Scripts, and Plugins

[Home](../README.md) · [中文](rules_CN.md) · [Docs Index](README.md) · [Sessions & Export](sessions.md) · [Plugin API](plugins.md)

First decide whether your test should hit a real server. Saving drafts, inspecting diffs, and running offline tests never send network traffic. Sending from Repeater creates a new real request—which can duplicate orders, payments, or writes—so always use authorized test servers and test data.

| What You Want to Do | Entry Point | Server Impact |
| --- | --- | --- |
| Tweak a parameter and resend once | [Repeater](#repeater) | Sends a new request; the original app does not receive this response |
| Pause the next HTTP exchange to inspect manually | **Rules → Breakpoints** | Request breakpoints wait before sending; response breakpoints trigger after the server already handled the request |
| Always return the same edited payload | [Quick Edit](#quick-edit) | Editing only the response still lets the server process the original request |
| Modify one field while keeping other dynamic values | **Rules → Rewrite → Rule-based rewrite** or [JavaScript Scripts](#javascript-scripts) | Depends on whether you modify the request or response |
| Return test data without contacting the server | [Local Mock](#plugins) | Answered directly by the phone on match |
| Prevent matching requests from going out | **Rules → Rewrite → Rule-based rewrite → Block request** | Dropped locally without forwarding |

## Repeater

1. Open **Repeater → Pick from records** or **New blank request** in the bottom bar. From any record detail view with a **Replay** button, you can also tap **Replay → Send to repeater** to carry over your edits.
2. Edit the request inside its tab. Before confirming send, verify the URL, headers, body, and target session—especially if changing hosts while original cookies or authorization headers are still attached.
3. Inspect the response, tweak another field, resend, and compare responses side-by-side. Back in **Analysis**, endpoint profiles show **Related replays** so you can jump back to your tab or send history.

Navigating back to the list preserves your edits; **closing a tab discards unsent changes**. Open tabs stay tied to the session they were created in—switching sessions never moves open tabs or auto-sends requests.

Drafts and search criteria for saved sessions are stored encrypted in app-private storage, deleted along with their session, and excluded from exports. Temporary workspaces exist only in memory. The paired Web UI supports viewing and comparing sent replays.

## Quick Edit

Run an offline test on the built-in sample first to see how full-body replacement behaves:

1. Open **Rules → Rewrite → Quick edit**. If asked for a source, choose **Manual entry** to load the built-in sample.
2. Switch to **Response**, change Lime's stock from `12` to `9`, and tap **Offline test** to compare **Original** vs. **After test**. If you're only exploring, you can stop and go back here.
3. To apply to your own test endpoint, tap **Save edit**, verify the name, match scope, and replacement content, then tap **Confirm save** and enable it under **My rewrites**. Re-saving after editing automatically disables the rule until you re-enable it.

Editing a body replaces the **entire body**—changing just stock also pins every other field in the response to the sample's values. Headers are replaced by name and occurrence index. To preserve dynamic fields, use field operations in **Rule-based rewrite** instead.

## JavaScript Scripts

Open **Rules → Rewrite → New script** and pick **Before response delivery**. Check the editor's **Script guide** for an inventory example. Tap **Offline test** to run against the built-in exchange, or import [the response list sample](../tools/scripts/items.js) to verify only the first item remains after testing. Offline testing runs against a copy of the exchange and does not guarantee live traffic matches the rule's scope.

Scripts execute synchronous JavaScript. In the request phase you edit `request`; in the response phase you can read the original request and edit `response`. `context` provides the phase, app, host, and protocol. Non-text bodies appear as `null`. `console.log` output is shown during offline tests.

- Each phase script is limited to 32 KiB and executes in a fresh QuickJS runtime capped at 150 ms and an 8 MiB JS heap.
- Streaming transfers, protocol upgrades, or bodies over 64 KiB may skip the corresponding phase. Script errors or timeouts leave the original message intact.
- Run code only from trusted sources—scripts can read URLs and bodies within their matching scope. Review the source code, scope, and sample data before sharing files exported via **Generate plugin**.

## Plugins

Install built-in plugins from **Tools → Plugin library**. Newly installed plugins start disabled; review permissions, settings, and scope under **Tools → Installed** before enabling.

| Built-In Plugin | How to Try It |
| --- | --- |
| Local mock | Scope it to a test endpoint and pick "Sequential, repeat last". The default sequence returns 503 first and then 200—handy for verifying retry UX. |
| Network simulation | Choose a high-latency or bandwidth-throttling preset, confirm app scope and parameters, compare against a normal network, and turn it off when done. |
| Business status codes, GraphQL helper | Surface application-level error codes or GraphQL errors hidden inside HTTP 200 responses, and filter matching records by tag. |
| JSON toolbox | Format and inspect JSON snippets from Plugin tools. |

**Passive security checks**, **Mock response**, and **Session report** are [optional developer examples](plugins.md#optional-examples). Note that **Mock response** rewrites a response *after* the server replies; when you want the phone to answer locally without contacting the server, use the built-in **Local mock**.

## Execution Order

Breakpoints and automatic rewrites apply to parseable HTTP exchanges captured via Local VPN or Root Proxy. Passive eBPF is read-only, and standalone replays bypass this live rewrite pipeline.

1. **Block rules run first.** Matching an **Allow request** rule lets normal processing continue.
2. **Local mock** answers immediately on match, skipping upstream forwarding, breakpoints, and rewrites.
3. **Manual breakpoints** take priority for their phase. If no breakpoint matches, AxiomCap follows the order in **Rules → Rewrite → Reorder** and runs only the first matching rewrite for the request phase and the first matching rewrite for the response phase. Even if that rule makes no change or fails, subsequent rules are not tried.

Breakpoints, rewrites, and their enabled toggles are stored locally on the device—stopping capture, creating/switching sessions, or deleting sessions never resets them. Manage them in bulk under **Rules → Rule groups**. When reviewing past sessions, check **Analysis → Analysis tools → Session rule log** for the active configuration snapshot at that time, and inspect individual record details for exact rule hits.
