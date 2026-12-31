# From Install to Your First Capture

[Home](../README.md) · [中文](getting-started_CN.md) · [Docs Index](README.md) · [SSL Unpinning](ssl-unpinning.md) · [Analyzing & Saving Sessions](sessions.md)

If you just want to try AxiomCap's analysis features right away, jump straight into the [built-in offline practice](#offline-practice). If you already have a HAR or `.axcap` file, you can [import a session](sessions.md#import-and-export) directly. Before capturing live traffic, make sure you are authorized to debug the target app.

## Install and Verify

1. Confirm your device runs **Android 10 (API 29) or higher** on **arm64-v8a**. With ADB, you can check via `adb shell getprop ro.product.cpu.abilist`. For `x86_64` emulators, build a [debug APK from source](build.md#build-a-debug-apk).
2. Open [GitHub Releases](https://github.com/Cernit/AxiomCap/releases), pick a version, expand **Assets**, and download both `AxiomCap-<tag>-arm64-v8a.apk` and `SHA256SUMS.txt` from the same release. Releases marked **Pre-release** are early previews.
3. Put both files in the same directory with their original filenames and verify the SHA-256 checksum:
   - **Linux**: `sha256sum -c SHA256SUMS.txt` (verify the APK line reports `OK`)
   - **macOS**: `shasum -a 256 -c SHA256SUMS.txt` (verify the APK line reports `OK`)
   - **Windows PowerShell**: `Get-FileHash .\AxiomCap-*-arm64-v8a.apk -Algorithm SHA256` and compare against the first column of `SHA256SUMS.txt` (case-insensitive)
4. Install the APK on your phone. AxiomCap opens to the **Capture** tab; trying offline practice or importing sessions does not require VPN or Root permissions.
5. **App language**: AxiomCap follows the system language by default (Simplified Chinese on Chinese locales, English elsewhere). You can also switch between **Follow system**, **简体中文**, and **English** under **More (⋮) → Language** (or in Android 13+ system **App languages** settings).

The mobile app works completely standalone. When you want the desktop Web UI or AI (MCP), the APK already bundles macOS, Windows, and Linux desktop binaries and the AI skill—see [Downloading the Desktop Binary from Your Phone](remote.md#downloading-the-desktop-binary-from-your-phone). [NetLab](../netlab/README.md) is a standalone test client only needed if you want to reproduce its test scenarios.

## Offline Practice

Tap **Analysis** in the bottom bar, then tap **Practice** in the top right. The default **Store practice** session contains 6 sites, 20 grouped endpoints, 32 records, 5 stream messages, and 12 action markers. Try tracing an order from creation through payment:

1. Under **Endpoints**, search for `orders`, open `GET /v2/orders/{id}`, and tap the 3 records. The first two query order `8721` and the last queries `8722`—dynamic path grouping merges different IDs into one endpoint profile automatically.
2. Tap **Compare** in the top right and verify both A and B are `/v2/orders/8721`. Under **Response body**, you can immediately see `state` change from `created` to `paid`.
3. Switch to **Data**, open `orderId`, and select `8721`. Five occurrences with the same field name span **HTTP, gRPC, and WebSocket**; turning off **Same field name only** also includes the two occurrences inside URL paths.

Tap **Tasks** to step through 8 guided scenarios with hints and answers, or tap the session title at the top to switch to **Inventory and retries** or **Protocols and edits**. Tapping **Exit** clears temporary practice markers, notes, and filter presets and returns to your active workspace session.

## Choosing a Capture Method

AxiomCap provides three capture backends—supporting both **VPN-free** and **root-free** workflows—all sharing the same protocol decoders, analysis engine, rules, and AI interface:

| Capture Method | Uses System VPN | Root Required | Key Characteristics & Use Cases |
| --- | :---: | :---: | --- |
| **Root Proxy** | **No** | Yes | **Primary VPN-free mode.** Keeps your existing system VPN intact. Independently probes IPv4 and IPv6 forwarding (TCP tries `REDIRECT → kernel TPROXY → TUN`; UDP/QUIC prefers bidirectional-verified kernel `TPROXY` with `TUN` fallback). Actual latency overhead depends on device, network, and traffic. Full support for HTTPS, SSL Unpinning, HTTP/3, breakpoints, rewrites, scripts, TCP/UDP streams, and single-app raw packets (raw packets require both IP families on `TUN`). |
| **Passive eBPF** | **No** | Collector only | **No VPN and no CA certificate required.** Uses eCapture kernel uprobes to passively read HTTP/1.x and HTTP/2 messages (in manual subscription mode, AxiomCap itself does not request Root). Does not support breakpoints, live rewrites, HTTP/3, or raw packets. |
| **Local VPN** | Yes | **No** | **Ready to use without Root.** Requests system VPN authorization (replaces any active system VPN). Full per-app capture for HTTP/1/2/3, HTTPS, breakpoints, rewrites, scripts, TCP byte streams, UDP datagrams, and single-app PCAPNG raw packets. IPv6 adapts automatically to the active network. |

Search for **Compare capture methods** under **⋮ → Find a feature** inside the app to view live probe results for each backend and dual-stack Root forwarding on your device. After capturing, open **Analysis → Analysis tools → Capture diagnostics** to verify TCP connections and bidirectional UDP datagrams.

## First Capture

When you tap **Start capture**, if the selected method lacks VPN permission or optional permissions haven't been reviewed on first launch, AxiomCap shows the **Capture permissions** sheet. You can also adjust these anytime under **Capture → More settings**.

- **Local VPN** is required only when using the Local VPN method. Tap **Local VPN permission** / **Authorize local VPN** and confirm the system prompt. After granting permission, return to the sheet and tap Start again to begin capturing.
- **Capture notification** lets you check capture status, drop markers, or stop capturing from the notification shade. Even if disabled, you can always stop capture inside the app.
- **Floating controls** — Tap **Authorize**, pick AxiomCap in the system list, and allow drawing over other apps. Whether floating controls appear during capture is controlled by **Capture → More settings → Floating controls** (enabled by default; turning it off skips this prompt on start).

Notifications and floating controls are optional. Tap **Skip and start** if you prefer not to grant optional permissions; AxiomCap will not keep prompting for them on subsequent launches.

### Path A: Using Root Proxy (No VPN)

1. Go to **Capture → Target apps → Include apps**, select the app you want to debug, and tap **Confirm**.
2. Go to **Capture → Capture method** and select **Root proxy**. AxiomCap automatically probes IPv4/IPv6 TCP and UDP forwarding without disconnecting your active system VPN.
3. Tap **Start capture**, switch to the target app to trigger traffic, then return to AxiomCap to view live records, latencies, and analytics. Tap **Stop** to save the session automatically.

### Path B: Using Local VPN (No Root)

1. Go to **Capture → Target apps → Include apps**, select only your test app, and tap **Confirm**. **First launch may default to "All apps"**—verify the app name and package name on the home screen before starting.
2. Go to **Capture → Capture method** and select **Local VPN**, then tap **Start capture** and approve the system VPN dialog on first run. With notifications enabled, you can add action markers or stop capture straight from the notification shade.
3. Switch to the target app to generate traffic, then return to AxiomCap to inspect details, latencies, endpoint profiles, or diffs. Tap **Stop** to save. To align UI actions with network requests, try [action markers](sessions.md#endpoints-cross-protocol-tracing-and-action-markers).

| Browsing grouped endpoints in Analysis during practice | Checking scope and capture settings before starting |
| :---: | :---: |
| <img src="images/practice.png" width="280" alt="Grouped endpoints list in Store practice"> | <img src="images/capture.png" width="280" alt="Capture home targeting NetLab with Local VPN"> |

**Want to reproduce a failure and retry locally?** Start the local echo server per the [NetLab guide](../netlab/README.md#使用本地回显服务), select only `dev.netlab` in AxiomCap, start capture, and run the **Store · Inventory & Retries** batch in NetLab. You will see four item requests: the middle two return 503 then 200, and `items[0].stock` drops from 12 to 9 between the first and last response.

## HTTPS Inspection and Pinning Bypass

Without a certificate installed, Local VPN and Root Proxy still record encrypted connections and handshake metadata. To inspect plaintext HTTPS and HTTP/3 payloads, check these settings under **Capture → HTTPS inspection**:

- **Certificate installation**:
  - **Non-rooted devices**: Tap **Export CA certificate** to save `axiomcap-ca.crt`, install it as a user CA in Android settings, and ensure your debug target trusts user certificates.
  - **Rooted devices (recommended)**: Tap **Export system CA module** to save `axiomcap-ca.zip`, flash it in Magisk / KernelSU / APatch, and reboot. This shell-only module mounts `AxiomCapCa` into the system trust store and **does not depend on Zygisk**.
- **Bypassing SSL Pinning**: If the target enforces certificate pinning or Certificate Transparency (CT) checks, go to **Capture → Pinning bypass**, export the standalone `axiomcap-unpin.zip` (Zygisk certificate chain replay module), flash it, and reboot—no Frida or Xposed needed. See the **[SSL Unpinning Guide](ssl-unpinning.md)** for full details.
- **Scope & timing**: Confirm **HTTPS inspection** is not set to pass everything through and that the target host isn't in the passthrough list. Plain-IP and no-SNI TLS are supported. After changing certificate state, restart capture and let the target open fresh connections—previously recorded ciphertext cannot be decrypted retroactively.

## Protocol Support

AxiomCap decodes application-layer and transport-layer protocols together in the same session, with cross-protocol field tracing and analysis:

| Protocol Category | What You Can Inspect |
| --- | --- |
| **HTTP/1.x, HTTP/2, HTTP/3** | Full requests, responses, staged timings, and rewritten versions. Plaintext HTTP and h2c need no certificate; HTTP/3 (QUIC v1 / v2) requires UDP forwarding for the relevant IP family plus HTTPS inspection (not supported in Passive eBPF). |
| **WebSocket, MQTT, SSE** | WebSocket / WSS frames after HTTP/1.1 upgrade, plaintext MQTT messages, and SSE event streams (WebSocket and MQTT messages are read-only). |
| **gRPC, gRPC-Web, Connect, Protobuf** | [Per-frame inspection, compressed frame decompression, gRPC status explanations, and trailers](grpc.md); import `.proto` schemas to decode full field trees. |
| **DNS, DoH, TLS, QUIC** | DNS queries/responses (TCP / UDP), DoH (when the underlying HTTP traffic is readable), and TLS / QUIC handshake details. |
| **Games & Custom Protocols** | Inspect **[bidirectional TCP byte streams](packets.md)** (with protocol hints and custom framing) and **boundary-preserving UDP datagrams** without enabling raw packets; optionally record per-app raw IP packets and export **PCAPNG**. Encrypted traffic remains ciphertext. |

## Troubleshooting

| Symptom | What to Check First |
| --- | --- |
| Record list stays empty | Verify the selected target app and package name, and make sure capture/list aren't paused and no leftover filters are active. Trigger a new connection in the app (existing long-lived connections under Root Proxy may need to reconnect), then inspect **Analysis → Analysis tools → Capture diagnostics**. |
| HTTPS shows connections without payloads | Verify **HTTPS inspection** is ready and not set to passthrough-all. If the app uses SSL Pinning, install and enable `axiomcap-unpin.zip` per the [SSL Unpinning Guide](ssl-unpinning.md), then restart the target app. |
| Cannot reach a LAN test server | Check the server's listening address and port. On Android 17+, check local network permissions for both AxiomCap and the test app—see the [NetLab troubleshooting steps](../netlab/README.md#使用本地回显服务). |
| HTTP appears, but raw packets are missing | Raw packet recording is off by default. Viewing bidirectional connection streams does not require raw packets; for PCAPNG, [enable raw packet recording](packets.md#recording-raw-ip-packets) before starting capture (single exclusive-UID app only; Root mode requires both IPv4 and IPv6 on TUN). |
| Records appear, but bodies are truncated | Check storage warnings and the per-side body limit. See [Long Sessions & Large Bodies](sessions.md#long-sessions-and-large-bodies) for how previews, paged reads, and archive quotas work. |
| A new session still triggers old rewrites | Breakpoints and rewrite rules persist across sessions. Check breakpoints and **My rewrites** under **Rules**; see [Execution Order](rules.md#execution-order). |
