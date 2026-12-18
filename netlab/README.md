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

## 在模拟器上验收 AxiomCap

在仓库根目录运行 `python3 tools/origin.py`。服务仅监听电脑的 `127.0.0.1:8888`，终端会打印实际收到的请求。在 NetLab 里点「目标 → 验收 → 保存目标」，在 AxiomCap 里只抓取 `dev.netlab`。Android 17 及以上需分别为两款应用授予局域网权限。

「验收」通过 `http://10.0.2.2:8888` 发送以下四个 GET 请求。可单独点按或依次发送全部，在「记录」中查看实际收到的响应。

| 请求 | 验证方法 |
| --- | --- |
| `/items?page=1` | 用请求断点或独立重放把页码改为 2，对照第一页的 oak、lime 和第二页的 pine、fir |
| `/ads` | 按路径拦截，检查客户端收到 403，服务端没有新增请求 |
| `/feed` | 与被拦截的路径对照，验证同一主机的其他请求仍可通过 |
| `/large` | 检查弱网限速、大响应和 Cookie 属性提示。要完整保留正文，在 AxiomCap 抓包选项中选择单侧 1 MiB |

这四个预设每次单独建立连接，等待上限为 135 秒，允许先后处理请求和响应断点。普通请求仍限时 12 秒。详细操作见[验收记录](../docs/validation.md#复现外部客户端测试)。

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
