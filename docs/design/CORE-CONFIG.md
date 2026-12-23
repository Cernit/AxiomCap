# 阶段 4A · 下次抓包设置与复验

[重构方案](CORE-REFACTOR.md) · [配对和端口转发](CORE-REMOTE.md) · [采集控制](CORE-CONTROL.md) · [OpenAPI](remote-v1.yaml) · [验收矩阵](CORE-VALIDATION.md)

基于 `2f45f31`。手机、网页和 MCP 可以查看下次抓包的应用范围、常用分组、单次存储上限与单侧正文上限。手机上的应用选择器、分组和存储界面保留原操作。远程仍使用可信电脑上的 ADB 回环转发，默认不共享配置。

## 在网页修改，再用 MCP 核对

1. 在独立测试设备打开「工具 → 远程连接 → 开启 30 分钟」，按[配对说明](CORE-REMOTE.md#用商城样例核对网页和-mcp)转发同一端口，分别核对网页和 MCP 的六位码。无需开始采集、导入文件或选择会话。
2. 给网页勾选「查看下次抓包设置」和「申请修改抓包设置」。给 MCP 仅勾选查看。设置包含包名和组名，使用云端模型前请确认这些信息可以披露。两端均无需授权采集控制。
3. 在网页展开「下次抓包设置」，选择设备上可见的测试应用，每行填一个包名。可添加分组、上移调整顺序、选用或移除。将单次存储改为 512 MiB，单侧正文改为 2048 KiB，点「预览变更」。核对新值后点「提交手机确认」。
4. 手机在该网页客户端下点「核对设置变更」。检查应用名单、将保留的完整分组与配额，再点「保存到下次抓包」。拒绝或超时均不保存。网页会在等待时轮询结果。此时改动不会启动、停止或切换采集。
5. 在 MCP 调用 `config_get`，核对相同的 `savedRevision`、目标、分组顺序和配额。结束远程，重启测试设备，再次配对读取。此前的令牌、草稿和确认失效，已保存配置保留。需要恢复测试前配置时，先读取最新版本，按同样流程核对后保存。

## 授权与请求

`capabilities.operations` 列出本端操作。仅授权查看时只有 `config_get` 这一项配置操作，申请修改另加 `config_preview` 和 `config_apply`。记录读取、采集状态、启停权限分别检查。开始操作仍只接受手机批准的配置摘要。目标或配额改变后，旧摘要不能用于启动不同的配置。

| 操作 | 输入 | 结果 |
| --- | --- | --- |
| `config_get` | `{}` | 返回 `config`、`savedRevision` 和本授权最近一次 `change`（若有）。另获状态权限且可以核对当前运行中的调试抓包时，返回该次启动时的 `effectiveRevision`。缺字段无法判断是否正在采集 |
| `config_preview` | `expectedRevision` 和 `patch` | 规范化并校验，生成本端两分钟内有效的 `confirmationId`。实际截止时间不晚于授权到期。新预览替换旧预览，待手机确认或写入时返回 `busy` |
| `config_apply` | 与预览完全一致的 `expectedRevision` 和 `confirmationId` | 请求手机确认，不接收新的参数或批准标志。重复请求只返回原有进度。断线后先用 `config_get` 核对同一确认 ID，无法查证时勿自动重发 |

例如，先把下例的版本替换为实际的 `savedRevision`，再调用 `config_preview`。示例包名仅为示意，手机在保存目标时检查应用和 UID。分组仅存名单，选择后复制，改组不会改变已选目标。

```json
{
  "expectedRevision": "0123456789abcdef01234567",
  "patch": {
    "target": {"mode": "include", "packages": ["dev.example.shop"]},
    "groups": [{"name": "商城", "packages": ["dev.example.shop"]}],
    "recording": {"budgetMiB": 512, "bodyKiB": 2048}
  }
}
```

检查返回的 `change.patch`，再将 `change.expectedRevision` 与 `change.confirmationId` 原样用于 `config_apply`。

```json
{
  "expectedRevision": "0123456789abcdef01234567",
  "confirmationId": "fedcba9876543210fedcba98"
}
```

- 每次只提交变动字段。指定或排除模式要求非空名单，全部模式须显式传 `{"mode":"all","packages":[]}`。包名不得重复或包含 AxiomCap。分组按顺序整体替换，空数组会清空分组。配额须同时指定两项，允许值以 [OpenAPI](remote-v1.yaml) 为准。请求最多 4096 字节，配置超过 96 KiB 时远程返回 `unsupported_scope`，保留本机管理。
- `preview` 只生成预览，`pending` 等待手机处理，`saving` 正在执行。仅 `saved` 表示写入成功。`change.savedRevision` 是此次成功产生的版本，顶层 `savedRevision` 是读取时的最新版本。遇到 `rejected`、`failed`、`expired` 或 `conflict` 时核对手机和最新配置。
- 基础版本过旧返回 `revision_conflict`。过期、已被替换或不属于该授权的确认返回 `confirmation_expired`。手机批准前再次核对授权、确认和基础版本。授权撤销使未执行的确认失效。手机已批准并进入写入阶段的操作会收尾。
- 修改配置和开始抓包共用互斥检查。当前抓包继续使用启动时的目标与记录上限。日常防护、后端、HTTPS 策略、规则、脚本、插件、文件路径及设备权限不进入这三个操作。

## 旧偏好和写入失败

[Android 适配器](../../app/src/main/java/dev/axiomcap/WorkspaceSettings.kt)只向 [Go 配置包](../../engine/internal/workspace/)传入相关旧键。首次启动时将旧单应用 `target` 独立固化为缺失的 `guardTarget`。损坏的防护目标须在手机重选。旧多应用 `captureApps` 与非空 `target` 互斥，损坏时使用不可启动的空指定名单。分组按原顺序保留有效项，同名取第一组。非法配额按字段恢复原默认值。其他偏好沿用旧路径。

[Go 控制器](../../engine/workspace.go)按同一基础版本生成写入计划，每次仅允许一个写入方。Android 继续使用原 `workspace` 键格式，在一次 `commit()` 中写入涉及的字段和 `workspaceRevision`。只有提交成功才发布新版本。提交失败时尝试恢复涉及的偏好键，Go 和手机保留原配置，远程报告失败。持续存储故障下仍须修复设备并重启核查。本次没有切换存储格式或建立第二份配置库。

## 复验命令

在无既有采集、待命或编辑操作的隔离设备执行。将 `ANDROID_SERIAL` 设为测试设备序列号。以下命令跳过独立的 Zygisk 构建。

```sh
(cd engine && go vet ./... && go test -race -count=1 -shuffle=on ./...)
(cd tools/axiom-mcp && go vet ./... && go test -race -count=1 ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
cases='dev.axiomcap.WorkspaceSettingsTest,dev.axiomcap.CaptureAppsTest'
cases="$cases,dev.axiomcap.WorkspaceTest#httpsAndRecordingOptionsAreScopedToDebugCapture"
cases="$cases,dev.axiomcap.WorkspaceTest#captureAndGuardHaveIndependentScopesAndRules"
cases="$cases,dev.axiomcap.WorkspaceTest#settingsRequiresPickerConfirmationAndUnifiesHomeNavigation"
cases="$cases,dev.axiomcap.ObserverTest#observerPickerSupportsAnyAppAndAllAppsWithoutManualSubscription"
cases="$cases,dev.axiomcap.ObserverTest#unavailableSubscriptionDoesNotStartVpnOrReplaceSession"
cases="$cases,dev.axiomcap.RemoteReadTest,dev.axiomcap.CaptureControlsTest,dev.axiomcap.CoreReadTest"
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class "$cases" dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

[配置接口测试](../../engine/workspace_test.go)覆盖越权、反复提交、两端冲突、写入失败、过期、撤销、生效版本、启动与写入互斥以及超大配置的本机编辑。[Android 测试](../../app/src/androidTest/java/dev/axiomcap/WorkspaceSettingsTest.kt)模拟偏好内存已变化但提交失败，以及恢复提交也失败的情况，另经实际回环 HTTP 和 JNI 测试一轮分组保存及还原。[MCP 测试](../../tools/axiom-mcp/main_test.go)覆盖空数组、空值、字段限制和工具副作用标记。

## 本次结果与边界

2026-12-23 至 24 日，基于本轮工作区复验。

| 环境 | 结果 |
| --- | --- |
| Go 与接口 | 引擎和 MCP 的 `go vet`、竞态测试通过，MCP 构建成功。检查了 OpenAPI 的 21 个路径、引用和配置请求及响应样例。 |
| Android 构建 | Debug、测试 APK 和未签名 Release 构建成功，5 项单元测试通过。Lint 为 0 错误、2 项警告，分别提示 Gradle 更新及使用 KTX。恢复旧偏好时需要读取 `commit()` 结果，保留原生编辑器。 |
| Android 12 API 31、Android 17 API 37 模拟器 | 上述 31 项插桩各通过一轮。覆盖选择和分组、采集中变更下次目标和配额、日常防护隔离、远程授权、控制与读取。 |
| Android 15 API 35 真机 | 以独立应用 ID 运行 `WorkspaceSettingsTest`，两轮各 2 项通过。检查原应用的目标、分组、防护目标和后端未变，已移除临时应用及测试包。 |
| Edge 159 与 Android 17 模拟器 | 网页选择系统设置应用、调整两个分组的顺序并提交 512 MiB / 2048 KiB 配额。手机确认后重启应用，以只读权限重新配对，核对保存版本、表单值及禁用的编辑控件。 |
| 整机重启与 MCP 1.7.0 | 重启同一模拟器，确认系统启动 ID 已变化。MCP 重新配对后读取的完整版本号与重启前保存的版本一致，目标、分组顺序和配额均保留。MCP 再申请调换分组并改为 256 MiB / 1024 KiB。手机确认后读回新版本，目标未变。 |

写失败由测试替身模拟，未实际填满设备存储。MCP 使用本地标准输入输出客户端，未连接云端模型。测试范围限于本轮迁移的配置，未验证其他配置域的迁移、插件加载期间的顺序恢复或 Zygisk 构建。
