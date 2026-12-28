# 阶段 3 · 统一采集控制与复验

[重构方案](CORE-REFACTOR.md) · [配对与端口转发](CORE-REMOTE.md) · [OpenAPI 3.1](remote-v1.yaml) · [验收矩阵](CORE-VALIDATION.md)

手机与电脑按[连接步骤](CORE-REMOTE.md)配对后，网页、CLI 和 MCP 都能操作采集。手机手动开启远程时默认请求[独立待命](CORE-STANDBY.md)，可以保留已有的关闭偏好。首次使用本地 VPN 可在「工具 → 远程连接 → 本地 VPN 授权」检查或申请[系统授权](https://developer.android.com/develop/connectivity/vpn)。无需先启动一轮抓包。远程连接可达且系统允许时，即使手机工作区已关闭也能启动和再次启动。

## 从电脑启动和停止抓包

1. 如要接着操作已有抓包，读取 `capture_status` 并使用当前 `sessionId`。如要新抓一个应用，已知包名时可跳过搜索。未知时用 `capture_apps` 搜索启动器里的应用，按包名确认目标。默认先匹配包名，无结果再匹配显示名。若 `matchedBy=packageName` 但缺少想找的应用，可用 `byLabel=true` 直接按显示名查找。应用名称属于不可信数据。结果最多 20 条，`truncated=true` 时缩小搜索范围。
2. 用 `capture_preflight` 检查已保存的后端、应用范围和设备条件。`ready=true` 且确认授权范围一致时，用 `capture_start` 启动。预检不保留启动名额，执行时还会复核。需要修改范围时，先保存配置，再预检。
3. 启动成功后用 `status.sessionId` 和 `source=liveHistory` 调用 `records_list` 取得[抓包中快照](CORE-MCP.md)。只看近期记录或处理当前等待项时用 `workingSet`。停采并写完归档后可用 `source=closedHistory`。新建会话或改变 IP 无需重新配对。
4. 网页「采集控制」始终指向状态栏显示的当前抓包，与下方查询的历史会话无关。测试暂停、添加标记、继续和停止。手机上的「暂停列表」只冻结本机视图。暂停采集保留已等待的断点，打点沿用单行 60 字符、每次最多 128 个的限制。旁路后端只观察，不接受改写。
5. 若手机从防护切到调试，停止时按原意图恢复防护。仍有等待断点时先处置等待项。停止抓包和关闭远程互相独立。完成后可关闭远程并移除本次 ADB 转发。

### 配置和采集控制

手机工作区和远程请求共用采集计划、启动检查及采集服务。预检只读。启动使用操作 ID，并可指定[本次原始包选项](../packets.md#从-axiomcap-mcp-启动)。启动不会选应用、更换后端、改变 HTTPS 设置或改写设备增强开关。旧客户端发送的临时范围或后端字段会被拒绝，须先核对保存的范围。

手机返回 `capabilities.packetRecording=true` 时，`capture_preflight` 和 `capture_start` 都接受 `packets` 与可选的 `serverFirstPort`。两个操作分别解析本次参数，预检不会保存或消耗选项。省略选项时沿用手机的下次抓包选择，显式指定开关时同时覆盖端口。成功启动才清除手机上的选择。相同操作 ID 重试须保留原参数，包括是否省略开关。生效设置和本机录制计数见 `capture_status`。

修改抓包范围时，用 `config_get` 取得 `savedRevision`，用 `config_preview` 预览目标，例如 `{"target":{"mode":"include","packages":["dev.netlab"]}}`。核对后通过 `config_apply` 提交，等待 `config_get` 确认同一个 `confirmationId` 已进入 `saved` 状态。后端在 `backend` 域单独配置。详见[配置协议](CORE-CONFIG.md)。配置写入和开始抓包互斥，查询、开始和停止都不会修改已保存版本。

Root 透明代理的预检返回 `rootCheckOnStart=true`。预检不会执行 `su`，也不会把防护转发检测、二进制文件存在或过去的授权当成本次授权。应用在实际启动时通过原有 Root 会话握手确认。Root 管理器是否需要在手机上询问取决于其已有授权。设备增强和 VPN 授权分别处理。未授权、切换其他 VPN、暂停防护或确认扩大采集范围的操作仍由用户在手机处理。

## 接口和断线处理

`capabilities.operations` 列出可用操作。`capture_status` 返回已生效的 `mode`、`running` 和 `capturePaused`，另列 `switching`、`resumeGuard`、`restoreFailed`、`controlsTraffic`、`pendingBreakpoints` 及 `workspaceVisible`。`standby` 表示待命服务已生效，`startRequiresWorkspace` 表示需要手机工作区可见，与 `capabilities` 同义。兼容旧端时缺失值依次按假、真处理。当前调试会话提供 `sessionId`、`backend` 和范围摘要。预检顶层范围表示将要使用的配置，内层 `status` 表示当前状态。`targetMode` 可为 `all`、`include`、`exclude`。有选择时返回 `packageCount`，仅单包包含时返回 `packageName`。完整保存范围用 `config_get` 读取。

每个操作对应一个 `POST /v1/<操作名>` 和同名 MCP 工具。原始 HTTP 的五个采集控制操作必须提供 16–64 位随机 `operationId`，仅使用英文字母、数字、下划线和短横线。CLI、MCP 可以省略，由电脑自动生成。需要跨进程恢复时建议事先生成并保存。下面的会话 ID 为示意值，请使用本次 `capture_status` 返回的完整 ID。

| 操作 | 输入示例 |
| --- | --- |
| `capture_apps` | `{"query":"NetLab"}` |
| `capture_preflight` | `{}` |
| `capture_start` | `{"operationId":"a212e26378f741ab"}` |
| `capture_pause` | `{"operationId":"a212e26378f741ac","sessionId":"111111111111111111111111"}` |
| `capture_mark` | `{"operationId":"a212e26378f741ad","sessionId":"111111111111111111111111","label":"打开商品"}` |
| `capture_resume` | `{"operationId":"a212e26378f741ae","sessionId":"111111111111111111111111"}` |
| `capture_stop` | `{"operationId":"a212e26378f741af","sessionId":"111111111111111111111111"}` |
| `operations_get` | `{"operationId":"a212e26378f741ad"}` |

已受理的控制操作返回 `operationId`、`action`、`state` 和 `status`。`pending` 表示等待手机执行，`succeeded` 和 `failed` 都是终态。电脑端发送 `Prefer: wait=3`，最多等三秒接收采集控制结果。超时仍可能返回 `pending`，此时用同一 ID 调用 `operations_get`。成功打点还返回 `moment` 的 `ID`、`Label`、`At`。终态的 `status` 是当时的实际状态，最新状态须重新查询。示例为停止后恢复了防护。

```json
{
  "operationId": "a212e26378f741af",
  "action": "capture_stop",
  "state": "succeeded",
  "status": {
    "mode": "guard", "running": true, "capturePaused": false,
    "switching": false, "resumeGuard": false, "restoreFailed": false,
    "controlsTraffic": true, "workspaceVisible": false, "pendingBreakpoints": 0,
    "standby": true, "startRequiresWorkspace": false
  }
}
```

- 同一电脑的三个入口共用回执。同一 ID、动作和参数只执行一次，更换动作、会话 ID 或标记名返回 `revision_conflict`。断线后先用 `operations_get` 查原 ID。若结果已清理，先核对 `capture_status` 和会话列表，避免重发。每台电脑最多保留 256 个采集控制操作，最后一个名额留给停止。终态回执在 30 分钟后可被回收。解除配对、关闭监听或进程退出会清除临时回执。
- `busy` 表示有其他操作在执行或已达到回执上限。`stale_session` 表示目标已失效。找不到该电脑的回执时返回 `not_found`。`needs_device_action` 可在提交时返回，也可在最终复核时成为失败原因。手机在 10 秒内未开始执行远程操作时，计划失效。
- `switch_failed` 表示切换未完成，`service_stopped` 表示服务在操作中被回收，`mark_limit` 表示本次标记已满。停止调试和恢复防护要分别核对，特别留意 `mode: off` 与 `restoreFailed: true`。撤销会取消尚未开始的计划。已经执行的资源切换继续完成清理，已解除配对的电脑无法再取结果。
- [Go 控制逻辑](../../engine/capture_control.go)在引擎锁内检查会话、等待项、配对及串行条件。释放锁后通过 JNI 通知[宿主协调器](../../app/src/main/java/dev/axiomcap/CaptureCoordinator.kt)。[手机授权界面](../../app/src/main/java/dev/axiomcap/CaptureActions.kt)负责系统对话框，[采集服务](../../app/src/main/java/dev/axiomcap/CaptureService.kt)申请并释放平台资源。切换期间展示上次生效状态，完成后才公布结果。HTTP 和 MCP 只映射明确定义的操作，内部计划 ID 不对外提供。

## 预检与失败原因

`capture_preflight` 返回 `ready=false` 时查看 `blocker`。部分已受理的控制操作也会在失败回执中返回同一字段。

| `blocker` | 处理 |
| --- | --- |
| `capture_running`、`guard_active` | 先核对现有会话或防护。远程开始不会替换防护 |
| `background_restricted` | 系统限制后台启动，回到手机工作区检查待命和系统设置 |
| `target_unavailable` | 核对包名、安装状态和保存的范围。无效的范围不会自动扩大 |
| `packets_require_single_app` | 录制原始包需要本地 VPN 或 Root 透明代理和单个目标应用 |
| `packets_require_exclusive_uid` | 所选应用的独占 UID 无法确认 |
| `packets_require_root_tun` | 实际启动时无法让 IPv4 和 IPv6 的 TCP、UDP 全部经由 Root TUN 转发。可使用本地 VPN 或关闭原始包 |
| `vpn_permission_required`、`vpn_in_use` | 在手机检查 VPN 授权或已有 VPN。远程不会弹窗或替换其他 VPN |
| `root_required` | 启动时 Root 管理器明确拒绝授权，或后端确认未取得 Root 身份。请核对 AxiomCap 的授权 |
| `root_unavailable` | 无法启动 `su`，请检查设备的 Root 环境。握手异常、超时和转发失败另报 `switch_failed` |
| `managed_observer` | 托管探针需在手机确认可能超出目标应用的采集范围 |
| `observer_unconfigured` | 手动旁路订阅端口无效。有效端口仍需对应服务能连接 |
| `storage_low`、`plugins_busy`、`device_busy` | 检查存储空间，等待插件加载或其他操作结束 |
| `pending_breakpoints` | 停采前先核对并处置等待中的断点 |

[预检与应用检索](../../engine/capture_inspection.go)共用一个短时查询名额。只有收到请求才唤醒 Android 读取应用或检查权限，不保留应用清单，不在包转发路径上查询。采集控制等待由操作完成事件唤醒，客户断开不会丢弃回执。

## 复验

```sh
(cd engine && go vet ./... && go test -race -count=1 -shuffle=on ./...)
(cd tools/axiomcap-mcp && go vet ./... && go test -race -count=1 ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class \
  'dev.axiomcap.RemoteReadTest,dev.axiomcap.CaptureControlsTest,dev.axiomcap.ObserverTest#readOnlySubscriptionAndStop,dev.axiomcap.ObserverTest#unavailableSubscriptionDoesNotStartVpnOrReplaceSession,dev.axiomcap.ObserverTest#managedProcessClosesOnFailedStartAndOnStop,dev.axiomcap.CaptureAppsTest#unavailableMembersCannotSilentlyWidenCapture,dev.axiomcap.CaptureAppsTest#rulesAndSessionScopeStayIndependentFromGuardAndGroupEdits,dev.axiomcap.WorkspaceTest#stopKeepsTrafficAndFiltersUntilNewCapture,dev.axiomcap.WorkspaceTest#captureAndGuardHaveIndependentScopesAndRules,dev.axiomcap.CoreReadTest' \
  dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

只在隔离的测试设备运行插桩。部分用例临时修改抓包设置并恢复，需保证没有正在使用的采集和防护。另有四项[启动用例](../../app/src/androidTest/java/dev/axiomcap/CaptureVpnTest.kt)只在指定参数时运行。安装 NetLab 后，在未授予 VPN 权限时运行第一条。第二条仅用于没有 Root 运行环境的隔离模拟器。后两条需要 VPN 授权、通知权限，且未使用其他 VPN 和设备增强。

```sh
adb -s "$ANDROID_SERIAL" shell am instrument -w -e controlVpn denied -e class 'dev.axiomcap.CaptureVpnTest#cannotStartWithoutPermission' dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$ANDROID_SERIAL" shell am instrument -w -e controlVpn missingRoot -e class 'dev.axiomcap.CaptureVpnTest#missingRootRuntimeIsNotAGrantDenial' dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$ANDROID_SERIAL" shell am instrument -w -e controlVpn allowed -e class 'dev.axiomcap.CaptureVpnTest#savedVpnStartsWithWorkspaceClosed' dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$ANDROID_SERIAL" shell am instrument -w -e controlVpn allowed -e class 'dev.axiomcap.CaptureVpnTest#guardSurvivesFailureAndReturnsAfterNotificationStop' dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

## 后台启动与开销复验

### 2.3.0 按已保存配置启动 · 真机

2026-12-26，PME110 覆盖安装常规 Debug APK，电脑更新 `axiomcap-mcp 2.3.0`。手机局域网服务恢复后，原地址和配对可用。测试期间手机工作区一直关闭，所有控制回执均为 `workspaceVisible=false`。除系统安装 APK 外，ADB 只操作 NetLab。启动、暂停、打点、继续、停止及配置变更均经局域网 MCP 完成。

原先保存的范围为 `dev.netlab` 单应用，后端为 `tproxy`。前两轮使用新启动的 `axiomcap-mcp serve`，该进程的 `PATH` 中没有 ADB。第一轮按原配置启动，第二轮先通过 `config_preview` 和 `config_apply` 单独保存 `vpn`，确认保存后再启动。启动只传操作 ID。两轮均核对了生效版本和保存版本，启停没有改写配置。第三轮恢复 `tproxy` 后由已有的 MCP 会话启停，由新进程查询回执、实时记录和归档。

| 后端 | 启动 / 停止耗时 | 回显收到 | 其中暂停期间 | 入档 |
| --- | ---: | ---: | ---: | ---: |
| Root 透明代理 | 2393 / 493 ms | 3 | 1 | 2 |
| 本地 VPN | 477 / 104 ms | 3 | 1 | 2 |
| 恢复 Root 透明代理后跨客户端复验 | 未计时 | 1 | 0 | 1 |

暂停期间的两个请求正常到达回显端且未被记录。其余五条均为 HTTP 200，逐条核对了请求编号、响应头、响应正文和实时与归档的记录 ID。最后已停止采集，仍可预检，原后端和目标保持有效。测试覆盖已授权设备的明文 HTTP。首次系统授权、覆盖安装后重新开启远程、HTTPS 解密和 Zygisk 模块实际效果不在这次验证范围内。

### 2.3.0 按已保存配置启动 · 模拟器

2026-12-26，Android 17 隔离模拟器通过 36 项常规插桩和 4 项启动用例。关闭工作区后，通过配置接口预览从 Root 透明代理切换到 VPN。提交前预检仍显示 `tproxy`，保存后显示 `vpn`。随后启动和停止，后端与目标的保存版本均未改变。

在[隔离 NetLab](../../tools/phase7/README.md) 中，三组都预先保存为只采集测试包的本地 VPN。MCP 组熄屏后调用 `capture_preflight` 和 `capture_start`，核对暂停、打点、继续、网页回执、实时记录和停采后的归档。

| 传输与启动方式 | 回显成功 / 发送 | 入档 | 队列拒收 |
| --- | ---: | ---: | ---: |
| 默认数据网络，本机启动，远程关闭 | 80 / 80 | 80 | 0 |
| 默认数据网络，电脑 MCP 经回环转发启动 | 80 / 80 | 80 | 0 |
| 两台模拟器的虚拟 Wi-Fi，MCP 经局域网双向 TLS 启动 | 120 / 120 | 120 | 0 |

最初单台模拟器通过虚拟 Wi-Fi 直连宿主机别名 `10.0.2.2` 时，80 条请求均返回 502。上表的局域网组改经同子网的第二台模拟器转发回显。ADB 仅用于隔离环境的安装、测试编排和转发。这些短时测试不代表真机功耗。

模拟器缺少 `su`，启动 Root 后端得到 `root_unavailable`，保存的后端保持不变。[控制测试](../../engine/capture_inspection_test.go)和[握手测试](../../app/src/test/java/dev/axiomcap/RootHandshakeTest.kt)模拟了授权成功、明确拒绝和运行故障。

### 旧版临时 VPN 真机复验

2026-12-26，PME110 真机安装调试版，电脑运行 `axiomcap-mcp 2.2.0`。手机原来保存的是 Root 透明代理，且启用了设备增强。用户开启局域网连接并确认 VPN 授权后，电脑通过双向 TLS 调用 MCP。测试期间仅对 NetLab 使用 ADB 界面操作。当时每次启动都临时指定了 NetLab，当前版本已经移除这种覆盖设置的方式。这些数据只记录旧版的测试结果。所有采集回执均为 `workspaceVisible=false`。

| 轮次 | 启动 / 停止耗时 | 本地回显收到 | 归档 | 核对项 |
| --- | --- | --- | --- | --- |
| 1 | 89 / 104 ms | 3 | 2 | 暂停、打点、继续。暂停期间的请求正常到达回显端，未被采集 |
| 2 | 191 / 117 ms | 2 | 2 | 不回到工作区即可再开新会话，上一轮记录仍可读 |
| 3 | 102 / 89 ms | 1 | 1 | 启动进程退出后发送请求，新进程取回回执并停采，第三个进程复查归档 |

三轮五条记录的实时 ID 和归档 ID 一致，HTTP 200 响应中的测试编号均与原请求相符。第三轮各 MCP 进程的 `PATH` 中均无 ADB，并由 MCP 自动生成操作 ID。三轮前后保存的范围和后端版本均未变化。停采后仍可预检。表中时间为电脑从调用 MCP 工具到收到终态的实测值。此次仅验证普通 VPN 下的明文 HTTP，未测 HTTPS 解密和持续功耗。

### 旧版模拟器对照

使用 [NetLab 隔离用例](../../tools/phase7/README.md) 和实际 `axiomcap-mcp serve`。Android 17 arm64 模拟器使用 16 KiB 内存页，熄屏后每 150 毫秒向本机回显服务发送一条 HTTP 请求。按 `off → headless → headless → off` 的顺序各发 200 条。`off` 仅关闭远程，两组都开启单应用 VPN。`headless` 由 MCP 选应用并启动，发完后才读列表及停采。下表列出两轮各自的读数。

| 启动方式 | 入档 | 进程 CPU | 峰值 PSS | 转发 P95 / P99 |
| --- | --- | --- | --- | --- |
| 手机启动，远程关闭 | 400 / 400 | 2.24%、2.27% | 126.8、127.1 MiB | 两轮均 2 / 3 ms |
| MCP 启动，保持待命 | 400 / 400 | 2.34%、2.38% | 123.8、123.1 MiB | 两轮均 2 / 3 ms |

两组均无队列拒收或漏记。CPU 按应用进程累计 CPU 时间除以采样时长计算，PSS 取约每五秒一次的采样最大值。短时模拟器数据仅用于排查额外开销，不能推断真机功耗或内存差异的长期趋势。按显示名搜索时 Android 可能临时映射其他应用的 APK 资源，已知包名时可跳过搜索，直接核对已保存的范围。

另用两台 Android 17 模拟器和 `--mode headless --lan --emulator-peer`，控制请求走虚拟 Wi-Fi 双向 TLS。核对熄屏时搜索、预检、启停、暂停、打点、继续和网页回执，120 条请求全部入档。ADB 在实验中用于安装、操纵隔离测试端和收集证据。

在常规 Debug APK 上另做了两轮局域网测试，抓包进程未运行插桩。配对后退出工作区、熄屏，每轮待命约 123 秒后由另一台模拟器上的 MCP 启动。两次启动分别用时 15、14 毫秒，生成不同会话。每轮 20 条请求的实时记录 ID 与归档完全一致。保存的范围始终为全部应用，两轮实际范围均为指定的 NetLab 测试包。两段待命各累计约 60 毫秒进程 CPU 时间，停采后只剩待命服务。未模拟深度休眠或厂商回收。

## 阶段 3 当时的结果与边界

| 环境 | 实测结果 |
| --- | --- |
| macOS arm64，Go 1.26.5 | 引擎与 MCP 模块通过 vet 和竞态测试。[控制测试](../../engine/capture_control_test.go)覆盖同一会话的竞争、重复 ID、撤销、二次检查等待项、未授权配置、切换期间的可见状态和防护回退。 |
| Android 构建 | Debug、Release、测试 APK 及 5 个单元测试通过。Debug Lint 无错误，5 条依赖版本提示。跳过独立的 `buildZygisk`。 |
| Android 15 API 35 真机、Android 12 API 31 arm64 模拟器 | 上述 24 项插桩各通过一轮。[回环用例](../../app/src/androidTest/java/dev/axiomcap/RemoteReadTest.kt)使用本机观察样例。验证前台两次启动、退到后台后暂停和继续、冻结列表、打点去重、停采、后台启动被拒、配置变更、启动失败、关闭远程以及单独停止服务。真机系统限制测试进程从后台拉起 Activity 时，使用 ADB 显式启动同一主界面。 |
| Android 12 隔离模拟器，NetLab 单应用范围 | 两项 VPN 用例均通过。缺少系统授权时未开始。已授权时建立防护，旁路连接失败仍保留防护。切入调试后通过通知打点和停止，恢复防护。旧通知未操作后续会话。直接触发 `onRevoke` 回调验证资源释放和恢复失败报告。 |
| macOS Edge 159 无头浏览器与本机 MCP stdio，经 ADB 连接 Android 15 | 临时测试驱动在手机界面分别批准网页和 MCP。网页开始抓包、暂停、打点。丢弃成功打点的 HTTP 响应，重连按原 ID 查回结果，手机只有一个同名标记。MCP 继续同一会话、打点并停止。核对了两条标记、两个客户端的状态和旁路连接关闭。使用本机 SDK 协议客户端，未连接云端模型。 |

本轮未在真机改变系统 VPN 授权，未验证系统设置中撤权的完整流程、Root 后端的实际切换、长时锁屏、进程回收后重新连接或功耗。服务销毁测试只停止采集服务，保留应用进程。前台二次启动不计入独立待命验收。
