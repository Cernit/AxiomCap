# NetLab 抓包测试 App

NetLab 是独立的 Android 应用，包名为 `dev.netlab`，支持 Android 8.0 及以上。它只在点按发送后产生测试请求，可在真机或模拟器上配合 AxiomCap 测试。

## 安装与抓包

在仓库根目录使用 Android SDK 37、Build Tools 36.0.0 和 JDK 构建。

```sh
./gradlew :netlab:assembleDebug
adb install -r netlab/build/outputs/apk/debug/netlab-debug.apk
```

1. 在 AxiomCap 的「抓包」页点「目标应用」，选择 NetLab（`dev.netlab`），点「确认选择」和「开始抓包」。首次测试可先发「HTTP 明文」。Debug 和 Release 版的 HTTPS、WSS 连接均使用 Android 默认的证书信任策略，不额外信任用户安装的 CA。
2. 在「请求库」点一行发送单条，或点「发送全部」依次执行。可随时点底部「停止」。公共模式向 `httpbin.org` 和 `ws.postman-echo.com` 发送示例数据，服务可用性取决于网络。明文 HTTP 无需解密。
3. 在「记录」中点开详情，用 `X-NetLab-Id` 对照抓包结果。重定向的多次请求沿用同一个 ID。404 和 500 也算收到响应。记录只在内存中保留最近 60 条，每条 HTTP 响应最多读取 1 MiB，预览最多 2 KiB 文本或 128 字节二进制。Gzip 响应显示解压后的大小。
4. 「自定义」支持修改方法、完整 URL、请求头和 UTF-8 请求体。请求头每行一项，例如 `Content-Type: application/json`。只对获授权的测试地址发送请求，避免填写真实凭据。切换测试目标会保留已编辑的自定义请求，发送前请核对 URL。

公共模式有 19 项，覆盖 GET 查询参数、JSON、表单、multipart 文件、二进制上传与下载、PATCH、DELETE、HEAD、OPTIONS、Cookie、明文 HTTP、两次重定向、Gzip、流式响应、延迟、404、500 和 WebSocket 文本及二进制回显。

## 使用本地回显服务

在电脑上执行以下命令并保持进程运行。首次运行时 uv 需下载 aiohttp。若已有安装了 aiohttp 的 Python 3.9+ 环境，也可直接运行 `python3 netlab/echo.py`。

```sh
uv run netlab/echo.py
```

服务只监听电脑的 `127.0.0.1:8765`，会打印请求 ID、方法和路径。点 App 右上角「目标」，选择以下任一配置并保存。

| 使用场景 | 目标 | 准备工作 |
| --- | --- | --- |
| Android Studio 模拟器 | 模拟器 | 通过 `10.0.2.2` 访问电脑，Android 17 及以上可在目标面板点「允许访问局域网」 |
| USB 调试或模拟器转发 | USB | 在电脑执行 `adb reverse tcp:8765 tcp:8765`，结束后执行 `adb reverse --remove tcp:8765` |

这两个预设都使用明文 HTTP 和 WS，共 18 项。回环流量可能不经过 VPN 抓包程序，验证 VPN 时请优先使用公共目标或可达的测试服务器。自建目标可分别填写兼容 httpbin 路径的 HTTP(S) 根地址和 WS(S) 回显地址，WebSocket 留空则跳过该项。

## 测试

```sh
./gradlew :netlab:testDebugUnitTest :netlab:lintDebug
```

单元测试使用本地 HTTP 服务，不依赖公共回显站点。为测试明文 HTTP 和 WS，NetLab 允许明文流量，Lint 会提示 `InsecureBaseConfiguration`。
