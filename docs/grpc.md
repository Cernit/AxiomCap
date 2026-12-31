# Inspecting gRPC and Protobuf

[Home](../README.md) · [中文](grpc_CN.md) · [Docs Index](README.md) · [Protocol Support](getting-started.md#protocol-support) · [NetLab Samples](../netlab/README.md#protobuf-样本)

Inspect gRPC, gRPC-Web, and Connect messages frame by frame in both requests and responses. Previews support gzip, deflate, binary and Base64-text gRPC-Web, and Connect streaming envelopes, displaying up to the first 32 frames per side (including end frames). Expand any message to browse the Protobuf field tree, enums, repeated fields, and maps. gRPC responses also decode status descriptions, error messages, and trailers.

## Offline Walkthrough

1. Copy [inventory.proto](../netlab/inventory.proto) and the [offline gRPC-Web fixture](../tools/fixtures/http/netlab-grpc-web.http) verbatim to your phone. Open **Tools → Import records → Import a single HTTP exchange**, choose **HTTPS**, and open the fixture. Importing sends no network requests.
2. Under **Response → RPC messages**, expand the second message. Without a loaded schema, numeric field tags are shown alongside raw encodings for byte strings. Tap `#7` (marked *inferred*) to inspect a likely nested message—since packed arrays or arbitrary binary data can match the same wire format, load a schema to confirm.
3. Tap **Protobuf types** (or open **Tools → Protobuf types**), import `inventory.proto`, and go back. The engine matches methods by `/package.Service/Method` and applies the request and response types automatically. In this fixture, `/netlab.v1.Inventory/Watch` returns a server stream whose two messages report `stock` values `12` and `9`; expanding `store` shows `city` is `杭州`. The HTTP status is 200, while the trailing gRPC status is `7` (`permission denied`).
4. For plain Protobuf bodies or unmatched methods, tap **Choose type** and search by full message name (such as `netlab.v1.Item`). Toggle between the field tree and JSON, or tap **Hex** beneath the body to inspect raw bytes. Switching types affects only display—it never alters captured, exported, or replayed data.

## Importing Schemas

Each import creates and activates one schema bundle. You can select the primary `.proto` file together with all imported UTF-8 `.proto` dependencies (up to 32 files, 512 KiB total); standard Google well-known types can be referenced directly. Because Android's file picker exposes only filenames, if multiple dependencies share a filename, compile a self-contained `.protoset` on your computer (up to 2 MiB per file). For example, from the repository root:

```sh
protoc -I netlab --include_imports --descriptor_set_out=inventory.protoset netlab/inventory.proto
```

AxiomCap stores only compiled descriptors locally—up to 16 bundles totaling 8 MiB. One bundle is active at a time and can be disabled, switched, or removed. Message trees decode on demand up to 256 nodes and 8 nesting levels per message, abbreviating very long values. Unknown fields stay in the tree by field number. JSON view includes only known fields and falls back to the field tree if limits are exceeded, `Any` is present, or complete JSON cannot be produced. Raw bytes remain viewable even if decoding fails.
