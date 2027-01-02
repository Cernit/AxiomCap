# Connecting AxiomCap to Your Computer & AI (MCP)

[Home](../README.md) · [中文](remote_CN.md) · [Docs Index](README.md) · [Analyzing Large Captures](mcp.md#analyzing-large-captures-with-mcp) · [First-Time Pairing](#first-time-pairing) · [ADB Forwarding](#using-adb) · [Web Workspace](#web-workspace) · [MCP Setup](#configure-mcp-once) · [Reconnecting](#switching-phones-and-reconnecting)

The phone's Go core handles capture, storage, and full-session analysis; on your computer, a single `axiomcap-mcp` binary unlocks the **local Web Workspace**, **CLI**, and **AI (MCP)**—all sharing one pairing.

> **Pair only trusted computers.** While remote access is enabled, any local process holding the paired private key can read all sessions, start/stop captures, modify settings, delete records, and replay requests. Never share your private key file. AI clients may send tool results to remote model providers—confirm what data is appropriate to share first.

When analyzing large captures with AI, aggregate matching requests and latencies on the phone first, then inspect representative samples. While a capture is still running, pin a snapshot with `liveHistory`. See [query examples and payload limits](mcp.md#analyzing-large-captures-with-mcp).

## Choose a Connection Method

1. On your phone, open **Tools → Remote access / AI**. Enable **LAN** on a trusted local network or **ADB forwarding** for USB (authorize the computer first). If the agent runs on the same phone and shares its loopback network, choose **ADB forwarding** and use the displayed `127.0.0.1` addresses directly. No USB cable or ADB commands are needed in that case.
2. For **one-click AI setup**, tap **Copy for AI** and paste the instructions into an AI client that can run terminal commands. For **manual setup**, download the binary below or go straight to [pairing](#first-time-pairing) if already installed. For USB, check [port forwarding](#using-adb) first.
3. On first connection, verify the 6-digit code on both sides and confirm, then run `axiomcap-mcp call capabilities`—receiving the list of phone operations confirms the CLI works. Run `axiomcap-mcp web` for the Web Workspace, or [verify MCP](#verifying-the-running-version-after-upgrades) inside your AI host.

You can validate your connection right away using the [store sample](#verifying-web-and-mcp-with-the-store-sample) without starting a capture. Turn off remote access on your phone when finished (your pairing and any active capture remain intact). To revoke a computer's access, unpair it under **Paired computers** on the phone.

## Live Collaboration After Pairing

Once connected, tell your AI assistant which app you want to inspect (app name or package name) and what you want to investigate. If you only asked to connect, the AI will explain that it can capture your chosen app and offer ready-to-use prompt templates without starting capture automatically.

- **You operate the app**: *"Capture traffic only for `<app>`. Tell me when capture starts so I can use it, and analyze the live traffic as I go to see which requests are slowest or failing."* Works over LAN.
- **AI operates the app via ADB**: *"The phone is connected via ADB. Use AxiomCap to capture traffic only for `<app>`. Once capture starts, open it via ADB and `<action>`, then analyze the live traffic to see which requests are slowest or failing."* Requires the same phone to be attached via ADB and explicit authorization for an ADB-capable AI to operate the target app (MCP controls AxiomCap while ADB drives the app).

## Downloading the Desktop Binary from Your Phone

The desktop binary and [Skill](../tools/axiomcap-mcp/skills/axiomcap/SKILL.md) ship inside the APK and are served directly by your phone once remote access is turned on. The onboarding page defaults to HTTP port `9528`, while pairing and control default to HTTPS port `9527` (if occupied, use the exact address currently shown on the phone).

| MCP host | Manifest Platform | Binary Inside ZIP |
| --- | --- | --- |
| macOS (Apple Silicon) | `darwin-arm64` | `axiomcap-mcp` |
| macOS (Intel) | `darwin-amd64` | `axiomcap-mcp` |
| Windows x86_64 | `windows-amd64` | `axiomcap-mcp.exe` |
| Linux x86_64 | `linux-amd64` | `axiomcap-mcp` |
| Linux ARM64 (aarch64) | `linux-arm64` | `axiomcap-mcp` |

Both Linux builds are static and run without glibc. On an ARM64 phone, the agent needs permission to run native Linux executables. Install in a private directory that allows execution, such as `~/.local/bin`, and check `axiomcap-mcp --version` before pairing.

### Manual download and verification

1. Open the AI setup URL using the connection method chosen above without following redirects. To verify the guide page itself, save the raw response and compare against the SHA-256 displayed on the phone (`shasum -a 256` on macOS, `sha256sum` on Linux, or `Get-FileHash -Algorithm SHA256` in Windows PowerShell). Stop immediately on any mismatch.
2. Read the Markdown guide and pick your platform under `packages` in the embedded JSON manifest. Combine the download origin with `path`, verify the ZIP's `size` and `sha256` before extracting, and check `executableSha256` plus every entry in `skills`. The ZIP bundles the full `skills/axiomcap` directory and license notices. If the executable hash is unchanged on upgrade, you only need changed skill files.
3. Pair using the control address listed on that page. Both ports can change if occupied, and upgrading or switching networks changes the guide—always copy fresh details from the phone. Keep existing pairing files when upgrading and follow the [setup reference](../tools/axiomcap-mcp/skills/axiomcap/references/setup.md).

For other architectures, [build the desktop binary from source](build.md#desktop-binary). The binary and manifest share [VERSION](../tools/axiomcap-mcp/VERSION), versioned independently of the APK.

## First-Time Pairing

Use the `axiomcap-mcp` version distributed by your current phone. Examples below assume it is in `PATH` (or invoke it by absolute path). The steps show LAN; for USB, use [localhost and forwarded ports](#using-adb).

1. On the phone, open **Tools → Remote access / AI**, select **LAN**, and turn it on (allow local network access if prompted).
2. On your computer, run the command shown on the phone, e.g. `axiomcap-mcp connect 192.168.1.103` (port defaults to `9527`; include `IP:port` if the phone uses another port).
3. Both devices display the same 6-digit code with a 5-minute countdown on the phone. **Tap Pair on the phone only if you just initiated this connection and both codes match.** Tap Reject for any unexpected prompt or mismatch.
4. Run `axiomcap-mcp web` to open the Web Workspace in your browser (keep the terminal running; press `Ctrl+C` to stop). On headless setups or when auto-open fails, pass `--no-open` and open the printed localhost URL manually.

Both LAN and ADB use mutual TLS 1.3 (mTLS). On first `connect`, a local P-256 private key and `devices.json` are generated inside your user config directory's `AxiomCap` folder (override with an absolute path in `AXIOMCAP_MCP_HOME`; key permissions on macOS/Linux are `0600`). Never share or publicly sync this directory; if a computer is lost, revoke it under **Paired computers** on your phone.

Paired sessions still honor plugin scopes, storage limits, and Android system conditions (VPN, notifications, Root). Upgrade both phone and desktop together; legacy HTTP control and separate web/MCP pairing flows have been removed, so upgrading from legacy versions requires pairing once under the current protocol.

### Migrating from System Keystores

The desktop client now stores its private key in a local file across all platforms. Legacy keys in macOS Keychain or Windows CNG are not read, exported, or removed. If a computer was previously paired using a system keystore, unpair the old entry under **Paired computers** on each phone, then run `axiomcap-mcp connect <phone-ip>` and confirm the new 6-digit code. Existing Linux file keys continue to work.

Recommended install paths are `~/.local/bin/axiomcap-mcp` (macOS/Linux) and `%LOCALAPPDATA%\AxiomCap\bin\axiomcap-mcp.exe` (Windows), referenced by expanded absolute path in MCP config. Preserve your pairing files when upgrading, stop running `web` and `serve` processes before replacing the binary, and restart them afterward.

## Verifying the Running Version After Upgrades

Since desktop `2.7.1`, calling MCP `server_info` in your AI host works offline and reports the running `serverVersion`, the on-disk `installedVersion` at the launch path, and `restartRequired` (computer-only; `apiVersion` here reflects the phone protocol version supported by the desktop binary). Successful MCP and CLI `capabilities` calls also include these three desktop fields alongside the phone's `apiVersion`.

- `restartRequired` becomes `true` if the binary at the launch path was replaced, removed, or retargeted via symlink. Official APK-bundled binaries embed a readable version marker; legacy, custom-built, or unreadable files may show `installedVersion: null`. Detection never executes the replaced file—always verify hashes against the manifest.
- Compare the host's `serverVersion` against the download manifest and `--version` at the fixed install path. If `server_info` is missing, returns an older version, or rejects `includeContext`, check whether the host still points to an old path, restart its MCP server, and refresh tools.
- Running `axiomcap-mcp call server_info` starts a fresh CLI process and does not prove what version a long-running MCP host is running—verify MCP separately inside the host.

MCP operation errors return `isError=true` with `code`, `message`, `suggestion`, and `retryable` in both text and structured output (parameter validation errors come from the SDK), and the CLI prints the same codes and suggestions to `stderr`. Check selected device/trust on `unauthorized`, network and control address on `device_unavailable`, and upgrade on `version_mismatch`. If a capture control call is interrupted, query `operations_get` with its `operationId`—never auto-retry write operations blindly.

## Configure MCP Once

Verify your installed version with `axiomcap-mcp --version`. `2.4.0+` adds [live snapshots and paged body reads](mcp.md); `2.5.0+` adds auto-scanning and payload budgets for [large captures](mcp.md#analyzing-large-captures-with-mcp); `2.6.0+` adds [one-shot raw packet recording](packets.md#starting-from-axiomcap-mcp) (requires phone `capabilities.packetRecording=true`); `2.7.0+` trims tool descriptions and adds host/route context.

MCP runs over stdio with the full toolset by default (`serve`). Starting in `2.8.0`, if you only need capture control and core analysis, change `args` below to `["serve", "--profile", "capture"]` to [shrink the tool list](mcp.md#shrinking-the-tool-list), then restart the host's MCP server and refresh tools.

For clients supporting `mcpServers`:

```json
{
  "mcpServers": {
    "axiomcap-mcp": {
      "command": "/absolute/path/to/axiomcap-mcp",
      "args": ["serve"]
    }
  }
}
```

For Codex `config.toml`:

```toml
[mcp_servers.axiomcap-mcp]
command = "/absolute/path/to/axiomcap-mcp"
args = ["serve"]
```

MCP can start before pairing—just run `connect` under the same OS user account prior to the first call. Each MCP call reads the currently selected device (switching devices mid-scan aborts the active scan). `pair` and `unpair` are CLI-only. Call `capabilities` to inspect phone operations and match them against the active MCP tool list (enabled plugins also affect returned operations).

To let an agent start and stop captures remotely, enable standby notifications under **Remote access / AI** on the phone. For Local VPN, expand **Environment check** to verify authorization; if not authorized yet, start and stop one Local VPN capture manually on the phone to grant the OS prompt, after which remote starts will work. The agent can then list apps with `capture_apps`, check readiness with `capture_preflight`, and start with `capture_start` (using saved phone settings—inspect via `config_get` and update via `config_preview` + `config_apply`). Under Root Proxy, Root authorization is confirmed by AxiomCap on the phone at startup.

[Live analysis](mcp.md) pins the active capture with `liveHistory`, reads large bodies in byte pages with `records_body`, and checks markers/quotas with `session_get`. Override the desktop config directory via absolute path in `AXIOMCAP_MCP_HOME` (falls back to legacy `AXIOM_MCP_HOME` if unset).

Keep phone and computer upgraded together. After overwriting an APK install, verify remote access is toggled back on, reconnect your MCP server if the host cached old tool definitions, and verify targets/backend before capturing.

## Switching Phones and Reconnecting

| Command | Effect |
| --- | --- |
| `axiomcap-mcp devices` | Lists saved device IDs/addresses and probes connectivity and trust (`*` and `[selected]` mark the active device) |
| `axiomcap-mcp connect` | Reconnects to the active phone (auto-selects if only one phone is paired) |
| `axiomcap-mcp connect <device-id>` | Switches to a paired phone (unique ID prefix accepted) |
| `axiomcap-mcp connect <new-ip>` | Updates address without re-pairing when the phone's public key matches |
| `axiomcap-mcp disconnect` | Clears the active selection while keeping pairings (subsequent MCP/Web calls stop accessing the phone) |
| `axiomcap-mcp forget <device-id>` | Unpairs on the phone and removes the local record (omitting ID targets the active phone) |
| `axiomcap-mcp forget --local <device-id>` | Removes a stale local record when a phone is lost or wiped (does not revoke trust on the original phone) |

`devices` probes saved addresses in parallel with a 2-second timeout using fresh mTLS connections to verify identity and call `capabilities` (reporting reachable, unauthorized/re-pair required, or timed out). Probing never scans the LAN, switches devices, or starts pairing. Phones with remote access turned off remain listed.

If an address is unreachable, verify the phone's remote toggle and network. When a phone changes IP, `axiomcap-mcp connect` tries the last address first, then discovers and authenticates the same phone over LAN (on networks blocking multicast, pass the new IP directly—MCP config stays unchanged). An open Web Workspace stays pinned to its initial phone; restart `web` after switching devices. If a disconnect interrupts a write operation, check `operations_get` with its `operationId` rather than resending.

If the onboarding page opens but MCP reports `device_unavailable`, run both `axiomcap-mcp call capabilities` and MCP `capabilities`—remember onboarding and control use different ports. Since `2.8.1`, connection errors specify whether failure occurred during TCP dial, TLS handshake, or request/response I/O. Long-lived MCP servers may reuse connections; if a reused connection drops unexpectedly before response headers arrive, safe idempotent calls such as `capabilities` and `capture_status` retry once automatically (timeouts, sent mutations, plugin calls, and single-use cursor queries never auto-retry).

The phone can revoke any computer independently even with remote access off. Turning off remote access stops listeners, standby, and transient requests while keeping pairings and active captures. Pairing codes expire after 5 minutes; active listeners do not auto-stop after 30 minutes, though app termination or phone reboot requires manually re-enabling remote access.

## Using ADB

Run `adb devices` on a trusted computer to confirm the target phone is authorized. Select **ADB forwarding** on the phone, enable it, and tap **Copy for AI** for an ADB-capable AI client. Because the phone binds only to `127.0.0.1`, the computer must forward ports to reach the onboarding page and control API—no shared LAN required.

For manual setup, expand **Manual connection** on the phone and use the exact ports shown (with multiple devices, replace `adb` with `adb -s <serial>`). Check `adb forward --list` first and reuse a forward only when both device and both ports match—never overwrite conflicting forwards.

Forward the download port (default `9528`) when installing or updating from the phone:

```sh
adb forward --no-rebind tcp:9528 tcp:9528
```

Forward the control port (default `9527`). Download from the phone URL (default `http://127.0.0.1:9528/`) per [Downloading the Desktop Binary](#downloading-the-desktop-binary-from-your-phone); skip port `9528` if your binary is already up to date.

```sh
adb forward --no-rebind tcp:9527 tcp:9527
axiomcap-mcp connect 127.0.0.1
axiomcap-mcp web
```

Host and device ports must match for each forward. Verify the 6-digit code on first pairing (computers already paired over LAN reuse their existing trust). Remove the download forward (`adb forward --remove tcp:9528`) once verified; keep the control forward active while using Web or MCP, and remove it (`adb forward --remove tcp:9527`) when finished.

## Web Workspace

Use the left sidebar under **Capture** to pick a session and data source: **Working set** shows records currently buffered in memory on the phone, **Live snapshot** pages through persisted + in-flight records of an active capture, and **Closed archive** reads the finished archive after capture stops. Capture status refreshes periodically; click **Query** to reload page 1, or enable **Auto-refresh** on page 1 of a live working set (polls every 3 seconds and pauses when you scroll, check rows, or open details). Switch sessions by date or ID under **History**. Filters and Repeater tab selections are kept per session in the browser and cleared on disconnect; unsent phone drafts stay on the phone.

- **Browse records**: Press `/` to focus search and `Enter` to query; filter by method, time, target, or body (`Esc` discards unapplied edits). Open **Waterfall** to align timings against the earliest start time on the current page (hollow dots mark missing timing).
- **Inspect & diff**: Click any record or duration bar for details and step through with `↑` / `↓`. Load **Request** or **Response** payloads on demand. Check two records in order and click **Compare selected**, or mark one as **A** inside details and navigate to another page to compare.
- **Analyze sessions**: The right-hand overview summarizes only the current page, while **Analysis** aggregates every match in the selected source/filter and flags incomplete coverage. Click entries in latency rankings to jump back to details.
- **Rules & tools**: Manage phone rules under **Rules** and open decoders/inspectors under **Tools** (navigation moves to the bottom on narrow viewports; press `?` for shortcuts).

### Transferring Large Sessions on Web

Web and phone share the same per-file limits: 8 GiB for AxiomCap JSON and 512 MiB for HAR. For complete backups, select the closed archive, whole source, and AxiomCap JSON, checking query strings, bodies, and notes as needed. Ensure the phone has room for both the uploaded file and the new archive plus 64 MiB headroom (see [Import & Export](sessions.md#import-and-export)).

Browsers supporting direct file-save pickers stream downloads straight to disk; other browsers downloading files over 8 MiB rely on private origin storage and temporary space. Each successful chunk extends staged file TTL by 30 minutes (re-export if expired).

If upload completes but the phone runs low on space while creating the archive, keep the page and file selection open, free up space, and click **Retry import of uploaded file**—if the staged copy is still valid, it is reused without re-uploading.

## Verifying Web and MCP with the Store Sample

1. Upload [shop.har](../tools/fixtures/sessions/shop.har) under **Import session** in Web (or import it on the phone via **History → Import**). Remember temporary records under phone **Analysis → Practice** are local-only.
2. Filter that session by upstream status `503`. You should see one `GET` taking 910 ms.
3. Call `sessions_list` in MCP to get `sessionId`, then call `records_list` (or run via CLI):

```sh
axiomcap-mcp call sessions_list
axiomcap-mcp call records_list '{"sessionId":"REPLACE_WITH_SESSION_ID","source":"closedHistory","filter":{"upstreamCode":503}}'
```

With MCP connected, try sending this prompt (replacing `<SESSION_ID>`):

> Analyze only the store sample session I imported (`<SESSION_ID>`). Find the request that returned 503, check whether a later request hit the same URL and method, and report both status codes, durations, and the difference. Do not start capture, replay requests, or modify data.

The fixture reports 910 ms on the 503 and 254 ms on the following 200—a 656 ms speedup. See [Live Analysis with MCP](mcp.md#analyzing-large-captures-with-mcp) for bulk workflows.

## API Contract and Operation Receipts

See the [OpenAPI 3.1 contract](design/remote-v1.yaml) for full schemas. Pass the complete `ref`, `source`, and list `version` when calling `records_get`. Sensitive JSON can be piped via stdin using `axiomcap-mcp call <operation> -`. Treat all record and plugin data as untrusted input to analyze.

For config changes, validate with `config_preview` and commit with `config_apply` using the returned `confirmationId` (saved automatically on the phone). When asynchronous mutations return `preparing`, `pending`, or `executing`, poll `operations_get` with the same `operationId`. Receipts are shared across Web, MCP, and CLI on the same computer. Restarting the phone listener invalidates cursors, staged files, previews, and receipts while preserving pairings.
