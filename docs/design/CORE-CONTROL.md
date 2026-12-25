# 阶段 3 · 统一采集控制与复验

[重构方案](CORE-REFACTOR.md) · [配对与端口转发](CORE-REMOTE.md) · [OpenAPI 3.1](remote-v1.yaml) · [验收矩阵](CORE-VALIDATION.md)

2026-12-23，基于 `d339609`。在「工具 → 远程连接」中分别授权网页和 MCP。只读授权继续有效，五项采集控制默认全关。以下复验使用可信电脑经 ADB 转发手机回环端口。阶段 6 起也可按[局域网 HTTPS 接入步骤](CORE-LAN.md)连接，采集控制沿用相同授权。阶段 3.1 新增[独立待命](CORE-STANDBY.md)。默认保活关闭，开始前需要打开工作区。保活生效且系统允许时，可以在工作区关闭后按原授权开始。

## 从手机授权到停止抓包

1. 如要控制已有抓包，先在手机启动。按[配对步骤](CORE-REMOTE.md#用商城样例核对网页和-mcp)开启远程，转发相同端口，核对网页或 MCP 的六位码。打开「允许读取采集状态 → 采集控制」，逐项勾选所需动作，再选「本次抓包」。仅授予读取状态或记录的客户端无法打点或停采。
2. 如要从电脑开始抓包，在采集和防护都关闭时核对手机已保存的下次配置，勾选「按已保存配置开始抓包」。按需同时授予暂停、继续、打点、停止。可不选已有会话。仅支持已有系统授权、没有其他 VPN 的本地 VPN，或手动旁路订阅。Root 透明代理、托管探针和需要设备增强的代理启动请在手机操作。开始请求不能关闭防护、替换现有 VPN、指定目标、端口、规则或脚本。编辑下次目标需要[独立的设置授权与手机确认](CORE-CONFIG.md)。
3. 远程开始会绑定手机确认时的配置摘要。再次执行时核对目标、后端、HTTPS 与证书、规则、脚本、插件和录制选项。有效配置不一致时须重新确认。启动方可以按所获操作权限控制新会话，**不会自动获得新记录的读取权**。如需读取，另一个客户端可独立配对并选择该会话，原客户端也可撤销后重新配对。
4. 网页「采集控制」始终指向状态栏显示的当前抓包，与下方查询的历史会话无关。测试暂停、添加标记、继续和停止。手机上的「暂停列表」只冻结本机视图。暂停采集保留已等待的断点，打点沿用单行 60 字符、每次最多 128 个的限制。旁路后端只观察，不接受改写。
5. 若手机从防护切到调试，停止时按原意图恢复防护。仍有等待断点时远程不能强制终止，请回到手机处理。停止抓包不撤销远程，关闭远程也不停止本机抓包。完成后撤销授权并移除本次 ADB 转发。

## 接口和断线处理

`capabilities.operations` 列出本客户端获准操作。`capture_status` 返回已生效的 `mode`、`running` 和 `capturePaused`，另列 `switching`、`resumeGuard`、`restoreFailed`、`controlsTraffic` 及 `workspaceVisible`。阶段 3.1 新增 `standby` 和 `startRequiresWorkspace`，与 `capabilities` 同义。启动前请重读状态，兼容旧端时缺失值依次按假、真处理。只有获准会话才有 `sessionId`。`controlsTraffic` 表示后端能力，不能据此提交规则。Android 在执行前另行检查 VPN 授权、应用 UID 和设备条件。

每个操作对应一个 `POST /v1/<操作名>` 和同名 MCP 工具。客户端先生成 16–64 位随机 `operationId`，仅使用英文字母、数字、下划线和短横线。下面的会话 ID 为示意值，请使用本次 `capture_status` 返回的完整 ID。

| 操作 | 输入示例 |
| --- | --- |
| `capture_start` | `{"operationId":"a212e26378f741ab"}` |
| `capture_pause` | `{"operationId":"a212e26378f741ac","sessionId":"111111111111111111111111"}` |
| `capture_mark` | `{"operationId":"a212e26378f741ad","sessionId":"111111111111111111111111","label":"打开商品"}` |
| `capture_resume` | `{"operationId":"a212e26378f741ae","sessionId":"111111111111111111111111"}` |
| `capture_stop` | `{"operationId":"a212e26378f741af","sessionId":"111111111111111111111111"}` |
| `operations_get` | `{"operationId":"a212e26378f741ad"}` |

已受理操作返回 `operationId`、`action`、`state` 和 `status`。`pending` 表示等待手机执行，`succeeded` 和 `failed` 都是终态。成功打点还返回 `moment` 的 `ID`、`Label`、`At`。终态的 `status` 是当时的实际状态，最新状态须重新查询。示例为停止后恢复了防护。

```json
{
  "operationId": "a212e26378f741af",
  "action": "capture_stop",
  "state": "succeeded",
  "status": {
    "mode": "guard", "running": true, "capturePaused": false,
    "switching": false, "resumeGuard": false, "restoreFailed": false,
    "controlsTraffic": true, "workspaceVisible": false
  }
}
```

- 同次授权内，同 ID、同动作和同参数只执行一次，不同参数返回 `revision_conflict`。断线后先用 `operations_get` 查原 ID。找不到结果时先在手机核对，不自动重发。操作记录保留至撤销、过期或进程退出，每次授权最多 256 个，最后一个名额只用于停止。
- 请求阶段的 `busy` 表示有其他操作在执行或已达到授权上限。`stale_session` 表示目标已失效。无权访问的会话和其他客户端的操作返回 `not_found`。`needs_device_action` 可在提交时返回，也可在最终复核时成为失败原因。手机在 10 秒内未开始执行远程操作时，计划失效。
- `switch_failed` 表示切换未完成，`service_stopped` 表示服务在操作中被回收，`mark_limit` 表示本次标记已满。停止调试和恢复防护要分别核对，特别留意 `mode: off` 与 `restoreFailed: true`。撤销会取消尚未开始的计划。已经执行的资源切换继续完成清理，旧令牌无法再取结果。
- [Go 控制逻辑](../../engine/capture_control.go)在引擎锁内检查会话、等待项、授权及串行条件。释放锁后通过 JNI 通知[宿主协调器](../../app/src/main/java/dev/axiomcap/CaptureCoordinator.kt)。[手机授权界面](../../app/src/main/java/dev/axiomcap/CaptureActions.kt)负责系统对话框，[采集服务](../../app/src/main/java/dev/axiomcap/CaptureService.kt)申请并释放平台资源。切换期间展示上次生效状态，完成后才公布结果。HTTP 和 MCP 只映射明确定义的操作，内部计划 ID 及配置摘要不对外提供。

## 复验

```sh
(cd engine && go vet ./... && go test -race -count=1 -shuffle=on ./...)
(cd tools/axiom-mcp && go vet ./... && go test -race -count=1 ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class \
  'dev.axiomcap.RemoteReadTest,dev.axiomcap.CaptureControlsTest,dev.axiomcap.ObserverTest#readOnlySubscriptionAndStop,dev.axiomcap.ObserverTest#unavailableSubscriptionDoesNotStartVpnOrReplaceSession,dev.axiomcap.ObserverTest#managedProcessClosesOnFailedStartAndOnStop,dev.axiomcap.CaptureAppsTest#unavailableMembersCannotSilentlyWidenCapture,dev.axiomcap.CaptureAppsTest#rulesAndSessionScopeStayIndependentFromGuardAndGroupEdits,dev.axiomcap.WorkspaceTest#stopKeepsTrafficAndFiltersUntilNewCapture,dev.axiomcap.WorkspaceTest#captureAndGuardHaveIndependentScopesAndRules,dev.axiomcap.CoreReadTest' \
  dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

只在隔离的测试设备运行插桩。部分用例临时修改抓包设置并恢复，需保证没有正在使用的采集和防护。另有两项[VPN 用例](../../app/src/androidTest/java/dev/axiomcap/CaptureVpnTest.kt)只在指定参数时运行。安装 NetLab 后，在未授予 VPN 权限时运行第一条，在已有授权、没有其他 VPN 和设备增强时运行第二条。

```sh
adb -s "$ANDROID_SERIAL" shell am instrument -w -e controlVpn denied -e class 'dev.axiomcap.CaptureVpnTest#cannotStartWithoutPermission' dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$ANDROID_SERIAL" shell am instrument -w -e controlVpn allowed -e class 'dev.axiomcap.CaptureVpnTest#guardSurvivesFailureAndReturnsAfterNotificationStop' dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

## 阶段 3 当时的结果与边界

| 环境 | 实测结果 |
| --- | --- |
| macOS arm64，Go 1.26.5 | 引擎与 MCP 模块通过 vet 和竞态测试。[控制测试](../../engine/capture_control_test.go)覆盖同一会话的竞争、重复 ID、撤销、二次检查等待项、未授权配置、切换期间的可见状态和防护回退。 |
| Android 构建 | Debug、Release、测试 APK 及 5 个单元测试通过。Debug Lint 无错误，5 条依赖版本提示。跳过独立的 `buildZygisk`。 |
| Android 15 API 35 真机、Android 12 API 31 arm64 模拟器 | 上述 24 项插桩各通过一轮。[回环用例](../../app/src/androidTest/java/dev/axiomcap/RemoteReadTest.kt)使用本机观察样例。验证前台两次启动、退到后台后暂停和继续、冻结列表、打点去重、停采、后台启动被拒、配置变更、启动失败、关闭远程以及单独停止服务。真机系统限制测试进程从后台拉起 Activity 时，使用 ADB 显式启动同一主界面。 |
| Android 12 隔离模拟器，NetLab 单应用范围 | 两项 VPN 用例均通过。缺少系统授权时未开始。已授权时建立防护，旁路连接失败仍保留防护。切入调试后通过通知打点和停止，恢复防护。旧通知未操作后续会话。直接触发 `onRevoke` 回调验证资源释放和恢复失败报告。 |
| macOS Edge 159 无头浏览器与本机 MCP stdio，经 ADB 连接 Android 15 | 临时测试驱动在手机界面分别批准网页和 MCP。网页开始抓包、暂停、打点。丢弃成功打点的 HTTP 响应，重连按原 ID 查回结果，手机只有一个同名标记。MCP 继续同一会话、打点并停止。核对了两条标记、两个客户端的状态和旁路连接关闭。使用本机 SDK 协议客户端，未连接云端模型。 |

本轮未在真机改变系统 VPN 授权，未验证系统设置中撤权的完整流程、Root 后端的实际切换、长时锁屏、进程回收后重新连接或功耗。服务销毁测试只停止采集服务，保留应用进程。前台二次启动不计入独立待命验收。
