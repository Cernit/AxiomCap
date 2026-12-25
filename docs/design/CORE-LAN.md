# 阶段 6 · 局域网安全接入与复验

[重构方案](CORE-REFACTOR.md) · [ADB 回环](CORE-REMOTE.md) · [远程待命](CORE-STANDBY.md) · [OpenAPI](remote-v1.yaml) · [验收矩阵](CORE-VALIDATION.md)

2026-12-24，基于 `1d41f33`。手机和电脑在同一可信 IPv4 子网时，可以用局域网 HTTPS 访问手机核心。电脑上的 [axiom-mcp](../../tools/axiom-mcp/) 有网页连接和 MCP stdio 两种运行方式。两端分别申请授权，使用同一份[接口契约](remote-v1.yaml)。手机仍负责采集、查询、授权、执行和审计。阶段 6 验证时有 33 个操作，阶段 8 新增 [12 个分析操作](CORE-TOOLS.md)。

**阶段 9 更新**　[阶段 9 验收](CORE-REFACTOR.md#阶段-9-旧实现清理与发布验收)已用 Edge 和 Codex CLI 经局域网 HTTPS 复验同一条 503、撤销、重新配对及断连。

## 首次连接

1. 在电脑上从项目根目录构建连接程序。以下命令使用 macOS 或 Linux 的路径写法。Windows 构建时把可执行文件名改为 `axiom-mcp.exe`。

   ```sh
   mkdir -p build
   (cd tools/axiom-mcp && go build -o ../../build/axiom-mcp .)
   ```

2. 在手机上打开「工具 → 远程连接」，选择「局域网 HTTPS」，点「开启局域网 30 分钟」。默认选项仍是 ADB。Android 17 按需请求[局域网访问权限](https://developer.android.com/privacy-and-security/local-network-permission)。拒绝、没有合适的默认网络或监听失败时保持关闭。
3. 从手机直接核对地址、端口和本次证书的完整 SHA-256 指纹。手机提供复制按钮。以下变量用实际值替换，指纹为不带空格的 64 个十六进制字符。

   ```sh
   PHONE='手机显示的IPv4地址:端口'
   PIN='手机显示的完整指纹'
   ./build/axiom-mcp -web -lan "$PHONE" -pin "$PIN"
   ```

4. 打开终端显示的 `http://127.0.0.1:随机端口/`，点「申请配对」。连接程序会先检查手机身份。不要直接在浏览器忽略手机证书警告，也不需要安装抓包 CA。核对手机显示的「电脑网页」、来源 IP 和六位码，选择会话与所需权限。只批准自己发起的请求。
5. AI 客户端另起一个 stdio 进程。将命令设为 `build/axiom-mcp` 的绝对路径，参数按下例逐项替换。调用无参数 `pair`，在手机对照「AI · MCP」的六位码并独立授权，随后调用 `capabilities`。使用云端模型时，先确认可以将相应内容交给模型提供方。

   ```json
   ["-lan", "手机显示的IPv4地址:端口", "-pin", "手机显示的完整指纹"]
   ```

6. 新配对只开放 2 分钟。需要时在手机点「再次允许配对 2 分钟」。已发起的申请有独立的 2 分钟核对期限，两种期限都以本次远程到期为上限。重新开放配对不延长远程期限。刷新网页或重启 MCP 丢失本端凭据，需在手机撤销旧授权再配对。
7. 结束时，在手机点「关闭远程并撤销全部授权」，再退出电脑连接程序。关闭网页只关闭本端视图。关闭远程保留本机采集。要改用 [ADB 回环](CORE-REMOTE.md)，请在手机重新选择 ADB 并开启，原有 `-port` 参数保持可用。

## 信任边界与故障处理

| 位置 | 行为 |
| --- | --- |
| [Android 宿主](../../app/src/main/java/dev/axiomcap/RemoteLan.kt) | 只选当前默认的非 VPN Wi-Fi 或以太网链路及私有 IPv4 地址。分别观察物理链路与默认网络，每 5 秒补查权限和链路。本应用 VPN 触发默认网络回调时，须[确认隧道归属并复核原链路](CORE-DEVICE.md#后台与到期)。默认网络、地址或前缀改变时按窗口 ID 关闭，退出工作区后仍检查。进程退出不恢复授权。 |
| [手机监听](../../engine/remote_lan.go) | 只绑定选定地址的随机 TCP 端口，握手前拒绝其他子网。每次开启生成独立的内存密钥与自签名服务器证书，含本次 IP，要求 TLS 1.3。私钥和抓包 CA 分离。最多 12 条连接。 |
| [手机授权](../../engine/remote.go) | 一个窗口只使用一种传输方式。局域网额外绑定申请时的来源 IP，IP 和核对码本身均不能授权。沿用角色、令牌、会话、字段和操作检查。只有宿主能调用 `remoteStartLAN`、`remotePairing`、批准和撤销。 |
| [电脑校验](../../tools/axiom-mcp/lan.go) | 目标固定为启动参数中的私有 IPv4 和端口。每次握手用 [VerifyConnection](https://pkg.go.dev/crypto/tls#Config) 检查完整证书指纹，再以该证书作为唯一信任锚验证 IP、有效期及用途。禁用系统代理和重定向。没有明文重试。 |
| [网页连接程序](../../tools/axiom-mcp/browser.go) | 仅监听电脑回环。限制 Host、路径和方法，POST 要求精确同源 Origin 和 JSON。重建发往手机的请求，仅传网页角色。手机授权令牌留在进程内，网页只得到随机的本地临时令牌。重新配对会替换本地令牌。单次响应上限 1 MiB。 |
| [MCP](../../tools/axiom-mcp/main.go) | 独立的 stdio 进程不开放电脑监听端口。请求不带 Origin，模型看不到授权令牌。手机地址和指纹由启动者提供，工具调用不能更改连接目标。 |

- `pairing_closed` 表示暂不接受新申请。已授权客户端可以继续查询。角色名额已用时，检查手机上的待确认或已授权客户端。
- `device_identity_mismatch` 表示校验失败。核对手机显示的完整指纹、地址和两端时间。每次重新开启都需更新参数。
- `device_unavailable` 时检查手机是否仍在监听、电脑是否仍在同一子网、接入点是否隔离访客。无线掉线不能证明旧授权已撤销。变更结果未知时用原操作 ID 核对，避免重复发送。
- 失去系统网络权限可能导致系统终止整个应用，包括正在运行的采集。日常关闭连接请使用应用内的关闭按钮。
- 只使用可信局域网和可信电脑。局域网内其他主机也可能发起配对申请或占用连接。当前不提供公网中继、跨子网访问、IPv6、自动发现、永久设备身份或无人值守重连。

## 复验

在隔离测试设备上导入内置商城 HAR，按上述步骤分别给网页和 MCP 授权该会话。按[回环复验的查询参数](CORE-REMOTE.md#用商城样例核对网页和-mcp)筛选已关闭存档中的上游 503，核对两端的完整引用、方法和耗时。单独撤销 MCP 后用原引用再查，应得到 `unauthorized`，网页仍可查询。再撤销网页，应清空结果。重启远程后用旧指纹连接新端口应失败。

```sh
(cd engine && go vet ./... && go test -race -count=1 ./...)
(cd tools/axiom-mcp && go vet ./... && go test -race -count=1 ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
```

安装调试包与测试包后，在 Android 17 尚未授权时运行拒绝测试。随后从手机允许局域网访问，连接可信 Wi-Fi 再运行第二项。第二项需显式设置 `testLan`，短时打开实际局域网监听，使用手机自身的地址和指纹请求配对并拒绝，不批准外部请求。完整运行回环待命测试还需允许通知。

```sh
RUNNER=dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class 'dev.axiomcap.RemoteLanTest#deniedPermissionKeepsBothListenersClosed' "$RUNNER"
adb -s "$ANDROID_SERIAL" shell am instrument -w -e testLan true -e class 'dev.axiomcap.RemoteLanTest#lanWindowRotatesIdentityAndRejectsStaleClose' "$RUNNER"
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class dev.axiomcap.RemoteReadTest "$RUNNER"
```

## 本次验证记录

本节保留阶段 6 的实测范围。后续[真机断线与恢复](CORE-DEVICE.md#真机断线与恢复)中，手机界面拒绝后连续三轮首次查询即返回 401。真机断开并接回同一个 Wi-Fi 后不自动恢复授权。实际切换接入点和 DHCP 换址仍待验证。另见[模拟器断网与权限撤回](CORE-DEVICE.md#进程权限和链路)。

- Go 1.26.5，macOS arm64。引擎与电脑模块通过 vet 和全量竞态测试。[监听测试](../../engine/remote_lan_test.go)在回环上运行 TLS，覆盖错误地址、子网过滤、明文、旧版 TLS、错误 Origin、配对到期与重新开放、身份轮换、跨角色、来源 IP 变更和撤销。[电脑测试](../../tools/axiom-mcp/lan_test.go)核对指纹与 IP 失败时没有发出 HTTP 请求，并检查 Host、Origin、转发头、令牌隔离、重定向及旧标签页。
- Android 调试、发布、测试 APK 构建和 5 项本地测试通过，Debug lint 0 错误、6 项已有提示。跳过独立的 `buildZygisk`。Android 17 arm64 隔离模拟器通过拒绝权限、开启和轮换测试，以及原有 7 项回环插桩用例。实际拒绝权限后页面提示未获授权，蜂窝网络下未开启。Wi-Fi 开启后退出工作区，禁用 Wi-Fi 使窗口关闭。另一次运行中撤销权限，系统记录退出原因 `PERMISSION CHANGE`。
- Android 15 PME110 真机使用独立测试包。macOS Edge 159 和 MCP stdio 经真实 Wi-Fi 直接连接手机 HTTPS，未为业务请求使用 ADB 转发。手机无工作区时，隔离测试程序按各端核对码仅批准商城样例。两端取得同一组实例、会话、记录 ID，均为上游 503、910 ms。错误指纹无法启动网页入口。撤销 MCP 后网页仍可查，撤销网页后页面清空。ADB 用于安装、驱动隔离样例和核对测试结果。
- 真机界面已核对连接参数、配对码和来源 IP。点拒绝后无线连接中断，该次电脑查询返回 502。另在真机与模拟器上执行 [RemoteLanTest](../../app/src/androidTest/java/dev/axiomcap/RemoteLanTest.kt)，经实际 TLS 连接核对待确认时返回 `needs_device_action`、拒绝后返回 `unauthorized`，重新开启更换指纹，旧窗口关闭请求不影响新窗口。真机隔离包已移除。
- Windows 和 Linux amd64 仅交叉编译。未验证第三方 AI 产品、长时待命、功耗或不同采集后端下的自采集隔离，未向云端模型发送记录。
