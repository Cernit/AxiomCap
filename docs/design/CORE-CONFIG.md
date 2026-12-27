# 阶段 4 · 跨端配置与复验

[重构方案](CORE-REFACTOR.md) · [配对和端口转发](CORE-REMOTE.md) · [采集控制](CORE-CONTROL.md) · [OpenAPI](remote-v1.yaml) · [验收矩阵](CORE-VALIDATION.md)

## 阶段 4B · 配置域与生效时机

[配对](CORE-REMOTE.md)后，各客户端都可以读取或编辑下表中的配置。规则、搜索词、脚本及改包表单可能含有业务数据、请求头或正文。请只在可信电脑上配置。保存分为预览和提交，手机自动校验并写入。

| `domain` | 可编辑字段 | 保存后的行为 |
| --- | --- | --- |
| 省略 | `target`、`groups`、`recording` | 保持 4A 契约。目标和配额用于下次抓包，分组复制后互相独立 |
| `backend` | `backend` 取 `vpn`、`tproxy`、`ecapture` | 下次启动时选择后端。运行中及将要恢复的防护继续用原后端。不会调用 Root 或申请系统权限 |
| `https` | `httpsPolicy` 含 `Bypass`、`Only`、`Exclude` | 只影响调试抓包中 VPN 或 Root 代理的后续连接。域名合计最多 128 条，排除优先。损坏的旧策略按全部透传处理 |
| `rules` | `rules` 按顺序替换全部持久规则 | 调试模式只更新请求和响应断点，保留临时拦截。防护只更新不依赖 HTTP 字段的放行与阻断。旁路不应用规则 |
| `analysis` | `scope`、`presets` | 范围立即用于显示筛选。预设仅保存条件，应用时重新搜索，不写命中 ID、时间标记、摘录或选中项 |
| `extensions` | `scripts`、`rewriteOrder` | 最多 16 个脚本或改包表单。对 VPN 或 Root 调试模式的后续匹配生效。停用项保留顺序。请求与响应各自按优先级选择首个匹配项 |
| `sources` | `sources`，每项含 `url`、`key`，可加 `refresh: true` | 最多 8 个 HTTPS 目录。新增、更换公钥或刷新时，由手机联网并核验签名和版本。失败保留原目录。安装、替换与授权仍须在手机另行确认 |
| `display` | `appearance` 取 `SYSTEM`、`LIGHT`、`DARK`，以及 `compactRows`、`showRate`、`floatingControls`、`pendingAlerts` | 保存后手机界面更新。开启悬浮窗、断点通知前需要对应 Android 权限 |
| `observer` | `autoObserver`、`observerPort` | 下次旁路采集生效。手动订阅使用手机本机的 1 至 65535 端口 |
| `guard` | `guardTarget` | 独立于抓包，传包名或显式空字符串选择全部应用。正在防护或待恢复时不可修改 |
| `standby` | `standby` | 控制已开启远程连接的普通前台待命。无法打开远程连接或授予通知权限 |

保存失败时检查 `change.blocker`。`needs_device_action` 表示需要手机上的授权或设备处理。设备权限、系统证书与密钥、悬浮窗位置保留在手机。网络模拟及临时规则随会话结束而失效。

[已安装插件](CORE-MCP.md)按插件库版本单独保存。`plugins_list` 可选 `includeSettings`，`plugin_configure` 支持更改作用范围、表单设置、停用或上移。省略的设置值保留，提交 `scope` 时替换整个范围。修改设置会停用插件，重新启用时须在手机确认权限。

### 从网页保存脚本，再从 MCP 调序

1. 在独立测试机开启远程并完成一次配对。先保持采集关闭。
2. 展开网页「手机设置」，选择「脚本与改写顺序」。添加两个请求脚本，填入不同名称和示例代码 `console.log("test")`，保持停用。预览并提交。等待保存完成后将第二项上移并再次提交。
3. 用 `config_get` 读取 `{"domain":"extensions"}`，记下完整的 `savedRevision`、脚本 ID 和 `rewriteOrder.request`。重启测试设备后重新打开远程。用 MCP 读取同一域，确认版本号、两个脚本及顺序相同。
4. 在 `capabilities.configDomains` 中核对 `extensions`。下面的预览以两个请求脚本为例，须换成实读版本与键，并保留所有需要的插件位置。

```json
{
  "domain": "extensions",
  "expectedRevision": "0123456789abcdef01234567",
  "patch": {
    "rewriteOrder": {
      "request": ["script:first", "script:second"],
      "response": []
    }
  }
}
```

5. 核对返回的 `change.patch` 后，以 `change.expectedRevision` 和 `change.confirmationId` 两个字段调用 `config_apply`。再次读取同一域核对结果。只有 `change.state == "saved"` 表示写盘成功。用旧版本提交预览应返回 `revision_conflict`。
6. 新增或改动脚本时须先保存停用版。再次读取该域，在完整脚本数组中仅切换 `Enabled`，再次预览并提交。快速改包表单的 `PacketPlugin` 和按规则改写的 `Changes` 由 Go 重新生成代码，不能附带不同的可执行内容。目录尚未加载时会保留未知插件位置，显式调序返回 `busy`。

### 配置边界与恢复

- 每个域独立核对版本。一次只提交一个域，数组整体替换。每台电脑同时保留一份预览，新预览替换未提交的预览。写入过程中不能替换。断线后在原域用 `config_get` 查询。预览过期、配对解除或版本冲突时，未开始的写入将失效。
- 所有域的 `config_preview` 请求和可远程编辑的单域配置各限 1 MiB。超大配置留在本机管理。MCP 只转发有类型的公开字段。签名目录的缓存、摘要、文件位置与原始引擎命令不对外共享。
- [Go](../../engine/workspace.go) 在锁外完成[条件验证](../../engine/workspace_domains.go)和[脚本检查](../../engine/workspace_extensions.go)，再次核对版本后保留不可变计划。Android 使用原 `workspace`、`analysis`、`javascript`、`pluginCatalogs`，把变动键和对应的 `<domain>Revision` 一次提交。读取时不批量重写旧偏好。提交失败只恢复涉及的键，恢复也失败时提示检查存储并重启核对。
- 成功后在引擎锁内更新[当前模式所需字段](../../engine/workspace_runtime.go)。`savedRevision` 反映落盘结果，`effectiveRevision` 反映该域在当前模式实际采用的版本。分析及订阅可直接核对，其他域仅在可以确定当前版本时提供。缺少该字段不能推断停采。下次启动默认使用最新已保存配置。[`capture_start`](CORE-CONTROL.md) 只使用已保存的设置。调整范围需先保存目标并核对版本，再用 `capture_preflight` 检查。当前会话的实际范围用 `capture_status` 核对。
- 规则预览在手机批量提交最多 500 个样本，使用执行匹配器规范化域名、方法、IP 和路径。缺少必要字段时显示无法判定。样本不保存在远程预览中。

### 复验记录

> 下文保留当时的验证结果。旧版分项授权和限时连接流程已移除。当前使用方法见[远程连接](CORE-REMOTE.md)。

2026-12-24 使用独立应用 ID 复验。Edge 逐项预览六个新增域，保存两个停用脚本并调序。跨端核对期间没有开启采集或运行示例脚本。MCP 1.8.0 使用本地 stdio 客户端，未连接云端模型。

| 环境 | 结果 |
| --- | --- |
| Android 15 API 35 真机 | 13 项插桩通过。冷启动应用后，MCP 读回网页保存的完整版本号和顺序，未获授权的规则读取被拒绝。重新配对并授权修改后，MCP 调序，经手机确认读回新版本。原应用保留，临时应用和测试包已移除。 |
| Android 12 API 31 模拟器 | 47 项插桩通过。另做整机重启，核对系统启动 ID 已变化。重新配对后，MCP 读回的完整版本号与重启前网页保存的一致，顺序仍为第二项、第一项。手机确认再次调序后，旧版本预览返回 `revision_conflict`。 |
| Go 和接口 | 引擎与 MCP 的 `go vet` 和竞态测试通过，MCP 构建成功。检查了 OpenAPI 的 21 个操作、引用和 7 类配置的请求及响应样例。 |
| Android 构建 | Debug、测试 APK 和未签名 Release 构建成功，5 项单元测试通过。Lint 为 0 错误、6 项警告，其中 5 项提示版本更新，1 项建议使用 KTX。偏好回退需要检查 `commit()` 的返回值。 |

[Go 测试](../../engine/workspace_domains_test.go)覆盖旧偏好、跨域隔离、授权与冲突、写失败、当前防护、临时规则、旁路、插件加载与密钥更换。[Android 配置测试](../../app/src/androidTest/java/dev/axiomcap/WorkspaceDomainsTest.kt)经真实 JNI 和本机 HTTP 走完提交与旧格式重读。运行下方 4A 构建和安装命令后，可按以下列表复跑 47 项用例。

```sh
cases='dev.axiomcap.WorkspaceSettingsTest,dev.axiomcap.WorkspaceDomainsTest,dev.axiomcap.CaptureAppsTest'
cases="$cases,dev.axiomcap.WorkspaceTest#httpsAndRecordingOptionsAreScopedToDebugCapture"
cases="$cases,dev.axiomcap.WorkspaceTest#captureAndGuardHaveIndependentScopesAndRules"
cases="$cases,dev.axiomcap.WorkspaceTest#guardKeepsPathRuleEnabledButSuspended"
cases="$cases,dev.axiomcap.ReviewTest#scopeMatchesAuthorityAndEscapedSegmentsOnly"
cases="$cases,dev.axiomcap.ReviewTest#negativeSearchAndFilterPresetsRetainOnlyCriteria"
cases="$cases,dev.axiomcap.ReviewTest#scopePresetsDirectoryAndPausePreserveSource"
cases="$cases,dev.axiomcap.ScriptTest,dev.axiomcap.PluginTest#mixedRewriteOrderAndCoverage"
cases="$cases,dev.axiomcap.PluginTest#signedSubscriptionValidatesBeforeInstall"
cases="$cases,dev.axiomcap.PluginTest#packageSavedScriptKeepsOriginalAndRequiresPermission"
cases="$cases,dev.axiomcap.RemoteReadTest,dev.axiomcap.CaptureControlsTest,dev.axiomcap.CoreReadTest"
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class "$cases" dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

签名订阅使用固定签名样例和替代下载函数，未连接第三方目录。磁盘故障由测试替身模拟。真机系统限制插桩直接启动 Activity，界面回归使用 Android 12 API 31 模拟器。整机重启仅在模拟器上进行。独立 Zygisk 构建不在本轮范围。

## 阶段 4A · 下次抓包设置（原验证记录）

基于 `2f45f31`。手机、网页和 MCP 可以查看下次抓包的应用范围、常用分组、单次存储上限与单侧正文上限。手机上的应用选择器、分组和存储界面保留原操作。以下原验证使用可信电脑上的 ADB 回环转发，默认不共享配置。

### 在网页修改，再用 MCP 核对

1. 在独立测试设备打开「工具 → 远程连接 → 开启 30 分钟」，按[配对说明](CORE-REMOTE.md#用商城样例核对网页和-mcp)转发同一端口，分别核对网页和 MCP 的六位码。无需开始采集、导入文件或选择会话。
2. 给网页勾选「查看下次抓包设置」和「申请修改抓包设置」。给 MCP 仅勾选查看。设置包含包名和组名，使用云端模型前请确认这些信息可以披露。两端均无需授权采集控制。
3. 在网页展开「手机设置」并选择「下次抓包设置」，选择设备上可见的测试应用，每行填一个包名。可添加分组、上移调整顺序、选用或移除。将单次存储改为 512 MiB，单侧正文改为 2048 KiB，点「预览变更」。核对新值后点「提交手机确认」。
4. 手机在该网页客户端下点「核对设置变更」。检查应用名单、将保留的完整分组与配额，再点「保存到下次抓包」。拒绝或超时均不保存。网页会在等待时轮询结果。此时改动不会启动、停止或切换采集。
5. 在 MCP 调用 `config_get`，核对相同的 `savedRevision`、目标、分组顺序和配额。结束远程，重启测试设备，再次配对读取。此前的令牌、草稿和确认失效，已保存配置保留。需要恢复测试前配置时，先读取最新版本，按同样流程核对后保存。

### 授权与请求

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

### 旧偏好和写入失败

[Android 适配器](../../app/src/main/java/dev/axiomcap/WorkspaceSettings.kt)只向 [Go 配置包](../../engine/internal/workspace/)传入相关旧键。首次启动时将旧单应用 `target` 独立固化为缺失的 `guardTarget`。损坏的防护目标须在手机重选。旧多应用 `captureApps` 与非空 `target` 互斥，损坏时使用不可启动的空指定名单。分组按原顺序保留有效项，同名取第一组。非法配额按字段恢复原默认值。其他偏好沿用旧路径。

[Go 控制器](../../engine/workspace.go)按同一基础版本生成写入计划，每次仅允许一个写入方。Android 继续使用原 `workspace` 键格式，在一次 `commit()` 中写入涉及的字段和 `workspaceRevision`。只有提交成功才发布新版本。提交失败时尝试恢复涉及的偏好键，Go 和手机保留原配置，远程报告失败。持续存储故障下仍须修复设备并重启核查。本次没有切换存储格式或建立第二份配置库。

### 复验命令

在无既有采集、待命或编辑操作的隔离设备执行。将 `ANDROID_SERIAL` 设为测试设备序列号。以下命令跳过独立的 Zygisk 构建。

```sh
(cd engine && go vet ./... && go test -race -count=1 -shuffle=on ./...)
(cd tools/axiomcap-mcp && go vet ./... && go test -race -count=1 ./...)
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

[配置接口测试](../../engine/workspace_test.go)覆盖越权、反复提交、两端冲突、写入失败、过期、撤销、生效版本、启动与写入互斥以及超大配置的本机编辑。[Android 测试](../../app/src/androidTest/java/dev/axiomcap/WorkspaceSettingsTest.kt)模拟偏好内存已变化但提交失败，以及恢复提交也失败的情况，另经实际回环 HTTP 和 JNI 测试一轮分组保存及还原。[MCP 测试](../../tools/axiomcap-mcp/main_test.go)覆盖空数组、空值、字段限制和工具副作用标记。

### 本次结果与边界

2026-12-23 至 24 日，基于本轮工作区复验。

| 环境 | 结果 |
| --- | --- |
| Go 与接口 | 引擎和 MCP 的 `go vet`、竞态测试通过，MCP 构建成功。检查了 OpenAPI 的 21 个路径、引用和配置请求及响应样例。 |
| Android 构建 | Debug、测试 APK 和未签名 Release 构建成功，5 项单元测试通过。Lint 为 0 错误、2 项警告，分别提示 Gradle 更新及使用 KTX。恢复旧偏好时需要读取 `commit()` 结果，保留原生编辑器。 |
| Android 12 API 31、Android 17 API 37 模拟器 | 上述 31 项插桩各通过一轮。覆盖选择和分组、采集中变更下次目标和配额、日常防护隔离、远程授权、控制与读取。 |
| Android 15 API 35 真机 | 以独立应用 ID 运行 `WorkspaceSettingsTest`，两轮各 2 项通过。检查原应用的目标、分组、防护目标和后端未变，已移除临时应用及测试包。 |
| Edge 159 与 Android 17 模拟器 | 网页选择系统设置应用、调整两个分组的顺序并提交 512 MiB / 2048 KiB 配额。手机确认后重启应用，以只读权限重新配对，核对保存版本、表单值及禁用的编辑控件。 |
| 整机重启与 MCP 1.7.0 | 重启同一模拟器，确认系统启动 ID 已变化。MCP 重新配对后读取的完整版本号与重启前保存的版本一致，目标、分组顺序和配额均保留。MCP 再申请调换分组并改为 256 MiB / 1024 KiB。手机确认后读回新版本，目标未变。 |

写失败由测试替身模拟，未实际填满设备存储。MCP 使用本地标准输入输出客户端，未连接云端模型。4A 测试范围限于当时迁移的配置，未验证其他配置域的迁移、插件加载期间的顺序恢复或 Zygisk 构建。
