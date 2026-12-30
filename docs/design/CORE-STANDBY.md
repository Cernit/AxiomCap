# 阶段 3.1 · Android 独立远程待命

[重构总方案](CORE-REFACTOR.md) · [配对与端口转发](CORE-REMOTE.md) · [采集控制](CORE-CONTROL.md) · [OpenAPI](remote-v1.yaml) · [验收矩阵](CORE-VALIDATION.md)

手机开启待命后，未采集和停采期间都可以保留远程服务。ADB 回环和[局域网 HTTPS](CORE-LAN.md)沿用同一待命机制，网页和 MCP 共用电脑配对。

## 手机上的两个开关

远程监听默认关闭，必须在手机选择连接方式并手动开启。此时默认请求普通待命，已明确关闭的偏好继续生效。Root 增强默认关闭。切换保活不会重置端口或配对。

| 选项 | 开启 | 关闭 |
| --- | --- | --- |
| 待命保活 | 远程开启时请求前台服务。需允许待命通知。通知未授权时仍可使用普通远程连接 | 结束待命服务。保留配对和本机采集。系统可能冻结后台进程，连接仍可用且系统允许时可尝试启动 |
| Root 增强保活 | 在手机确认后为 AxiomCap 添加系统电池优化豁免。可能增加耗电，关闭远程或设备重启后仍可生效 | 仅移除由本开关添加的豁免。普通待命、采集和授权保持原状 |

在「工具 → 远程连接/AI」展开「环境检查」，可查看以下项目。

- **本地 VPN 授权**只显示本应用的授权状态，展开和回到前台时刷新。此处不申请授权、不切换 VPN，也不启动抓包。未授权时，可在手机使用本地 VPN 开始抓包，按系统提示授权。
- **Root 检查**只查看设备上是否有应用可见的 `su` 文件，不执行 `su` 或申请 Root 权限。检测到文件不表示应用已获授权。未检测到也不影响普通远程连接、待命或本地 VPN。
- **后台运行状态**包括电池优化、后台限制、低功耗待机及可用的上次进程退出记录。

上次退出可能发生在其他使用场景。已由用户或系统豁免时，Root 开关不接管该设置，可点「电池优化」前往系统管理。未获得 Root、执行超时或验证失败时，按页面提示核对实际状态。关闭失败时仍可能保留豁免。

待命通知点按后打开管理页，通知中的「关闭远程」结束监听和待命，保留配对。采集通知控制当前采集。停止抓包不影响待命。若从系统任务管理器停止整个应用，两个服务都可能结束。进程重新启动后需要手动开启远程，已配对电脑可直接重连。

## 实现和协议

1. [RemoteAccess](../../app/src/main/java/dev/axiomcap/RemoteAccess.kt) 管理本机操作。[Go 监听器](../../engine/remote.go)为每次开启分配只在宿主内部使用的窗口 ID。Android 用新的请求 ID 校验服务启动和关闭通知，延迟到达的旧操作不能关闭新窗口。
2. [RemoteStandbyService](../../app/src/main/java/dev/axiomcap/RemoteStandbyService.kt) 是主进程内的非导出前台服务，返回 `START_NOT_STICKY`，与 [CaptureService](../../app/src/main/java/dev/axiomcap/CaptureService.kt) 共用一份 Go 引擎。待命本身不建立 VPN，不启动采集、不持有常驻 Root 进程或唤醒锁。等待局域网恢复时保留待命服务及通知。手动关闭或意外关闭监听时经 JNI 通知 Android 重读当前状态。意外销毁待命服务时关闭对应远程连接。
3. [StandbyPowerManager](../../app/src/main/java/dev/axiomcap/StandbyPowerManager.kt) 仅允许对本应用执行固定的添加或移除电池豁免操作，用系统 API 复核结果。电池豁免与抓包授权分开管理。网页和 MCP 按手机保存的配置启动抓包，Root 透明代理在实际启动时检查应用的 Root 授权。VPN 仍需已有授权且没有其他 VPN。
4. [Go 控制器](../../engine/capture_control.go)在提交和执行前分别检查宿主条件、会话、等待项和操作 ID。启动后已配对电脑可直接查看新记录。断线后按原 ID 查询结果。

`capabilities` 与 `capture_status` 返回以下动态字段。开始抓包仍取决于设备空闲状态、系统授权和手机已保存的配置。`workspaceVisible` 表示手机工作区实际可见性。

| standby | startRequiresWorkspace | 客户端行为 |
| --- | --- | --- |
| false | true | 无独立待命，要求工作区可见。缺字段的旧服务也按此处理 |
| false | false | 普通连接还可达，可尝试后台启动，未提供独立保活 |
| true | true | 待命中，系统限制后台启动或本次后台启动已遭拒。仍可查询和控制现有抓包 |
| true | false | 可尝试后台启动。系统仍可能拒绝，须核对操作终态 |

先调用 [`capture_preflight`](CORE-CONTROL.md) 核对本次目标、权限和后台条件。若系统拒绝从后台启动，当前连接会更新 `startRequiresWorkspace`。返回工作区时重新检查。网络中断时先用原操作 ID 查询结果，避免重复启动。

[前台服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types)使用单独声明用途的 `specialUse`。发布前需按分发渠道核对用途要求。[后台启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)、[Doze](https://developer.android.com/training/monitoring-device-state/doze-standby) 和 [Low Power Standby](https://developer.android.com/reference/android/os/PowerManager#isLowPowerStandbyEnabled()) 需分别检查。电池豁免无法保证设备始终可达。

## 复验方法

在没有采集和其他远程连接的隔离设备执行。启用待命测试前先允许通知。关闭通知时正向待命测试会跳过。环境没有 Root 时仍可测试普通待命。

```sh
(cd engine && go vet ./... && go test -race -count=1 -shuffle=on ./...)
(cd tools/axiomcap-mcp && go vet ./... && go test -race -count=1 ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class 'dev.axiomcap.RemoteReadTest,dev.axiomcap.StandbyPowerTest,dev.axiomcap.CaptureControlsTest' dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

仅在无既有豁免的可丢弃模拟器上，额外传入 `-e standbyPower isolated` 运行 [电池豁免往返测试](../../app/src/androidTest/java/dev/axiomcap/StandbyPowerTest.kt)。该测试用插桩 shell 临时改变本应用的系统设置，结束后移除测试豁免，不验证真实 Root 管理器授权。

外部复验时先在手机准备允许远程启动的配置，按[采集控制](CORE-CONTROL.md)完成配对，开启待命。未采集时关闭工作区，熄屏等待两分钟，读状态并启动、停止，再等两分钟重复一次。核对两轮会话 ID 不同、工作区始终不可见、停采后仅剩待命通知。另测关闭远程保留采集、关闭保活保留连接、旧通知、服务中断及解除配对。记录充电状态，单独测试深度休眠、长时间锁屏和功耗。

## 一次配对版本复验

在 Android 12 的隔离模拟器上运行 [LifetimeTest.realDeadline](../../tools/phase7/app/LifetimeTest.kt)，使用普通待命和只针对测试 NetLab 的 VPN，未启用电池优化豁免。

| 熄屏后的检查点 | 实测结果 |
| --- | --- |
| 约 10 分钟 | 工作区不可见，使用原配对启动并停止抓包。停采后保留待命通知 |
| 约 20 分钟 | 从同一台电脑再次启动，产生新会话 |
| 超过 30 分钟 | 原监听和抓包仍在。关闭远程保留抓包。重新打开后无需配对，旧游标失效 |

用例耗时 1,802 秒。检查点均处于锁屏状态，未进入深度 Doze。结果不代表真机厂商后台策略或实际电池消耗。

## 本次结果与边界

下方为阶段 3.1 的历史结果。旧的 30 分钟监听期限已经移除。后续的 [VPN 后台启停、长时到期和失效清理](CORE-DEVICE.md#后台与到期)单独列出，包含待命在服务启动前被取消的回归测试。

| 环境 | 实测结果 |
| --- | --- |
| macOS arm64，Go 1.26.5 | 引擎和 MCP 通过 vet、竞态测试。[控制测试](../../engine/capture_control_test.go)覆盖待命开关、两轮启停、执行前失去待命、VPN 未授权、旧窗口和错误输入。[监听测试](../../engine/remote_test.go)将计时器提前触发，核对到期撤销和待命状态清除。 |
| Android 构建 | Debug、Release、测试 APK、5 个单元测试通过。Debug Lint 无错误，5 条依赖更新提示。跳过独立的 `buildZygisk`。 |
| Android 12 API 31 与 Android 17 API 37 模拟器 | 两台各通过 28 项插桩测试，含[阶段 3 回归用例](CORE-CONTROL.md)。[远程测试](../../app/src/androidTest/java/dev/axiomcap/RemoteReadTest.kt)涵盖关闭 Activity 后两轮启动、停采后继续待命、关闭远程保留采集、旧通知和启动降级。使用插桩 shell 验证电池豁免添加、移除和保护已有设置。API 37 另测通知权限缺失，普通连接可用，未启动待命服务，手机显示原因。 |
| Android 17 模拟器，外部 ADB 客户端 | 未开 Root 增强。通过手机界面批准后回到桌面，模拟断电、熄屏。等待两分钟启动并停止手动旁路样例，再等待两分钟执行第二轮。两轮均成功，会话 ID 不同，全程 `workspaceVisible=false`，停采后 `standby=true`。使用回环 HTTP 和 MCP 角色，没有运行模型。 |
| Android 15 API 35 Root 测试机 | 在手机界面实际开关 Root 增强，系统豁免从无到有再恢复。开关开启和关闭时分别通过两项插桩用例，覆盖通知所属窗口及退出工作区后两轮旁路样例启停。系统限制测试入口时，通过 ADB 显式启动对应的主界面，启停过程中没有重新打开。最终复查后端、目标、端口、两个开关和系统豁免均已恢复，无运行中的待命或采集服务。 |

后续[阶段 7 完整期限复验](CORE-DEVICE.md#完整期限复验)在 USB 供电的 PME110 上通过锁屏、强制 Doze、VPN 后台二次建立和完整 30 分钟到期。另检查了[进程重启及电池豁免归属](CORE-DEVICE.md#真机断线与恢复)。这些结果仅适用于所测设备和条件，实际放电、厂商低内存回收、真实 Root 增强效果及其他系统版本的真机仍待验证。
