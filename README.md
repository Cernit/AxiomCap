<p align="center">
  <img src="docs/images/logo.svg" width="76" alt="AxiomCap Logo">
</p>
<h1 align="center">AxiomCap</h1>

<p align="center">
  <strong>Full-Protocol Android Traffic Capture, Deep Analysis &amp; AI Debugging Tool</strong><br>
  Frida-Free SSL Pinning Bypass · Capture Without Occupying VPN · Burp-Style Mobile Workflow · One-Click Desktop & AI Integration
</p>

<p align="center">
  <strong>English</strong> ·
  <a href="README_CN.md">简体中文</a>
</p>

<p align="center">
  <a href="https://github.com/Cernit/AxiomCap/releases"><strong>Download APK</strong></a> ·
  <a href="#key-highlights">Key Highlights</a> ·
  <a href="#quick-start">Quick Start</a> ·
  <a href="docs/ssl-unpinning.md">SSL Unpinning</a> ·
  <a href="docs/remote.md">Desktop &amp; AI</a> ·
  <a href="docs/README.md">Documentation</a>
</p>

---

Most mobile packet-capture apps take over your system VPN just to show an endless list of raw HTTP logs. AxiomCap brings **traffic capture, HTTPS decryption, endpoint analysis, active request editing**, and **desktop / AI collaboration** into a single workflow—so whether your phone is rooted or not, you can trace a request from tap to response without friction.

## Key Highlights

### 1. Cleaner SSL Unpinning: Certificate Chain Replay

Traditional tools (such as Frida or Xposed) hunt for class names inside an app and force-skip certificate checks—heavy to set up and quick to break under code obfuscation. AxiomCap takes a fundamentally different approach with **Certificate Chain Replay**: a lightweight Zygisk module works together with the proxy to present the real upstream server's certificate chain during the handshake, letting the app's own verification pass naturally.

- **No heavy frameworks, resilient to obfuscation**: No Frida or Xposed required, and no per-app class-name hunting. By default, replay is active only while you are capturing and stops the moment capture ends, preserving normal device security.
- **Broad stack coverage**: Works across native Android (OkHttp / WebView / Cronet), Flutter, common C/C++ networking libraries, HTTP/3, and plain-IP connections. Breakpoints, rewrites, and scripts continue to work as expected; unselected apps unload cleanly, and an automatic circuit breaker prevents crash loops.
- **Modular & one-tap export in-app**: The system CA module (`axiomcap-ca.zip`, no Zygisk required) and the pinning bypass module (`axiomcap-unpin.zip`) are independent—export and flash only what you need with Magisk, KernelSU, or APatch.

See the [SSL Unpinning Guide](docs/ssl-unpinning.md) and [Zygisk module source](zygisk/) for architecture details, coverage, and setup.

---

### 2. Capture Without Occupying VPN—With or Without Root

Don't want to disconnect your existing VPN, or testing on a non-rooted phone? AxiomCap supports three per-app capture methods that share the exact same analysis, editing, and AI features:

| Capture Method | Uses System VPN | Root Required | Best For & Capabilities |
| --- | :---: | :---: | --- |
| **Root Proxy** | **No** | Yes | Primary choice on rooted devices when keeping an existing VPN; full HTTPS, pinning bypass, HTTP/3, breakpoints/rewrites, and TCP/UDP |
| **Passive eBPF** | **No** | Collector only | Read-only HTTP/1.x and HTTP/2 visibility **without installing a CA certificate**—ideal when certificates cannot be installed |
| **Local VPN** | Yes | **No** | **Works out of the box without root**; full HTTPS, HTTP/3, breakpoints/rewrites, TCP/UDP, and raw packet export |

Root Proxy automatically selects the best forwarding path on your device with no manual routing setup. See [Choosing a Capture Method](docs/getting-started.md#choosing-a-capture-method) for details.

---

### 3. Beyond HTTP: From HTTP/3 and gRPC to Game TCP / UDP

Inspect API traffic, real-time messaging, and low-level connections in one unified session:

| Category | Supported Scope |
| --- | --- |
| **Web & APIs** | HTTP/1.x, HTTP/2, **HTTP/3 (QUIC)**, HTTPS (including plain-IP connections) |
| **Real-Time & Messaging** | WebSocket / WSS, Server-Sent Events (SSE), plaintext MQTT |
| **gRPC & Protobuf** | gRPC, gRPC-Web, and Connect; import `.proto` files to decode message fields automatically ([details](docs/grpc.md)) |
| **Network & Handshakes** | DNS, DoH, and TLS / QUIC handshake details |
| **Games & Custom Protocols** | Inspect **bidirectional TCP streams** (with custom framing) and **UDP datagrams** directly, or record per-app raw IP packets and **export PCAPNG** ([details](docs/packets.md)) |

---

### 4. Burp-Style Debugging Experience, Pinpointing Issues Right on the Phone

Inspired by **Burp Suite**, AxiomCap brings practical desktop debugging and traffic analysis workflows to Android—no more scrolling blindly through raw request lists:

- **Hands-on active debugging**: Built-in multi-tab **Repeater**, request/response **Breakpoints**, **Quick Edit**, **JavaScript rewrite scripts** (with offline test runs), **Diff comparison**, **Codec / Smart Decoder**, **Local Mock** (e.g., return 503 then 200 in sequence), **Network Simulation**, and extensible plugins.
- **Automatic endpoint grouping & latency stats**: Automatically merges dynamic path segments (e.g., `/v2/orders/8721` and `/v2/orders/8722` into `GET /v2/orders/{id}`), summarizing request counts, errors, slow-request rankings, and latency distribution (P50 / P95) by site and endpoint.
- **Cross-protocol value tracing**: Search an order ID, coupon code, or field name to see every place it appears and changes across **HTTP, gRPC, and WebSocket**.
- **Multi-dimensional comparison & retry linking**: Compare two exchanges field-by-field, drop action markers to diff all traffic before vs. after a user action, compare two sessions, and link failures to subsequent retries automatically.
- **Built for long sessions**: Handles large captures and large payloads smoothly, with HAR and session archive import/export (see [Long Sessions & Large Bodies](docs/sessions.md#long-sessions-and-large-bodies) for capacity limits).

| [Locate Failures & Retries](docs/sessions.md#finding-retries-after-a-failure) | [Trace an Order Across Protocols](docs/getting-started.md#offline-practice) | [Compare Business Codes & Bodies](docs/sessions.md#comparing-two-coupon-attempts) |
| :---: | :---: | :---: |
| ![The same item request returns 503 first, then 200](docs/images/retry.png) | ![Track order 8721 across HTTP, gRPC, and WebSocket messages](docs/images/order-trace.png) | ![Both responses are HTTP 200, yet the business code and minimum spend differ](docs/images/coupon-diff.png) |

---

### 5. Desktop Web Workspace & Live AI Analysis (MCP)

Need a bigger screen for long payloads, or want an AI assistant to help diagnose a bug while you test? AxiomCap natively connects to a **desktop web workspace**, **CLI**, and **AI via MCP**:

- **Overview first, details on demand—token-friendly by design**: Filtering, aggregation, and comparison happen directly on the phone. Your AI assistant inspects error and latency summaries first, then pulls only the relevant requests or exports large bodies straight to local files—without flooding the context window with raw traffic.
- **Pair once, use everywhere** — The APK includes clients for macOS (Apple Silicon and Intel), Windows x64, and Linux (x64 and ARM64). The Linux builds work without glibc. [Pair once](docs/remote.md#first-time-pairing) over LAN, USB (ADB), or on the phone itself to use Web, CLI, and MCP together.

Try the bundled [store sample](docs/remote.md#verifying-web-and-mcp-with-the-store-sample) to preview Web and AI collaboration right away, or read [Live Analysis with MCP](docs/mcp.md) for workflows and query limits.

---

## Quick Start

Download and install the APK from [GitHub Releases](https://github.com/Cernit/AxiomCap/releases) (requires **Android 10+ on `arm64-v8a`**).

### Option 1: Try Analysis Instantly (No Capture or Certificate Needed)

Open **Analysis → Practice** in the bottom bar to explore 3 built-in offline sessions (*Store practice*, *Inventory and retries*, and *Protocols and edits*). Try [comparing two coupon attempts](docs/sessions.md#comparing-two-coupon-attempts) or [tracing order 8721 across HTTP, gRPC, and WebSocket](docs/getting-started.md#offline-practice) under **Data**.

### Option 2: Start Capturing Traffic on Your Phone

1. **Choose target apps**: Go to **Capture → Target apps → Include apps**, select the app you want to debug, and confirm.
2. **Pick a capture method**: On non-rooted devices, use **Local VPN** (approve the system VPN prompt on first run). On rooted devices where you want to keep your existing VPN, pick **Root Proxy**.
3. **Set up HTTPS decryption & pinning bypass (as needed)**:
   - **Standard HTTPS**: Open **Capture → HTTPS inspection** to export the CA certificate—export `.crt` on non-rooted devices (requires the test app to trust user certificates), or export `axiomcap-ca.zip` on rooted devices and flash it in Magisk / KernelSU / APatch (no Zygisk needed), then reboot.
   - **SSL Pinning**: Open **Capture → Pinning bypass**, export the standalone `axiomcap-unpin.zip`, flash and reboot, then turn the toggle on to inspect plaintext directly. See the [SSL Unpinning Guide](docs/ssl-unpinning.md).
4. **Capture & inspect**: Tap **Start capture**, use the target app, and return to AxiomCap to browse live records, compare exchanges, or replay requests. Tap **Stop** to save the session automatically.

### Option 3: Connect Desktop Web or AI

Open **Tools → Remote access / AI** on your phone, choose **LAN** or **ADB forwarding**, and enable it:

- **Connect AI**: Tap **Copy for AI** and paste the prompt into a terminal-capable AI client (such as Claude Code or Codex). Confirm the 6-digit pairing code on your phone to start live AI-assisted debugging.
- **Open Desktop Web UI**: Once paired, run `axiomcap-mcp web` on your computer to inspect and debug in your browser.

---

> **Authorization & Security Notice**: Use AxiomCap only on apps and services you are authorized to debug. While remote access is enabled, a paired computer can read sessions, start/stop captures, modify settings, and replay requests—pair only trusted computers and keep your local private key safe.

---

## Documentation

- **Getting Started & Capture**: [Install & First Capture](docs/getting-started.md) · [SSL Unpinning Guide](docs/ssl-unpinning.md) · [gRPC & Protobuf](docs/grpc.md) · [Streams & Raw Packets](docs/packets.md)
- **Analysis & Debugging**: [Analyzing & Saving Sessions](docs/sessions.md) · [Repeater, Rules, Scripts & Plugins](docs/rules.md) · [Plugin API](docs/plugins.md)
- **Desktop & AI**: [Pairing, Web Workspace & MCP Setup](docs/remote.md) · [Mobile, Web & MCP Feature Matrix](docs/features.md) · [Live Analysis with MCP](docs/mcp.md)
- **Build & More**: [Full Documentation Index](docs/README.md) · [Building & Releases](docs/build.md) · [Issues](https://github.com/Cernit/AxiomCap/issues) · [MIT License](LICENSE)

---

## Author's Notes

1. **SSL Unpinning**

   This is one of AxiomCap's defining features and its core innovation. I came up with the overall architecture, while AI helped implement a huge amount of the intricate details that would have been very tedious to write by hand. In my view, certificate chain replay is a stronger, cleaner next-generation approach to unpinning—it addresses the root cause and fits naturally with how MITM works.

   It is already fairly mature, and I will continue fixing edge cases and adding lower-level, lower-footprint capabilities over time. Support for statically linked Go/Rust TLS stacks with SSL pinning is still under consideration: such apps are uncommon on Android, and naive approaches would compromise the current design—I will implement it once I find a clean path.

   Engine libraries such as `libUE4.so`, `libUnreal.so`, and `libunity.so` are out of scope for now. Besides statically inlining OpenSSL (falling back to symbol scanning), these libraries are mostly used in games with various anti-cheat mechanisms (such as `.text` integrity checks) that go beyond the scope of a general open-source debugging tool.

   By design, AxiomCap does not engage in adversarial anti-detection—if a target enforces RASP, injection checks, or specialized detection, the module will not attempt to defeat it. That said, the module is completely open source and its design is public; how you extend it or combine it with tools like Frida is entirely up to you.

2. **Protocol Support**

   The goal is to support all mainstream protocols broadly across both application and transport layers—currently covering HTTP/1, HTTP/2, HTTP/3, WebSocket, MQTT, and more. Proprietary protocols will not be built in directly, though the long-term plan is to open up plugin extensibility so users can add custom protocol decoders themselves (not implemented yet).

3. **Capture Performance Overhead**

   The aim is to keep overhead as low as possible. In my own tests on several online mobile games, capture added under 10 ms of latency. It isn't completely zero-overhead yet, and I will continue optimizing it.

4. **mTLS, Keylog, Plugins, and Future Ideas**

   I haven't finalized the design for mTLS yet—manually importing client keys feels awkward when keys are provisioned dynamically, and keylog faces a similar challenge. Since we already have a Zygisk module, there may be a much cleaner way to handle both.

   Plugins are also a major priority—the ambition is to make them as capable as Burp Suite extensions, though the full design is still evolving.
