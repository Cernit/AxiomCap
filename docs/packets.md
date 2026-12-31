# Inspecting Connection Streams and Recording Raw Packets

[Home](../README.md) · [中文](packets_CN.md) · [Docs Index](README.md) · [Capture Methods](getting-started.md#choosing-a-capture-method) · [Recording IP Packets](#recording-raw-ip-packets) · [TCP Framing](#protocol-hints-and-tcp-framing) · [Exporting PCAPNG](#storage-and-export)

## Starting from a Connection

Start a capture using **Local VPN** or **Root proxy**. Even with raw packet recording turned off, record details in both live and saved sessions provide **View both directions** (for parsed HTTP and similar requests, find it under **Overview**). Multiple requests on the same connection share one stream archive, while concurrent connections to the same endpoint are stored separately. Passive eBPF, standalone replays, and legacy sessions do not backfill this data.

- **TCP byte streams** list chunks by app-side read/write time. Tap **Upstream** or **Downstream** to view a continuous stream in that direction, jump to a byte offset, apply length-prefixed framing, or save the full direction (up to 64 KiB per page). Chunk boundaries reflect socket I/O timing and may contain multiple application messages or part of a single message. Stream inspection also works when Root Proxy uses `REDIRECT`.
- **UDP datagrams** preserve direction, timestamp, length, and payload per datagram (including zero-length datagrams). Tap any row for the full datagram and step through with **Previous** / **Next**.
- Upstream is data read from the app by the proxy; downstream is data successfully written back to the app—both observed on the app side prior to protocol decoding. Inspect Hex / ASCII and UTF-8, select byte ranges, save bytes, run codecs, or attempt Protobuf decoding. Encrypted payloads such as TLS, QUIC, and Telegram remain ciphertext.
- Stream content shares the session storage budget and is not constrained by the per-side HTTP body limit. It flushes roughly once per second. Nothing is written while paused, and resuming records a discontinuity marker. Queue overflow, write errors, or budget exhaustion report missed entries—check session warnings. TCP framing stops at discontinuities, and directions with gaps support range export only.
- Local VPN enables IPv6 when the underlying network has a default IPv6 route and usable IPv6 address, and updates interfaces automatically on network changes while keeping the same session (existing sockets may still reset during network transitions).
- Requests canceled while waiting for an upstream response appear as **Request canceled** rather than send failures. The server may still have received the request—verify state before retrying.

## Recording Raw IP Packets

1. On your phone, pick a single authorized test app and select **Local VPN** or **Root proxy**. Raw packet recording requires an app with an exclusive Android UID—shared UIDs, All apps, exclusion lists, multi-app selection, and Passive eBPF are unsupported. Root mode verifies at start that both IPv4 and IPv6 TCP/UDP can route through TUN; if not, startup aborts (you can still turn off raw packets and capture normally).
2. Enable **More settings → Record raw TCP / UDP packets**. Primarily intended for game traffic analysis, this option can generate large volumes of data. It applies to the next capture started from either the phone or remote control; changing targets or capture method clears it.
3. **Server-first TCP port** is collapsed and optional—leave it blank if unsure. Some protocols wait for the server to send a welcome banner, version packet, or random challenge before the client speaks; only in that case should you expand this field and enter the server's TCP port to reduce first-packet wait time. Collapsing preserves the entered value; clear the field to disable it. Port 53 is reserved for DNS. Standard protocol detection still applies when HTTPS inspection, active rules/scripts, network simulation, or related traffic plugins are enabled.
4. Start capture, run the target scenario in the test app, and tap **Raw packets** in the live list (or open the session from **History** and tap **Raw packets**). Fully written packets publish roughly once per second; after stopping capture, wait for writing to finish before exporting.
5. Flows are sorted by packet count. Search by IP, port, or protocol hint, or tap **Search packets** from a normal record detail view to look up flows matching the peer address. Open a flow for its bidirectional timeline, tap **Jump** to go to a packet index, or pick a second under **Statistics → Packet rate**. Regular records and raw packets are counted independently.

If your test server runs on the local network on Android 17+, tap **Access local test servers → Authorize on demand** beneath the packet recording toggle only when needed (target apps subject to the same restriction must also be granted permission separately). When an emulator reaches a host echo server without this permission, you may see upstream packets only followed by timeouts. See [Android 17 local network behavior changes](https://developer.android.com/about/versions/17/behavior-changes-17).

## Starting from `axiomcap-mcp`

Starting in `axiomcap-mcp 2.6.0`, a paired computer can control one-shot packet recording options directly. Call `capabilities` first and verify `packetRecording=true`. The phone's saved backend must be Local VPN or Root Proxy targeting a single exclusive-UID test app (Root TUN routing is verified on start). With remote standby and notifications enabled on the phone (see [Remote Access](remote.md#configure-mcp-once)), the phone workspace does not need to stay open.

```sh
axiomcap-mcp call capabilities
axiomcap-mcp call capture_preflight '{"packets":true}'
axiomcap-mcp call capture_start '{"packets":true}'
axiomcap-mcp call capture_status
```

MCP tools and the CLI accept the same JSON parameters. Preflight is read-only and returns the planned `packets` flag and optional `serverFirstPort`. Verify `ready`, `backend`, and `packageName`, then call `capture_start` with the same options.

| Preflight & Start Parameters | Effective Setting for This Capture |
| --- | --- |
| `{}` | Keeps the one-shot toggle and port configured on the phone |
| `{"packets":false}` | Disables raw packet recording and ignores any phone-side port |
| `{"packets":true}` | Enables raw packet recording with no server-first port |
| `{"packets":true,"serverFirstPort":9000}` | Enables recording with server-first TCP port `9000` |

`serverFirstPort` is valid only when `packets=true` and must be an integer `1–65535` excluding reserved port `53`. Preflight and failed starts preserve the phone's selection; the first successful capture start clears one-shot options (even when explicitly disabled), leaving saved settings and revision unchanged.

Check `status` in the start receipt or call `capture_status` to confirm active settings. `packetFlows`, `packetCount`, and `packetMissed` report flow count, recorded packets, and local drops (updated roughly every second). Inspect `packetIssue` if storage fails or hits capacity.

After stopping capture, locate the session in `sessions_list` using `status.sessionId` from the start receipt. `historyStatus=closing` means writing is still finishing; once `closed`, read final `packetFlows`, `packetCount`, and `packetMissed` (`historyCount` may be zero). Raw bytes and PCAPNG files stay on the phone.

## Reading Captured Data

- **Observation point**: The app-side TUN interface in Local VPN or Root mode. Upstream packets are IP packets read from the app; downstream packets are IP packets written back to the app. Upstream proxy connections, physical-layer retransmissions, and radio conditions require separate measurement. Even when a rule blocks an upstream request, packets the app attempted to send may appear here.
- **Packet length & flows**: Lengths include IP and transport headers; TCP SYN/ACK/FIN packets are included in counts. Upstream and downstream merge by 5-tuple, while new TCP handshakes separate reused ports. UDP packets with the same 5-tuple merge within a session. IP fragments are grouped separately by address and protocol without guessing ports or application boundaries.
- **Timestamps**: Recorded using device clock with microsecond precision. Inter-arrival delta measures time between adjacent saved packets in a flow across both directions. Packet rate aggregates per wall-clock second (first/last buckets may be partial; selecting a historical bucket uses that page's first packet as cutoff; peak is computed across the full flow).
- **Local drops**: Categorized into queue full, storage limit/write failure, flow limit exceeded, and invalid packets. Paused intervals do not record packets and do not count as drops; resuming inserts a discontinuity marker excluded from interval stats. Large gaps, missing responses, or sequence jumps alone cannot prove network packet loss—compare client and server sequence numbers together.
- **Single-packet details**: Toggle between transport payload and full IP packet, view Hex / ASCII and UTF-8, or tap **Range** (decimal start offset and length) to **Save bytes**, send to **Codec**, or decode with **Protobuf** (including [imported schemas](grpc.md) and manual type selection).

## Protocol Hints and TCP Framing

UDP tags are structural heuristics inferred from packet layout. The flow list shows the first matched hint, while single-packet detail re-evaluates the selected packet. Custom wrapping, compression, or encryption may prevent recognition; raw bytes remain inspectable, and ciphertext is never auto-decrypted.

| Candidate Protocol | Inspected Fields |
| --- | --- |
| [KCP](https://github.com/skywind3000/kcp/blob/master/ikcp.c) | Standard little-endian segment header, segment count, first command, conversation ID, sequence, UNA, fragment, window, and length |
| [ENet](https://github.com/lsalzman/enet/blob/master/include/enet/protocol.h) | Uncompressed default-checksum command boundaries, command count, first command, channel, and reliable sequence |
| [RakNet](https://github.com/facebookarchive/RakNet/blob/master/Source/RakPeer.cpp) | Offline-magic Ping, Pong, and connection handshake messages |
| [RTP & RTCP](https://www.rfc-editor.org/rfc/rfc3550) | RTP payload type, sequence, timestamp, SSRC, and first RTCP block type/length (standalone RTP flows require sequential packets matching direction, SSRC, and type) |
| [STUN](https://www.rfc-editor.org/rfc/rfc8489) & [TURN](https://www.rfc-editor.org/rfc/rfc8656) | Control message class/method, attribute lengths, and ChannelData channel/length |

For length-prefixed custom TCP protocols, pick a packet starting at a full message header and tap **TCP framing**. For example, given `00 03 61 62 63 00 02 64 65`, choose a 2-byte big-endian length field, `0` extra bytes before/after, and turn off "Length includes header" to split into `abc` and `de`.

Length fields support 1, 2, or 4 bytes in big-endian or little-endian order with headers up to 256 bytes. Reassembly follows one direction from the selected packet, deduplicating retransmits and trimming overlaps, and stops on gaps, discontinuities, or out-of-order segments to avoid corrupt framing. Each pass scans up to 8 MiB and renders up to 32 frames totaling 256 KiB; continue from a later packet to frame further.

## Storage and Export

- Connection streams and raw packets live inside the app-private session directory (excluded from system backups). The stream queue starts at 32 chunks (~2 MiB) and expands on bursts up to 256 chunks (~16 MiB), reusing expanded chunks within the session and releasing them on close. Raw packets use a fixed 32-chunk ring. Full queues drop recording and increment missed counters while forwarding continues unaffected. Increasing the session storage limit does not raise queue chunk counts.
- The writer thread flushes in batches, writing a stream index every 128 read/write chunks or datagrams and a packet index every 256 raw packets. Timelines show up to 64 items per page.
- Each session indexes up to 150,000 stream connections and 4,096 raw-packet flows, sharing the session budget with regular records (4 MiB reserved for regular records). Enabling raw packets increases disk usage; hitting the budget halts recording while forwarding continues. On unexpected termination, the last cleanly published index remains readable. Deleting a session removes its private streams and raw packets.
- Tap **PCAPNG** at the top right of the flow list to export all saved packets in the session (ignoring search filters), or tap **PCAPNG** inside a flow timeline to export only that flow. Exports use [PCAPNG](https://datatracker.ietf.org/doc/draft-ietf-opsawg-pcapng/) with [LINKTYPE_RAW](https://www.iana.org/assignments/pcap) storing app-side TUN IPv4/IPv6 packets with direction and timestamps—inspectable in Wireshark or `tcpdump -nn -r file.pcapng`.
- Streams and raw packets may contain sensitive data. PCAPNG and binary saves are chosen explicitly by the user via Android's document picker; standard session exports, remote read APIs, and automatic plugin callbacks exclude these extra archives.

## Measuring Recording Latency Impact

When benchmarking games, alternate between direct connections, normal capture, and capture with raw packets on the same device, scene, and network. Measure cold-start time-to-first-byte, steady-state P50/P95/P99 latency, client/server sequence numbers, local drops, disk growth, and frame times. Verify direction and payloads against sequenced echo packets on an internal test server before running long sessions, backgrounding, or reconnect tests.

Developers can also run the [packet recording benchmarks](build.md#packet-recording-benchmarks).
