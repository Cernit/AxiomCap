# NetLab 抓包测试 App

NetLab 是独立的 Android 8.0+ 测试客户端，包名为 `dev.netlab`。点按发送才会产生流量。可以先用公共目标发一条明文请求，也可以用本地服务跑 **10 组、53 项** 可重复的测试。

## 安装与抓包

使用 JDK 21 和 Android SDK 37，在仓库根目录运行以下命令。SDK 组件版本见[构建环境](../docs/build.md#准备环境)。

```sh
./gradlew :netlab:assembleDebug
adb install -r netlab/build/outputs/apk/debug/netlab-debug.apk
```

1. 在 AxiomCap 的「抓包 → 目标应用」选择 NetLab，点「确认选择」和「开始抓包」。Android 17 及以上访问电脑前，在两款应用中分别授予局域网权限。
2. 在 NetLab 的「请求库」点「HTTP 明文」，或点「Protobuf → Protobuf · HTTP 明文」检查二进制请求。要拿到配对的 Protobuf 响应，先[启动本地回显服务](#使用本地回显服务)。真机选择「目标 → 局域网」，填终端打印的电脑 IP 并保存。Android Emulator 选择「目标 → 模拟器」。
3. 点组名查看请求、路径和验证提示，点单条发送，长按可先编辑。组名右侧可直接发送整组。搜索支持方法、协议、路径和提示中的关键词。收起键盘后可「发送匹配项」。批量操作按列表顺序执行，底部可随时停止。
4. 需要在两款应用间切换时，先勾选「等待断点」。HTTP 超时从 12 秒延长到 135 秒，给请求和响应断点各留出 60 秒。切换目标后恢复默认值。「验收」的四条预设始终使用长超时。WebSocket 和 MQTT 最长等待 12 秒。

## 选择目标

| 目标 | 项数 | 用途 |
| --- | ---: | --- |
| 公共 | 31 | 直接向 `httpbin.org` 和 `ws.postman-echo.com` 发送示例。服务可能记录内容、拒绝明文或暂时不可用。Protobuf 只验证发出的请求。 |
| 模拟器 | 53 | Android Emulator 通过 `10.0.2.2` 访问电脑上的回显服务，推荐用于本地 VPN 抓包。 |
| USB | 53 | 通过 `adb reverse` 访问电脑。回环流量可能绕过 VPN，真机抓包可选「局域网」。 |
| 局域网 | 50 | 真机和电脑连接同一可信网络。只访问指定 IPv4 地址的 8765 端口，省略原生 gRPC 和两个 MQTT 样本。 |
| 验收 | 4 | 连接 `tools/origin.py`，按[模拟器验收步骤](#在模拟器上验收-axiomcap)操作。 |

自建目标可填写兼容 httpbin 的 HTTP(S) 根地址和 WS(S) 回显地址。根地址可带路径前缀，WebSocket 留空即跳过。只有明确勾选「自建服务支持 NetLab 专用路径」才会增加商城、插件、RPC 等专用请求。自建 HTTPS 地址保持原协议。Debug 和 Release 均使用 Android 默认的 TLS 信任策略，不额外信任用户安装的 CA。

## 使用本地回显服务

在仓库根目录执行并保持进程运行。服务使用明文且没有认证，只在可信网络使用。完成后按 Ctrl+C 关闭。首次运行时 uv 需下载脚本声明的依赖，包含 aiohttp、grpcio-tools、Brotli 和 Zstandard。服务在内存中编译 [inventory.proto](inventory.proto)，终端显示请求 ID、方法和路径或 MQTT 主题。

```sh
uv run netlab/echo.py
```

默认在 `127.0.0.1` 和自动识别到的一个私有 IPv4 地址上同时提供 HTTP 和 WebSocket，端口均为 8765。未找到合适的内网地址时，只监听本机。原生 gRPC 和 MQTT 始终只在本机的 8766、8767 端口运行。

**真机通过 Wi-Fi 抓包**

1. 手机和电脑连接同一可信网络。假设终端显示 `192.168.1.8`，先用手机浏览器打开 `http://192.168.1.8:8765/health`。看到 `{"service": "NetLab", "ok": true}` 表示已连上回显服务。
2. 打开 NetLab 的「目标 → 局域网」，只填电脑的 IP `192.168.1.8`，点「保存目标」。应用自动配好 HTTP 和 WS。真机上的 `127.0.0.1` 指手机自身，`10.0.2.2` 是 Android Emulator 访问宿主机的专用地址。
3. 先在前台发送「商城 · 库存与重试 → 库存 · 变动前」，在终端和记录页核对同一个请求 ID。若浏览器能连而应用超时，检查手机是否限制后台联网、局域网权限及 VPN 规则。若浏览器也不通，检查电脑选中的网卡、防火墙入站权限和 Wi-Fi 设备隔离。

**手动指定地址**。多网卡、VPN 或自动识别失败时，用电脑的实际内网 IPv4 替换以下示例。此模式只在指定地址开放 8765，不启动 8766、8767。

```sh
uv run netlab/echo.py --lan 192.168.1.8
```

**仅本机使用**。通过 `uv run netlab/echo.py --local-only` 只监听电脑的回环地址。模拟器上若出现 502、EOF 且终端没有相应日志，可尝试在模拟器里关闭虚拟 Wi-Fi，改走虚拟以太网后重试。

**USB 转发**。保持默认服务或仅本机服务运行，使用以下三条命令。完成后分别执行 `adb reverse --remove tcp:8765`、`adb reverse --remove tcp:8766` 和 `adb reverse --remove tcp:8767`。

```sh
adb reverse tcp:8765 tcp:8765
adb reverse tcp:8766 tcp:8766
adb reverse tcp:8767 tcp:8767
```

## 在 AxiomCap 中看什么

以「模拟器」目标为例。未改写、未拦截时，发送全部会收到 53 个响应或回显。「两次重定向」多出两条交换，AxiomCap 合计 55 条记录。异常筛选应有 HTTP 404、500、503 和一条 HTTP 200 但 gRPC 状态为 7 的记录。

| 组 | 项数 | 核对方法 |
| --- | ---: | --- |
| 商城 · 库存与重试 | 4 | 对比首尾响应的 `items[0].stock`，从 12 到 9。中间两条地址相同，按 `X-NetLab-Attempt` 固定返回慢 503 和正常 200，可单发或整组重跑。 |
| 插件与改写 | 6 | 启用「GraphQL 助手」和「业务状态码」，核对 FindItem 和 errors、业务码 0 和 1001。可另行导入[被动安全检查示例](../docs/plugins.md#可选示例)，启用后对比虚构凭据与普通响应。重放下单请求，把 count 改为 1，服务还会返回两个 X-Tag 值。 |
| Protobuf | 3 | 对照[字段表](#protobuf-样本)检查未压缩、Gzip 和长度不符的消息。 |
| RPC 消息 | 4 | 比较 gRPC-Web 二进制与 Base64、Connect 服务端流、原生 gRPC 的帧和尾部字段。 |
| HTTP 基础 | 10 | 查看查询参数、JSON、表单、multipart、二进制、PATCH、DELETE、HEAD、OPTIONS、Cookie 和自定义头。 |
| 参数与编解码 | 4 | 区分无等号、空值、同名参数、重复键、带点键和 XML 实体。Base64 解码 state 得到 `{"page":1}`，两次 URL 解码 next 得到 `/v2/items`。 |
| 流与长连接 | 5 | SSE 按事件 ID 1 至 3 更新，NDJSON 有 5 行。消息历史里，WebSocket 包含文本、二进制和关闭帧，MQTT 3.1.1 的 `netlab/stock` 回显 JSON，5.0 的 `netlab/item` 回显二进制 Item。每条 MQTT 连接包含 9 条控制包或消息。 |
| 压缩与弱网 | 8 | 对比 Gzip、Deflate、Brotli、Zstandard 的原始字节和解压预览。对 256 KiB 上传、512 KiB 和 64 KiB 下载启用弱网限速或持续抓包，另有 2 秒延迟。 |
| 缓存与异常 | 7 | 先获取 ETag，再用 If-None-Match 命中 304。Range 只返回 256 字节。另有两次 302、204、404 和 500。 |
| DNS 报文 | 2 | 用 HTTP 模拟 DoH 的 GET 和 POST 编码，核对 `lime.test` 的 A 记录 `192.0.2.42`、TTL 60。不会向外部 DNS 服务转发。 |

## Protobuf 样本

**离线预览**。把 [netlab-protobuf.http](../tools/fixtures/http/netlab-protobuf.http) 原样复制到手机，保留其中的二进制数据。在 AxiomCap 选择「工具 → 导入记录 → 导入单条 HTTP 报文」，原始协议选「HTTP」，打开文件。它包含一对完整的请求和响应，使用保留的测试域名，导入时无需启动服务。

[netlab.v1.Item](inventory.proto) 的请求长 67 字节。应用直接发送固定的二进制消息，服务按类型定义解码，改动库存再编码。AxiomCap 默认按字段编号展示编码值，可展开带「推测」标记的嵌套字段。在「工具 → Protobuf 类型库」导入 [inventory.proto](inventory.proto)，打开正文后点「选类型」，选择 `netlab.v1.Item`，即可核对真实字段名和类型。

要试用自动匹配，请选择「HTTPS」导入 [gRPC-Web 离线样例](../tools/fixtures/http/netlab-grpc-web.http)。这份合成样例把两条库存消息、gzip 压缩和状态 7 放在同一条 Base64 响应中。展开第二条消息，检查 `store.city`、`bins` 和 `stock`。详见[查看 gRPC 和 Protobuf](../docs/grpc.md)。

| 字段 | 样本内容 |
| --- | --- |
| 1、2 | varint 150，UTF-8 字符串「青柠」 |
| 3、4 | fixed32 `0x12345678`，fixed64 `0x0102030405060708` |
| 5、6 | 原始字节 `00 ff 80`，打包数组 `[1,150,300]` |
| 7、8 | 嵌套门店「杭州」、等级 2，sint32 的 -3 对应 ZigZag 编码值 5 |
| 9、10 | 两个同号字段 fruit、local，库存由请求的 12 变为响应的 9 |

**改一条消息试试**。长按「Protobuf · 商品库存」，进入「自定义」的 Hex 编辑器。把末尾的 `50 0c` 改为 `50 07` 后点「发送 POST」。在 AxiomCap 查看请求和响应的 10 号字段，前者是 7，后者是服务返回的 9。原预设仍为 12。

- `/proto/item` 使用 `application/protobuf`。`/proto/gzip` 使用 `application/x-protobuf`，解压后的响应字节与前者相同。`/proto/incomplete` 返回完整的 5 字节 HTTP 正文 `12 06 61 62 63`，其中字符串声明 6 字节却只有 3 字节，用于检查解析失败时能否查看原始数据。
- `/netlab.v1.Inventory/Watch` 的请求包含一个 Item。gRPC-Web 二进制响应的第二帧用 Gzip 压缩，尾部状态为 0。文本响应以 Base64 编码，尾部状态为 7。Connect 返回两条消息和结束帧，原生 gRPC 通过 h2c 返回两条消息和 `grpc-status: 0` HTTP 尾部字段。

## 核对结果与编辑

- 「记录」只保留本次运行的最近 60 条。按 `X-NetLab-Id` 对照抓包结果，重定向沿用该 ID。多项发送共享 `X-NetLab-Run`，可点「最近一组」筛选。MQTT 使用 `netlab-<ID>` 作为客户端标识。
- 「变化与失败」列出发送失败、与预设状态码或类型不同、正文与服务端摘要不符的记录。预设的 404、500 和 503 计为收到响应。回显服务为有完整字节的未压缩普通响应附加 `X-NetLab-Body-SHA256`。试着在响应断点把库存 12 改为 9 并保留此头，即使仍是 200 也会提示变化。没有摘要、读取截断或摘要被同步改写时，仍需人工对比。
- 每个 HTTP 响应最多读取 1 MiB，文本预览最多 2 KiB，二进制预览最多 128 字节。OkHttp 自动解压的 Gzip 按解压后大小显示，其他压缩格式保留原始字节。
- 长按请求库中的预设，或在记录详情点「复制到自定义编辑」，可修改 URL、方法、逐行请求头和 UTF-8、Hex 或 Base64 请求体。二进制输入解码成原始字节再发送。替换已编辑的草稿前需要确认，复制不会自动发送。WebSocket、MQTT、原生 gRPC、multipart 和超过 16 KiB 的请求体不支持复制。切换目标会保留已编辑的草稿，请核对地址，只使用获授权的测试服务和虚构数据。

## 在模拟器上验收 AxiomCap

运行 `python3 tools/origin.py`，选择「目标 → 验收 → 保存目标」。此预设仅访问 `http://10.0.2.2:8888`，每次单独建立连接，可单发或依次发送以下四条 GET 请求。

| 请求 | 验证方法 |
| --- | --- |
| `/items?page=1` | 用请求断点或独立重放把页码改为 2，对照第一页的 oak、lime 和第二页的 pine、fir |
| `/ads` | 按路径拦截，检查客户端收到 403，服务端没有新增请求 |
| `/feed` | 与被拦截的路径对照，验证同一主机的其他请求仍可通过 |
| `/large` | 检查弱网限速、大响应和 Cookie 属性提示。要完整保留正文，在 AxiomCap 抓包选项中选择单侧 1 MiB |

## 测试

```sh
uv run netlab/test_echo.py
./gradlew :netlab:testDebugUnitTest :netlab:lintDebug
# 在专用模拟器上运行界面测试
./gradlew :netlab:connectedDebugAndroidTest
# 先在另一终端运行 uv run netlab/echo.py --local-only，再执行客户端与服务端的全量对照
NETLAB_ECHO_TEST=1 ./gradlew :netlab:testDebugUnitTest --tests dev.netlab.EchoIntegrationTest
```

测试不需要访问公共回显站点。服务端测试模拟网卡选路，并在随机回环端口核对 `/health`。默认单元测试跳过需要另启服务的全量对照。为测试明文 HTTP 和 WS，NetLab 允许明文流量，Lint 会提示 `InsecureBaseConfiguration`。
