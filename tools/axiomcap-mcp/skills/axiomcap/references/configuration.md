# Configuration & Capture

Check `capture_status` first. If a capture is already running, inspect its session and scope so you do not interrupt the user's work. Use `config_get` to inspect saved target apps, groups, and quotas; pass `{"domain":"backend"}` when needed to check the backend.

## Checking Apps

Use `capture_apps` to search by full package name or fragment. It searches package names first and falls back to display names when no package matches. Pass `byLabel: true` to search by the phone's localized display name. Up to 20 results are returned; narrow the query when `truncated=true`.

- `configured` means the package name is explicitly listed in the saved scope. Interpret it together with `targetMode`: packages listed under `exclude` are excluded, and `all` has no explicit package list.
- `launchable` indicates whether the current user can see the app in the launcher. When `installed: null` or omitted on older devices, install state is unknown. An empty search result does not prove an app is uninstalled. If the package name is already known, inspect `config_get` and `capture_preflight` directly rather than expanding capture scope.

## Modifying Settings & Starting Capture

In the `capture` profile, `config_get` can read all domains, but `config_preview` accepts only `target`, `groups`, and `recording`. Omit `domain` for these settings. Other configuration changes require the full profile.

Modify settings only when the user asks. Change one domain at a time: pass `savedRevision` from `config_get` as `config_preview.expectedRevision` along with the desired `patch`. Arrays replace wholesale. Verify the returned `change.patch`, then call `config_apply` with `change.expectedRevision` and `change.confirmationId`. Re-read the domain and verify that the same confirmation ID has state `saved`. On version conflict, re-read and preview again.

Only when the user requests capture and all targets are authorized, call `capture_preflight` to verify the saved backend, targets, and device readiness. Call `capture_start` only when `ready=true` and the scope matches. If per-session recording options are specified, pass the exact same options to both preflight and start. On `needs_device_action`, ask the user to complete the corresponding system authorization on the phone.

If a control operation returns `pending` or disconnects mid-flight, query the outcome via `operations_get` using the original `operationId`. If the receipt cannot be found, check current status to avoid duplicate submissions. To stop a specific capture, pass its `sessionId` to `capture_stop`.

## Zygisk Scope Warnings

Ordinary capture has no three-app limit. When Zygisk 3.0.5 certificate unpinning follows capture targets, it requires an explicit `include` list of 1–3 eligible apps. With `all`, `exclude`, or more than three eligible apps, unpinning is inactive for the entire selection.

Check `mcpUnpinWarning` in `config_preview` for the proposed target, `config_get` and `capture_preflight` for the saved target, and `capture_status` for the active session. The desktop sees the selected package count before phone filtering. It cannot verify the module state or a custom unpinning scope. Neither `ready=true` nor an absent warning confirms unpinning. Explain the limitation when relevant and keep the user's requested scope intact.

## Raw Packets vs. Request Records

`debug` means debug mode; `tproxy` means Root transparent proxy. HTTP request records, connection streams, and raw IP packets are counted separately. Even when `packets=false` and `packetCount=0`, a session may still contain request records and connection content.

Only when the user requests raw packets or PCAPNG: confirm `capabilities.packetRecording=true`, use local VPN or Root transparent proxy, and verify a single authorized app with an exclusive UID. Root mode also requires dual-stack TCP and UDP traffic to route through TUN. Pass `{"packets":true}` to both `capture_preflight` and `capture_start`, then verify `packets` in preflight and `capture_status`. Omitting the flag inherits the phone's next-capture choice; explicit `false` disables raw packet recording for this session only. Wait for history flush to complete before reporting final packet counts.
