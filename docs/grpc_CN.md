# 查看 gRPC 和 Protobuf

[首页](../README_CN.md) · [English](grpc.md) · [文档目录](README_CN.md) · [协议支持](getting-started_CN.md#协议支持) · [NetLab 样本](../netlab/README.md#protobuf-样本)

在请求和响应里逐条查看 gRPC、gRPC-Web 和 Connect 消息。预览支持 gzip、deflate、gRPC-Web 二进制与 Base64 文本，以及 Connect 流式封装。每侧最多预览前 32 帧，包含结束帧。展开消息后可查看 Protobuf 字段树、枚举、数组和映射。gRPC 响应还会显示状态释义、解码后的错误消息和尾部字段。

## 离线体验

1. 将 [inventory.proto](../netlab/inventory.proto) 和 [gRPC-Web 离线样例](../tools/fixtures/http/netlab-grpc-web.http) 原样复制到手机。在 **工具 → 导入记录 → 导入单条 HTTP 报文** 选择 HTTPS，打开样例。导入不会发起网络请求。
2. 在 **响应 → RPC 消息** 展开第二条消息。未导入类型时，数字代表字段编号，字节串同时保留编码值。点开标有「推测」的 `#7` 可查看可能的嵌套结构。打包数组或任意二进制也可能符合这种编码，需用类型定义确认。
3. 点 **类型库**，或打开 **工具 → Protobuf 类型库**，导入 `inventory.proto` 后返回。引擎按 `/包名.服务名/方法名` 匹配方法，分别使用请求和响应类型。样例中的 `/netlab.v1.Inventory/Watch` 返回服务端流，两条消息的 `stock` 分别是 12 和 9。展开 `store` 可见 `city` 为「杭州」。HTTP 状态为 200，尾部的 gRPC 状态为 7，错误消息为 `permission denied`。
4. 对于普通 Protobuf 正文或未匹配的方法，点 **选类型** 搜索完整消息名，例如 `netlab.v1.Item`。可切换字段树和 JSON，或在正文下方点 **十六进制** 检查原始报文。切换类型只影响查看，不改动抓包、导出或重放内容。

## 导入类型定义

每次导入并启用一组定义。可同时选择主文件和所有依赖的 UTF-8 `.proto` 文件（最多 32 个，合计 512 KiB），Google 标准类型可直接引用。文件选择器只提供文件名，依赖重名时请在电脑上生成包含依赖的 `.protoset`（单个文件不超过 2 MiB）。例如在仓库根目录执行以下命令。

```sh
protoc -I netlab --include_imports --descriptor_set_out=inventory.protoset netlab/inventory.proto
```

类型库仅在本机保存编译后的描述符，最多 16 组、合计 8 MiB。一次启用一组，可停用、切换或移除。消息树按需解析，每条最多 256 个节点、8 层嵌套，长值会缩略。未知字段按编号保留在树中。JSON 只包含已知字段，树超限、包含 `Any` 或无法生成完整 JSON 时仅展示字段树。解码失败仍可查看原始字节。
