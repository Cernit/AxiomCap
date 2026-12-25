# 手机 Go 核心的验证记录与验收矩阵

> 本文保留原方案和分阶段验证记录。当前版本使用[一次配对](CORE-REMOTE.md)和[双向 TLS](CORE-LAN.md)，旧版独立授权、长 PIN 和 30 分钟到期步骤已失效。

[重构总方案](CORE-REFACTOR.md) · [远程与 AI 提案](AI-REMOTE.md) · [Kotlin 职责清单](KOTLIN-INVENTORY.md) · [性能与模块边界](CORE-PERFORMANCE.md)

**基线**　2026-12-23，`b5b8bbe`。文档变更不包含原型代码、测试补丁、依赖或构建改动。以下区分仓库中可重跑的测试、已移除的历史实验、尚需实施的验收。各组使用的场景和环境不同，不将数字相加当作项目测试覆盖率。

**当前进度**　阶段 9 的实现清理、真机回归、macOS 双链路及构建验收已完成。[阶段 9 验收](CORE-REFACTOR.md#阶段-9-旧实现清理与发布验收)记录版本、性能和回退办法。[验收矩阵](#剩余验收事项)保留未覆盖的设备及桌面组合。

**后续进度**　商城、三种状态及满容量历史隔离已固化为[两端共享样例](../../tools/fixtures/core/read-baseline.json)。参见[首批只读操作的验证记录](CORE-READ.md)。[远程只读验证](CORE-REMOTE.md)另列 Android 回环测试、ADB 转发、浏览器和 MCP 的结果。下文的原型与历史实验保留其原始适用范围。

**阶段 2A**　[统一查询复验记录](CORE-QUERY.md)覆盖同快照差分、两种数据源、全局排序和取消、JNI 调用次数、Web 与 MCP 条件和授权。

**阶段 2B**　[统计和关联复验记录](CORE-ANALYSIS.md)说明同快照对照、全量筛选聚合、大存档续扫、诊断与会话内关联。

**阶段 2C**　[详情与对比复验记录](CORE-COMPARE.md)说明冻结报文、版本选择、字段授权、逐页核对、解压限制与异常回退。

**阶段 2D**　[扩展分析复验记录](CORE-EXTENSIONS.md)覆盖无界面消息与检查、标签状态及失效、批量 JNI 调用次数、取消和跨端授权。

**阶段 3**　[采集控制复验记录](CORE-CONTROL.md)区分手机前台启动、后台控制已有采集、服务回收和独立待命。包含真机、隔离模拟器、网页与 MCP 的结果。

**阶段 3.1**　[待命复验记录](CORE-STANDBY.md)分别核对无界面二次启动、通知关闭、后台限制降级和系统电池豁免归属。

**阶段 4A**　[下次抓包设置复验](CORE-CONFIG.md)验证旧目标导入、常用分组顺序、配额、手机确认、版本冲突、写盘失败和进程重启。

**阶段 4B**　[分域配置复验](CORE-CONFIG.md)覆盖损坏偏好、插件未加载时的顺序、当前防护与临时拦截、网页保存后真机应用冷启动、模拟器整机重启及 MCP 重新配对、调序和旧版本冲突。

**阶段 5**　[变更接口](CORE-MUTATIONS.md)列出本机 JNI、网页及 MCP 的输入、输出与授权。[收尾复验](CORE-MUTATIONS.md#阶段-5-收尾复验)覆盖文件和目标替换、选区顺序、满载工作集、编辑限制、重复回调、授权隔离以及断线查询。并发断点使用 Go 测试中的模拟等待项，重放只使用本机回环服务。

**阶段 6**　[局域网复验记录](CORE-LAN.md)区分 Go 回环 TLS 测试、Android 17 权限与换网测试、Android 15 真机经 Wi-Fi 的网页与 MCP 复验。

**阶段 8**　[工具与复验](CORE-TOOLS.md)列出 12 个新操作的输入、权限、预算和错误处理。[复验命令](../../tools/phase8/README.md)可在隔离包内用同一组离线样本核对 Android、网页和 MCP。

## 1. 验证范围

本节只记录 `b5b8bbe` 选型时的范围。表中「待验证」的后续结果见上方各阶段记录。

| 类别 | 实际验证了什么 | 结论边界 |
| --- | --- | --- |
| 源码清点 | 75 个 Android 主程序 Kotlin 文件、38 个 Feature 入口、59 个 Go 顶层命令名 | 统计用于寻找职责和依赖，不能证明远程接口覆盖率 |
| 现有 Go 测试 | 选取 27 项，macOS arm64、Go 1.26.5，启用竞态检测，均通过 | 支持当前行为基线。未执行全量测试套件 |
| 现有 Android 测试 | Android 12 和 17 的 arm64 模拟器各运行相同的 24 项，均通过 | Debug 构建跳过独立的 `buildZygisk` 任务，未验收系统增强模式 |
| 临时行为检查 | Go 4 项，Android 每个模拟器 2 项。涉及样例、三种状态、历史读取和规则匹配 | 仅保留输入和观测结果。部分 Go 检查用于记录输出，未固化为完整断言 |
| 临时 HTTP 与 MCP 原型 | 开发机回环连接读商城样例，比较返回值并检查缺少凭据和跨会话访问 | 原型及其依赖已移除。没有连接手机、真实模型或浏览器 |
| 临时性能及构建对照 | 记录了 JNI、存档缓存、并发、批量查询和 Gradle 输入实验 | [性能文档](CORE-PERFORMANCE.md)列出环境、方法与数字。不能直接作为真机性能指标 |
| 待验证 | 手机待命、局域网配对、Web 界面、实际 AI 客户端、设备授权、长时采集和功耗 | 这些项目须按下方验收矩阵另行记录 |

### 统计口径

- [Kotlin 清单](KOTLIN-INVENTORY.md)按 `app/src/main/java/dev/axiomcap` 下的主程序源文件计数。行数包含空行与注释。JNI 调用点统计直接出现的 `Bridge.invoke(` 和 `Bridge.bytes(`，包括跨行传参的调用，不重复展开包装方法。
- 功能入口取 [Feature 枚举](../../app/src/main/java/dev/axiomcap/Features.kt#L39)。导航入口之外还要单独清点详情、通知、批量操作和插件贡献。
- Go 操作名取 [Engine.execute](../../engine/api.go#L61) 的最外层 `switch cmd.Op`，同一分支的多个字符串分别计数，嵌套分支和插件子动作不重复计算。Go 文件、方法及锁的统计范围见[模块边界](CORE-PERFORMANCE.md)。

## 2. 历史实验与迁移基准

### 为什么选型时用到了 Go 文件

曾用一个临时 Go 宿主在单独的引擎副本中导入两份[商城 HAR](../../tools/shop.har)，仅允许读取一份会话。另一个独立 Go 客户端分别通过 HTTP 与 MCP stdio 子进程查询。这样可以验证 Go 输出与工具调用之间的字段映射，不必先开发手机服务或网页。该原型未接入 [APK 构建](../../app/build.gradle.kts#L12)。两个 Go 源文件、独立模块的依赖清单与校验文件、运行脚本均已移除。

最后一次本机复验使用 Go 1.26.5 和 MCP Go SDK 1.9.1。两条路径返回同一条 GET 记录，ID 相同，上游 503，耗时 910 ms。未携带令牌时 HTTP 返回 401，查询另一份真实存在但未授权的会话返回 404，MCP 调用也报告错误。原型仅按上游状态筛选。该结果不覆盖配对、正式身份管理、字段授权、正文、配置变更或远程启停。

同一原型还用 500 条最简合成记录测量 JSON 大小。完整快照 236,103 字节，修改一条后 14,048 字节，其中 `Order` 数组 13,501 字节。[Android 性能实验](CORE-PERFORMANCE.md)用的是循环填充的商城记录，字段更多，因此两个实验的快照大小不同。

早期还在开发机交叉编译过 Linux 和 Windows amd64 的试验程序，未在这两个系统上运行。Windows 测试编译曾受现有测试中的 `syscall.Dup` 限制。该记录仅说明当时的编译范围，本轮 PC 目标始终是网页连接 Android 手机。

### 要固化的行为样例

| 输入和操作 | 已观察到的基线 | 阶段 0 应增加的断言 |
| --- | --- | --- |
| 导入一次商城样例，使用整个样例会话 | 6 条记录，1 条异常，2 个 Origin，3 条路由，P50 为 164 ms，P95 为 910 ms | 记录 ID 随导入生成，以样例顺序和字段定位记录 |
| 从 503 记录查找[相关请求](../../app/src/main/java/dev/axiomcap/Comparison.kt#L22) | 同路由候选 3 条。再按相同方法、Origin 和含查询串的目标及时间找后续项，得到 200、254 ms | 验证候选集合和精确匹配分开，不得声称已确认业务重试 |
| 对比商城第 3、4 条的上游响应 | 910 ms 降至 254 ms，减少 656 ms。JSON 有 5 项变化，按原始字节比较有 55 个位置不同 | 按[同一份期望](../../tools/fixtures/core/read-baseline.json)核对方向、字段路径、缺失值与字节数。仅允许匹配时不得返回报文或其内容差异 |
| 本地阻断交付 403、上游 503 改为 200、HTTP 200 且 gRPC 状态 7 | 手机异常依次为否、是、是，客户端状态依次为 403、200、200。旧存档快速筛选依次为是、否、否 | 三种语义分别测试，未知字段不能当成正常。详见[主方案](CORE-REFACTOR.md) |
| 500 条实时记录，另有 6 条已关闭存档记录 | 先用 `recordPage` 查询，实时数和版本均不变。再用 `recordOpen`，实时记录剩 494 条，实时淘汰数和版本各增加 6 | 只读查询不改变实时记录、手机当前选择或存档。区分内存淘汰与磁盘漏记 |
| 规则与样本的主机名仅大小写不同 | 简化字段比较可返回不匹配，Go 匹配器在其他条件满足时可匹配 | 对照[预览逻辑](../../app/src/main/java/dev/axiomcap/Rules.kt#L677)和[实际匹配器](../../engine/model.go#L319)。原实验直接比较条件，未运行整套预览界面 |

## 3. 后续验收矩阵

以下为验收目标。已完成的部分以开头链接的分批记录为准。执行时记录提交、设备型号、系统与应用版本、权限、后端、连接路径、样例或负载、实测结果及失败日志。分开标记通过、失败、未测、设备不支持。模拟器和真机分栏，结果附上适用条件。

| 阶段 | 场景 | 通过条件 |
| --- | --- | --- |
| 0 | 较旧 Android 与目标版本真机。分别在未开始、采集中、停止后退出工作区，熄屏 10 分钟并重新连接 | 分别记录三种状态的可达性、前台通知、权限和连接状态。能力不足时给出手机端接续操作 |
| 0–1 | 相同负载下比较仅手机、远程待命、网页和 AI 同时连接、慢连接和断开 | 比较转发 P95/P99、漏记、内存、CPU、耗电和停止响应。额外漏记、持续积压或停止受阻必须定位。10 分钟只作初筛，另测长时运行 |
| 1 | 手机显式启用和关闭，首次配对，拒绝权限、撤销、过期及切换网络 | 失效连接无法继续读取。未授权会话、引用、计数、搜索摘录、订阅及文件不泄露。远程控制连接不会出现在被分析的业务流量中 |
| 1 | 手机已采集，Web 与 AI 查看同一会话。撤销 AI 后继续用网页 | 同权限时引用一致，独立撤销互不影响。切换会话和分页不改变手机工作区，关闭远程不停止手机采集 |
| 1–2 | 超过 500 条记录、大正文、两个或三个筛选条件交替翻页，存档正在收尾或损坏 | 返回真实覆盖范围、截断与失效原因。缓存和并发受限，无跨授权复用，取消后释放资源 |
| 2 | 三端按同一条件筛选、排序、对比、统计，包含等待、模拟、重放、重复键和插件失败 | 结果及顺序一致，样例符合上表，部分扫描明确标记。无界面时也能完成分析 |
| 3 | 手机、通知、网页和 AI 并发启停，拒绝或撤回权限，断连、进程回收、防护恢复 | 操作有唯一结果与实际生效状态。具备待命能力时能二次启动，否则报告需手机操作 |
| 3.1 | 分别切换两种保活、待命中首次和再次启动、通知关闭、连接到期、系统回收、Root 拒绝与已有豁免 | 能力与实际服务一致，关远程保留采集，原有电池设置不被撤销，进程重启不恢复授权 |
| 4 | 旧设置升级、两端同时修改、写入失败、重启、插件目录尚未加载完成 | 已保存与生效版本可核对，冲突不静默覆盖。防护、当前会话和下次配置隔离，表单与顺序能还原 |
| 5 | 预览后替换文件、更改目标或权限、调整工作集、重复文件回调、同时处置及断线查询 | 旧确认失效时保留原目标。重复操作不再写入或发送。相同等待项只有一次处置。无法确认的结果可查询且不自动重试，草稿按来源隔离 |
| 6 | 可信子网内核对手机指纹，分别批准、拒绝、撤销 Web 与 MCP。关闭和重开配对，切网、撤回权限、到期后重新开启远程 | 指纹不符时不发业务请求。两端可核对同一条 503，撤销只影响指定端。重开配对不延长远程期限，新窗口更换身份，旧授权失效 |
| 7 | 真机受控采集、锁屏待命、同负载对照和断线恢复 | 业务记录与回显日志可核对，远程通信未被录入。提供后台能力边界、性能数据和并发操作的唯一结果 |
| 8 | 逐项核对[跨端任务清单](KOTLIN-INVENTORY.md#跨端任务清单)与实际入口、授权和失败路径 | 同一输入和权限得到可核对的结果。需手机操作时给出接续步骤，未授权或已失效的能力不可调用 |
| 9 | 清理 Kotlin 重复计算，在 macOS、Windows、Linux 上验证网页和实际 MCP 客户端 | 同快照结果与刷新开销无回归。各平台能建立可信连接、定位同一条已授权记录、处理撤销与断连 |

### 剩余验收事项

按 P0、P1、P2 排序。每项完成后在此处勾选并链接实测记录。只通过部分环境时写明剩余组合，保留未勾选状态。

#### 阶段 7　真机稳定性与性能

按[设备记录](CORE-DEVICE.md)和[复验命令](../../tools/phase7/README.md)逐项补测。模拟器的网络、休眠和电量条件不能代替真机。

- [x] **P0　采集隔离**　[PME110 本地 VPN 与双端对照](CORE-DEVICE.md#真机同负载对照)通过。只采集隔离 NetLab，按路径和 ID 核对服务端、存档与工作集。Web、MCP 配对和查询未混入业务记录。该设备不具备可用的 Root 授权，透明代理和旁路仍需在有条件的设备上单独验证。
- [ ] **P0　后台生存与恢复**　[PME110、API 31 和 37 模拟器](CORE-DEVICE.md#完整期限复验)均通过未采集、停采后、采集中各 10 分钟的后台检查。PME110 在无豁免和已有系统电池豁免两种状态下均通过连续锁屏、强制 Doze 和后台两次启动 VPN，另验证调试后恢复防护、[进程重启及已有豁免保护](CORE-DEVICE.md#真机断线与恢复)。仍缺较旧版和目标版真机、低内存回收及真实 Root 增强对照。主动终止进程和测试 shell 不能替代后两项。
- [x] **P0　完整到期**　[计时器修复后的 30 分钟复验](CORE-DEVICE.md#完整期限复验)通过。真机和两台模拟器重开配对均不延期，到期关闭监听与待命、保留健康采集。新窗口拒绝旧授权、待确认申请及旧游标。真机使用 USB 供电并强制进入 Doze，不能推断自然深睡期间通知按秒消失。
- [ ] **P0　性能基线**　[PME110 真实 Wi-Fi、USB 供电下的熄屏对照](CORE-DEVICE.md#真机熄屏同负载复验)通过。含五组 10 分钟、5,000 条存档及两组 20 分钟，均未出现此前的查询中断。已核对转发、录制、队列、CPU、PSS、GC 和停采时长。还需断电时控制相同条件测熄屏耗电，充电中的电量变化不作功耗结论。
- [ ] **P1　局域网异常路径**　[真机界面拒绝、断网与重启](CORE-DEVICE.md#真机断线与恢复)通过。真实 Wi-Fi 上三轮拒绝后首次查询即为 401。同一网络断开再连接后 IP 未变，监听未自行恢复，新窗口拒绝旧令牌。[API 37 模拟器](CORE-DEVICE.md#进程权限和链路)已测权限撤回。仍需两个可信 Wi-Fi 间切换和同一网络 DHCP 换址。
- [x] **P1　变更去重**　[真机审批、查询与收件对照](CORE-DEVICE.md#受控断点与重放)通过。两个客户端同时放行同一断点只有一个成功。重放提交后断开，按原操作 ID 两次取回同一结果，手机审核与客户端一致。服务端只收到原请求和重放各一次，存档只有一个对应子记录。

#### 阶段 8　跨端功能覆盖

- [x] **P1　任务核对**　[跨端任务清单](KOTLIN-INVENTORY.md#跨端任务清单)登记三端实际入口、权限和本机接续方式，含详情菜单、批量、通知和插件贡献。[契约检查](../../tools/phase8/check_contract.py)核对 39 个功能入口、12 类贡献、45 个操作和[新增样例](remote-v1-tools.json)。
- [x] **P1　解码**　[三端实测](CORE-TOOLS.md#复验记录)核对字节转换、智能解码步骤、输出上限和失败原因。用同一份 NetLab 报文核对自动类型和两帧库存 12、9。[报文边界测试](../../engine/analysis_protobuf_test.go)覆盖截断、类型版本及读取与管理分权。
- [x] **P1　规则和脚本**　[商城样例](CORE-TOOLS.md#规则和脚本)覆盖匹配、不匹配和缺字段、语法失败、超时及试跑后重读原始 503。[Go 测试](../../engine/analysis_tools_test.go)核对独立授权、拒绝和无持久化副作用。
- [x] **P1　插件能力**　[真机联测](../../tools/phase8/verify_tools.py)按授权发现并核对五种输出、清除旧标签和拒绝旧引用。[插件测试](../../engine/analysis_plugins_test.go)与[资源测试](../../engine/analysis_limits_test.go)覆盖安装、更新、回滚、停用、授权变化、撤销及并发和输出上限。

#### 阶段 9　旧实现清理和发布

- [ ] **P1　桌面兼容性**　macOS 已用 Edge 与 Codex CLI 走 HTTPS 和 ADB，核对配对、相同记录引用、单端撤销、重新配对和断连。Windows、Linux amd64 仅交叉编译，待在对应环境运行[桌面联测](../../tools/phase9/desktop.py)。
- [x] **P2　Kotlin 兼容路径**　[阶段 9 验收](CORE-REFACTOR.md#阶段-9-旧实现清理与发布验收)已核对同输入结果、旧条件、快照失效及淘汰。正式包移除重复算法，保留增量刷新。常规筛选与统计各一次批量 JNI 调用。
- [x] **P2　发布文档**　已同步总方案、[回环](CORE-REMOTE.md)与[局域网](CORE-LAN.md)接入说明、[任务清单](KOTLIN-INVENTORY.md)和本矩阵。上方历史实验保留原有适用范围。

## 4. 仍可重跑的现有测试

这些链接指向基线已有测试。重新执行时可按名称选择，记录实际通过项。它们无法重建已移除的原型或临时性能实验。

<details>
<summary>Go 现有测试，共 27 项</summary>

在 [engine 模块](../../engine/go.mod) 中使用支持 CGO 与竞态检测的 Go 工具链，按表中函数名选择用例。例如 `go test -race -count=1 -run '^TestLocalBlockedDeliveredStatus$' .` 只复验本地阻断状态。测试使用仓库相对路径，需保留样例和插件目录。

| 文件 | 数量 | 测试函数 |
| --- | ---: | --- |
| [capture_apps_test.go](../../engine/capture_apps_test.go) | 1 | [TestCaptureAppsValidation](../../engine/capture_apps_test.go#L15) |
| [capture_pause_test.go](../../engine/capture_pause_test.go) | 1 | [TestCapturePausePreservesPendingAndSkipsNewRequests](../../engine/capture_pause_test.go#L30) |
| [engine_test.go](../../engine/engine_test.go) | 3 | [TestGuardDebugGuardAndRestore](../../engine/engine_test.go#L290)<br>[TestLocalBlockedDeliveredStatus](../../engine/engine_test.go#L440)<br>[TestSnapshotChangesAndCurrentOrder](../../engine/engine_test.go#L525) |
| [har_test.go](../../engine/har_test.go) | 2 | [TestHAROfflineImportAndRoundTrip](../../engine/har_test.go#L26)<br>[TestHARPreviewNeverWidensOrMutates](../../engine/har_test.go#L259) |
| [history_test.go](../../engine/history_test.go) | 7 | [TestMarkSelectionIsAtomicAndKeepsNotes](../../engine/history_test.go#L52)<br>[TestHistoryAnnotations](../../engine/history_test.go#L91)<br>[TestHistoryOrigin](../../engine/history_test.go#L135)<br>[TestSessionTextSearch](../../engine/history_test.go#L153)<br>[TestHistorySearchAtCapacity](../../engine/history_test.go#L241)<br>[TestHistorySearchConcurrentUpdates](../../engine/history_test.go#L285)<br>[TestPluginTagSearchSnapshot](../../engine/history_test.go#L315) |
| [https_policy_test.go](../../engine/https_policy_test.go) | 2 | [TestHTTPSPolicyNamesAndOrder](../../engine/https_policy_test.go#L15)<br>[TestCaptureEvictionsAreSessionSpecific](../../engine/https_policy_test.go#L67) |
| [json_import_test.go](../../engine/json_import_test.go) | 3 | [TestJSONSampleRoundTripAndLocalArchive](../../engine/json_import_test.go#L36)<br>[TestJSONUntrustedIDsTicketsAndReplays](../../engine/json_import_test.go#L100)<br>[TestJSONConfirmationBindsFileAndEvictions](../../engine/json_import_test.go#L150) |
| [message_history_test.go](../../engine/message_history_test.go) | 2 | [TestMessageHistoryPageAndSnapshot](../../engine/message_history_test.go#L12)<br>[TestTextSearchComplementAndParameterFlag](../../engine/message_history_test.go#L156) |
| [plugin_test.go](../../engine/plugin_test.go) | 1 | [TestMixedRewriteOrder](../../engine/plugin_test.go#L459) |
| [proto_decode_test.go](../../engine/proto_decode_test.go) | 2 | [TestProtoTreeLimits](../../engine/proto_decode_test.go#L188)<br>[TestNetLabGRPCWebSample](../../engine/proto_decode_test.go#L279) |
| [recording_history_test.go](../../engine/recording_history_test.go) | 2 | [TestHistoryReopenAnnotateAndExportBeyondMemory](../../engine/recording_history_test.go#L117)<br>[TestHistoryImportFailureDoesNotEvictOrPublish](../../engine/recording_history_test.go#L323) |
| [recording_test.go](../../engine/recording_test.go) | 1 | [TestRecordingSurvivesEvictionAndRestart](../../engine/recording_test.go#L64) |

</details>

<details>
<summary>Android 现有测试，每台模拟器 24 项</summary>

使用 [AndroidJUnitRunner](../../app/build.gradle.kts#L54) 选择表中测试类及方法，运行于独立测试设备。此前使用 arm64 Debug APK 和测试 APK。跳过的系统模块不属于本表验收范围。

| 测试类 | 数量 | 测试方法 |
| --- | ---: | --- |
| [AnalysisTest](../../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt) | 3 | [siteMapKeepsPortsAndGroupsOnlyQueryVariants](../../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt#L517)<br>[diffPreservesNonUniqueKeysNumbersLongTextAndRawBytes](../../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt#L630)<br>[compareStillFindsChangesBeyondStructuredDisplayLimits](../../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt#L662) |
| [CaptureAppsTest](../../app/src/androidTest/java/dev/axiomcap/CaptureAppsTest.kt) | 2 | [legacySettingsAndInvalidScopes](../../app/src/androidTest/java/dev/axiomcap/CaptureAppsTest.kt#L162)<br>[rulesAndSessionScopeStayIndependentFromGuardAndGroupEdits](../../app/src/androidTest/java/dev/axiomcap/CaptureAppsTest.kt#L184) |
| [CaptureControlsTest](../../app/src/androidTest/java/dev/axiomcap/CaptureControlsTest.kt) | 3 | [simulatedExchangesKeepLabelsAndStayOutOfLatencyStatsWithoutThePlugin](../../app/src/androidTest/java/dev/axiomcap/CaptureControlsTest.kt#L14)<br>[marksUseStartInclusiveEndExclusiveAndExportWithComments](../../app/src/androidTest/java/dev/axiomcap/CaptureControlsTest.kt#L27)<br>[damagedHttpsSettingsKeepTrafficEncrypted](../../app/src/androidTest/java/dev/axiomcap/CaptureControlsTest.kt#L48) |
| [PluginTest](../../app/src/androidTest/java/dev/axiomcap/PluginTest.kt) | 2 | [failedTagsAreNotCountedAsUntaggedOrNegativeMatches](../../app/src/androidTest/java/dev/axiomcap/PluginTest.kt#L434)<br>[mixedRewriteOrderAndCoverage](../../app/src/androidTest/java/dev/axiomcap/PluginTest.kt#L668) |
| [ReviewTest](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt) | 6 | [scopeMatchesAuthorityAndEscapedSegmentsOnly](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L107)<br>[negativeSearchAndFilterPresetsRetainOnlyCriteria](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L200)<br>[timelinePercentilesExcludeWaitAndMissingMeasurements](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L318)<br>[inspectNestedJsonKeepsDuplicateKeysAndExactNumbers](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L350)<br>[replayHistoryFollowsAncestryAcrossEvictionsWithoutMixingSessions](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L401)<br>[namedDraftLimitsKeepPreviousContentAndProtectOtherSources](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L421) |
| [SessionFileTest](../../app/src/androidTest/java/dev/axiomcap/SessionFileTest.kt) | 1 | [replacingPreviewedFileRequiresNewConfirmation](../../app/src/androidTest/java/dev/axiomcap/SessionFileTest.kt#L223) |
| [WorkspaceRedesignTest](../../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt) | 3 | [historyOfTheCurrentCaptureHasItsOwnFilterAndCategory](../../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt#L427)<br>[comparisonMatchesAnExactRouteAndExcludesPendingOrUnrelatedRecords](../../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt#L518)<br>[inlineBodySearchAndExportShareTheFilteredSelection](../../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt#L588) |
| [WorkspaceTest](../../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt) | 4 | [combinedFilterMatchesAcrossDimensions](../../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt#L248)<br>[protocolFiltersPreserveApplicationAndTransport](../../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt#L278)<br>[blockedRecordMatches4xxAndDistinguishesLocalDelivery](../../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt#L701)<br>[captureAndGuardHaveIndependentScopesAndRules](../../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt#L1016) |

</details>
