# 离线样例与测试数据

| 目录 | 用途 |
| --- | --- |
| [http/](http/) | 单次 HTTP 请求与响应，供协议解析测试和「工具 → 导入记录」使用。 |
| [sessions/](sessions/) | 「分析 → 练习」内置的两份 AxiomCap 会话和一份 HAR 会话，也用于导入、导出与分析测试。 |
| [core/](core/) | Android 和 Go 测试共用的查询、读取和分析样例。 |
| [netlab_pin/](netlab_pin/README.md) | NetLab 本地证书固定测试使用的公开测试材料。 |

## 单条报文

- [items.http](http/items.http) 是一份 HTTP/1.1 示例，响应是空数组。用 [items-before.http](http/items-before.http) 和 [items-after.http](http/items-after.http) 可以[对比库存变化](../../docs/sessions_CN.md#用两份-http-明文对比)。
- [grpc-web-h2.http](http/grpc-web-h2.http) 展示 HTTP 200 与 gRPC 状态 7 同时出现的情况。[events-h3.http](http/events-h3.http) 包含两条 SSE 事件。
- [netlab-protobuf.http](http/netlab-protobuf.http) 和 [netlab-grpc-web.http](http/netlab-grpc-web.http) 配合 [inventory.proto](../../netlab/inventory.proto) 使用。前者含二进制正文，复制时请保留原始字节。详见 [gRPC 和 Protobuf](../../docs/grpc_CN.md)。

## 内置会话

三份[练习样例](../../docs/README_CN.md#示例文件)由 [Android 构建脚本](../../app/build.gradle.kts) 复制到 APK 的 `assets/samples/`。[练习入口](../../app/src/main/java/dev/axiomcap/PracticeSessions.kt)按文件名加载样例，[引擎](../../engine/recording.go)也用原文件名识别旧版本的练习会话。
