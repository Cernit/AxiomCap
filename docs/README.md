# AxiomCap Documentation

[Home](../README.md) · [中文](README_CN.md) · [Download APK](https://github.com/Cernit/AxiomCap/releases) · [SSL Unpinning](ssl-unpinning.md) · [Desktop & AI](remote.md) · [Build & Release](build.md)

## Core Features & Mobile Usage

| What You Want to Do | Guide |
| --- | --- |
| First time opening AxiomCap | [Install & Verify](getting-started.md#install-and-verify) · [Try Built-In Practice](getting-started.md#offline-practice) · [First Capture](getting-started.md#first-capture) |
| Capture without VPN / pick a backend | [Three Capture Methods (Root Proxy · Passive eBPF · Local VPN)](getting-started.md#choosing-a-capture-method) |
| Decrypt HTTPS & bypass SSL Pinning | [SSL Unpinning (Certificate Replay) Guide](ssl-unpinning.md) · [HTTPS Inspection Requirements](getting-started.md#https-inspection-and-pinning-bypass) · [Troubleshooting](getting-started.md#troubleshooting) |
| Full-stack protocols, RPC & game traffic | [Protocol Support Overview](getting-started.md#protocol-support) · [gRPC & Protobuf](grpc.md) · [TCP Streams, UDP Datagrams & PCAPNG](packets.md) |
| Deep session analysis & long sessions | [Endpoints, Value Tracing & Diffs](sessions.md) · [Finding Retries After a Failure](sessions.md#finding-retries-after-a-failure) · [Long Sessions & Large Bodies](sessions.md#long-sessions-and-large-bodies) · [HAR & JSON Import/Export](sessions.md#import-and-export) |
| Burp-style active debugging, rewrites & plugins | [Repeater & Breakpoints](rules.md) · [Quick Edit & JS Scripts](rules.md#quick-edit) · [Local Mock & Network Simulation](rules.md#plugins) |

## Desktop & AI Integration

Open **Tools → Remote access / AI** on your phone and choose [Trusted LAN or ADB Forwarding](remote.md), or tap **Copy for AI** to download, verify, and configure automatically. After pairing once, **AI (MCP), Web Workspace, and CLI** all share the same trust relationship.

- **[Mobile, Web & MCP Feature Matrix](features.md)** — Look up the web entry point, MCP tool, or phone-only requirement for every mobile feature.
- **[Analyzing Large Captures via MCP](mcp.md#analyzing-large-captures-with-mcp)** — Aggregate latencies and failures on the phone first, then fetch representative samples on demand. Includes pagination and payload limits.
- **Desktop Web & Pairing** — [Connection Modes & Pairing](remote.md) · [Web Workspace](remote.md#web-workspace) · [Switching Phones & Reconnecting](remote.md#switching-phones-and-reconnecting) · [Verifying with the Store Sample](remote.md#verifying-web-and-mcp-with-the-store-sample).
- **CLI & MCP** — [Setup & Updates](../tools/axiomcap-mcp/skills/axiomcap/references/setup.md) · [Configure MCP Once](remote.md#configure-mcp-once) · [Live Analysis with MCP](mcp.md) · [AI Skill Reference](../tools/axiomcap-mcp/skills/axiomcap/SKILL.md).

## Sample Files

Three offline practice sessions are bundled in the APK—open **Analysis → Practice** to try them without capturing traffic. To inspect the same datasets in phone History, Web Workspace, or MCP, download the raw files below and import them via **History → Import** (temporary practice data stays local to the phone). See [Offline Fixtures & Test Data](../tools/fixtures/README.md) for more single-exchange samples.

| File | Expected Verification Results |
| --- | --- |
| [Store practice](../tools/fixtures/sessions/shop-actions.axcap) | 6 sites, 20 grouped endpoints, 32 records. Three queries cover two orders; order `8721` transitions from `created` to `paid` and can be traced across HTTP, gRPC, and WebSocket. |
| [Inventory and retries](../tools/fixtures/sessions/shop.har) | 1 HTTP 503 among 6 records; the next request to the same target returns 200 (656 ms faster). |
| [Protocols and edits](../tools/fixtures/sessions/netlab.axcap) | `/updates` contains one subscription message and one inventory push. |
| [gRPC-Web sample](../tools/fixtures/http/netlab-grpc-web.http) & [schema](../netlab/inventory.proto) | HTTP 200 with gRPC status 7. Follow [Offline Walkthrough](grpc.md#offline-walkthrough) to inspect both inventory frames. |

## Development, Contracts & Building

- **Build & Test**: [Building, Testing & Releases](build.md) · [NetLab & Local Echo Server](../netlab/README.md) · [Plugin API & Runnable Examples](plugins.md)
- **Zygisk Module**: [SSL Unpinning Guide](ssl-unpinning.md) · [`zygisk/` Source](../zygisk/)
- **Remote API Contract**: [OpenAPI 3.1 Spec](design/remote-v1.yaml) · [Analysis Tool Examples](design/remote-v1-tools.json) · [Mutation Examples](design/remote-v1-mutations.json)
- **[Test Suites](../tools/tests/README.md)**: [Web Regression](../tools/tests/web/remote_web.test.mjs) · [Contract Validator](../tools/tests/contract/check_contract.py) · [Isolated Device Tests](../tools/tests/device/README.md) · [Cross-Platform Integration Tests](../tools/tests/integration/README.md)
