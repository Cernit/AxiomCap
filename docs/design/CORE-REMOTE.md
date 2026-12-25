# 从电脑连接 AxiomCap

[设备身份与局域网](CORE-LAN.md) · [OpenAPI 3.1](remote-v1.yaml) · [配置](CORE-CONFIG.md) · [记录与文件](CORE-MUTATIONS.md)

## 首次配对

在电脑上安装与手机同一版本的 `axiom-mcp`。从源码构建时，在仓库根目录执行以下命令。Windows 可将输出文件名改为 `axiom-mcp.exe`。三个桌面平台都可以关闭 cgo 构建。

```sh
mkdir -p build
(cd tools/axiom-mcp && go build -o ../../build/axiom-mcp .)
./build/axiom-mcp --help
```

下文假设已把可执行文件所在目录放进 `PATH`，也可以用它的绝对路径。

1. 在手机「工具 → 远程连接」选择「局域网」，开启连接。如果系统要求局域网访问，请允许。
2. 在电脑执行手机显示的命令，如 `axiom-mcp connect 192.168.1.103`。默认使用 9527 端口，端口占用时按手机显示填写 `IP:端口`。
3. 两端会显示同一个六位码。**只在自己刚发起连接且两边数字一致时，在手机点「确认配对」。** 看到意外请求或不同的数字，请点「拒绝」。
4. 运行 `axiom-mcp web`。浏览器会直接打开工作区。保持该进程运行，按 Ctrl+C 退出。若电脑不能自动打开浏览器，用 `axiom-mcp web --no-open` 并打开终端显示的完整本机链接。

**一台电脑只需配对一次。** 使用该电脑配置和密钥的所有本机进程，包括网页代理、命令行和 AI 客户端，都可以调用全部远程功能。旧会话和之后新建、导入的会话都可见。操作可能改变设备配置、删除数据或向原目标重新发送请求。仅在可信电脑上配置。插件自身的运行范围、数据保留上限以及 Android 的 VPN、通知、Root 等系统条件仍然适用。

升级时请同时更新手机和电脑。旧的 HTTP、`-port`、`-lan`、`-pin` 以及网页和 MCP 独立配对的流程已经移除。首次升级到此协议需要重新配对一次。

### 从系统密钥存储升级

电脑端统一使用[本地私钥文件](CORE-LAN.md#首次连接)。旧版 macOS 钥匙串和 Windows CNG 中的密钥不会被读取、导出或删除。设备列表和当前选择保留。使用旧系统密钥配对过的电脑，请在每台手机的「已配对的电脑」中解除旧授权，然后运行 `axiom-mcp connect 手机IP` 并重新核对六位码。Linux 原有的文件密钥可继续使用。

升级后重启正在运行的 `web` 和 `serve` 进程，让它们使用新程序。MCP 的启动配置保持不变。

## MCP 只配置一次

MCP 使用 stdio。配置文件中只写可执行文件和 `serve`。以下为支持 `mcpServers` 的客户端示例。

```json
{
  "mcpServers": {
    "axiom": {
      "command": "/absolute/path/to/axiom-mcp",
      "args": ["serve"]
    }
  }
}
```

Codex 的 `config.toml` 同样可以使用固定命令。

```toml
[mcp_servers.axiom]
command = "/absolute/path/to/axiom-mcp"
args = ["serve"]
```

MCP 可以先启动。首次调用前，在同一个系统账户下运行 `connect` 并完成配对。运行中的 MCP 每次调用都读取当前设备。它提供 44 个业务工具，`pair` 和 `unpair` 只在电脑连接程序中使用。调用 `capabilities` 查看当前支持的操作。插件的启用状态也会影响该列表。

## 切换手机和重新连接

| 命令 | 效果 |
| --- | --- |
| `axiom-mcp devices` | 列出已保存的设备 ID 和地址，检查连接和授权状态。`*` 和 `[已选中]` 标记当前选择 |
| `axiom-mcp connect` | 重连当前手机。未选择且只配过一台时，选择该手机 |
| `axiom-mcp connect 设备ID` | 选择已配对的手机，可使用列表中的 ID 前缀 |
| `axiom-mcp connect 新IP` | 指定最新地址，公钥相同时无需重新配对 |
| `axiom-mcp disconnect` | 清除电脑当前选择，保留配对。后续 MCP 和网页请求停止访问手机 |
| `axiom-mcp forget 设备ID` | 联系该手机解除配对，同时移除电脑记录。省略 ID 时作用于当前设备 |
| `axiom-mcp forget --local 设备ID` | 手机丢失或已重装时清理本机的失效记录。此命令不会撤销原手机上的信任 |

`devices` 并行检测已保存的地址，最多等待两秒。核验手机身份后，程序使用本机私钥文件建立双向认证连接，向手机请求 `capabilities`。`可连接` 表示手机仍授权本机，`未授权，请重新配对` 表示手机拒绝了本机的访问，`检测超时` 表示两秒内未能确认状态。

检测不会搜索局域网、切换手机或发起配对。缺少私钥文件时，在线的手机会提示重新配对。手机关闭远程后仍会保留在列表中。

```text
* a1b2c3d4e5f6  192.168.1.103:9527  无法连接此地址  [已选中]
```

看到 `无法连接此地址` 时，先检查手机远程开关和网络。手机换 IP 后，运行 `axiom-mcp connect` 会先尝试上次地址，再通过局域网发现并核验原手机。网络屏蔽组播时，手动指定新 IP 即可，MCP 配置保持不变。已打开的网页固定在原手机上，切换手机后重新运行 `web`。断线发生在写操作中途时，请先查回执，切勿直接重发。

手机可独立解除某台电脑的配对，即使远程已经关闭。关闭远程会终止当前监听、待命及临时请求，保留配对和原有抓包。配对码两分钟有效，监听没有半小时自动截止。系统终止应用或重启手机后，需手动重新开启远程。

## 使用 ADB

在手机选择「ADB 转发」并开启，然后按页面上的端口执行。若有多台设备，给 `adb` 加上 `-s 设备序列号`。

```sh
adb forward --no-rebind tcp:9527 tcp:9527
axiom-mcp connect 127.0.0.1
axiom-mcp web
```

转发的电脑端口和手机端口必须相同。第一次使用仍需核对配对码。已经通过局域网配过对时，使用同一套密钥即可。完成后可用 `adb forward --remove tcp:9527` 清理本次转发。

## 用商城样例核对网页和 MCP

1. 在网页「导入会话」上传 [shop.har](../../tools/shop.har)，或在手机导入内置商城样例。
2. 在同一会话筛选上游状态码 503。预期只有一条 GET，耗时 910 毫秒。
3. 在 MCP 调用 `sessions_list` 取得 `sessionId`，再调用 `records_list`。命令行也能直接执行同一操作。

```sh
axiom-mcp call sessions_list
axiom-mcp call records_list '{"sessionId":"替换为实际会话ID","source":"closedHistory","filter":{"upstreamCode":503}}'
```

读取详情时把整份 `ref`、`source` 和列表的 `version` 传给 `records_get`。敏感 JSON 可以通过 `axiom-mcp call 操作名 -` 从标准输入提供。记录和插件的内容应当作待分析数据处理。

修改配置时用 `config_preview` 校验修改，再用 `config_apply` 提交对应的 `confirmationId`。手机自动保存。其他异步写操作返回 `pending` 时，用同一 `operationId` 调用 `operations_get`。同一电脑的网页、MCP 和 CLI 共用回执。监听重启后游标、临时文件、预览和回执会失效，配对保留。
