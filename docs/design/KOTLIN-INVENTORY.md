# Kotlin 业务逻辑清单

[重构总方案](CORE-REFACTOR.md) · [远程与 AI 提案](AI-REMOTE.md) · [性能与模块边界](CORE-PERFORMANCE.md) · [验证记录与验收矩阵](CORE-VALIDATION.md)

**清点基线**　2026-12-23，`b5b8bbe`。范围是 [app 主程序](../../app/src/main/java/dev/axiomcap/) 的全部 75 个 Kotlin 文件，共 21,151 行，含界面、注释和空行。未计入测试、NetLab 和第三方模块。第 1–7 节按文件给出迁移建议，第 8–9 节从 UI 入口和引擎命令复核覆盖，第 10 节列出已有测试。

**基线之后**　插桩测试使用 [CoreReader.kt](../../app/src/androidTest/java/dev/axiomcap/CoreReader.kt)，通过 JNI 调用 `capabilities`、`capture_status`、`sessions_list`、`records_list`、`records_get`。这五项[只读操作](CORE-READ.md)单独验收，未计入下表的 59 个基线命令。阶段 2A 增加 [CoreQuery.kt](../../app/src/main/java/dev/axiomcap/CoreQuery.kt)，将列表和预览切到 Go，`snapshot_select`、`query_scope`、`query_presets` 仅供本机使用。[迁移范围与兼容路径](CORE-QUERY.md)单独记录。

**阶段 2D**　[CoreTags.kt](../../app/src/main/java/dev/axiomcap/CoreTags.kt)合并标签请求，通过本机 `snapshot_tags` 和 `cancel_tags` 调度扫描。Go 按记录与插件版本缓存结果，`snapshot_analyze` 汇总被动检查和标签。CoreReader 增加 `records_messages`、`records_checks`、`records_tags`，详见[扩展分析](CORE-EXTENSIONS.md)。

**阶段 3**　[CaptureActions.kt](../../app/src/main/java/dev/axiomcap/CaptureActions.kt)负责手机确认和权限交互，[CaptureCoordinator.kt](../../app/src/main/java/dev/axiomcap/CaptureCoordinator.kt)处理共享计划、生命周期和结果。[Go 核心](../../engine/capture_control.go)负责会话、等待项、串行预约与去重。见[控制契约](CORE-CONTROL.md)。

**远程连接**　[RemoteAccess.kt](../../app/src/main/java/dev/axiomcap/RemoteAccess.kt) 提供 `REMOTE` 入口和配对确认。[RemoteIdentity.kt](../../app/src/main/java/dev/axiomcap/RemoteIdentity.kt) 通过 Android Keystore 签名。[Go 核心](../../engine/remote.go)管理监听、配对与解除，[RemoteStandbyService](../../app/src/main/java/dev/axiomcap/RemoteStandbyService.kt) 管理待命通知。[RemoteLan.kt](../../app/src/main/java/dev/axiomcap/RemoteLan.kt)跟踪局域网地址并发布发现服务。宿主命令仅供 JNI 使用。[Root 电池设置](../../app/src/main/java/dev/axiomcap/StandbyPowerManager.kt)由手机手动管理。

**阶段 4**　[WorkspaceSettings.kt](../../app/src/main/java/dev/axiomcap/WorkspaceSettings.kt)适配旧偏好和实际提交结果，`RemoteAccess` 自动执行已提交的变更。目标、分组、配额和[其他六类配置](../../engine/workspace_domains.go)的校验与版本由 [Go](../../engine/workspace.go)管理。`workspaceRuntime` 生成当前模式的规则和改写，`workspaceRulePreview` 按样本判断单条规则，`plugin.catalogUpdates` 按已安装摘要判断更新。`workspaceLoad`、`workspaceDecode`、`workspacePrepare`、`workspaceTake`、`workspaceFinish` 仅供本机调用，外部仅提供[配置操作](CORE-CONFIG.md)。

**阶段 5**　[CoreMutations.kt](../../app/src/main/java/dev/axiomcap/CoreMutations.kt)传递冻结的引用、版本和编辑表单。[本机操作回执](../../engine/mutation_local.go)与[远端变更计划](../../engine/mutation_plan.go)各自去重，共用来源、影响范围及提交校验。[RemoteMutations.kt](../../app/src/main/java/dev/axiomcap/RemoteMutations.kt)展示本机和远端的变更记录。文件选择器、编辑器和未提交草稿保留在 Android。[变更接口](CORE-MUTATIONS.md)说明了 JNI 与远端之间的边界。

**阶段 8**　[Go 工具入口](../../engine/analysis_tools.go)复核每个请求的字段和预算。[插件动作](../../app/src/main/java/dev/axiomcap/Plugins.kt)绑定本次启用标识。动作引用按配对电脑隔离。三端实际入口见[跨端任务清单](#跨端任务清单)。

**阶段 9**　[阶段 9 验收](CORE-REFACTOR.md#阶段-9-旧实现清理与发布验收)将旧筛选、统计、诊断、报文检查和对比算法移至 `androidTest`。下表的基线文件分工结合本节迁移结果阅读。

**当前实现**　[JNI 入口](../../app/src/main/java/dev/axiomcap/Bridge.kt)和[抓包配置](../../app/src/main/java/dev/axiomcap/CaptureSetup.kt)已从 Store 拆出。[列表状态](../../app/src/main/java/dev/axiomcap/RecordListState.kt)按会话分别保存实时页和历史页的筛选条件，[记录列表](../../app/src/main/java/dev/axiomcap/RecordList.kt)和[报文内容](../../app/src/main/java/dev/axiomcap/MessageContent.kt)负责展示。脚本和改包编辑器共用[保存和校验逻辑](../../app/src/main/java/dev/axiomcap/ScriptEditorState.kt)。

表中每行给出一个定位入口。阶段数字对应主方案，出现多个数字表示按职责分次迁移。「宿主」表示设备能力长期由 Android 实现，「界面」表示按客户端独立维护。已在 Go 完成的工作只需复用。文件大小不代表迁移工作量。

## 1. 应用、导航与运行状态

最先拆的是 [CapApp](../../app/src/main/java/dev/axiomcap/Store.kt#L17) 的依赖。它同时拥有设备资源、业务配置、数据缓存和界面选择。迁移按调用路径推进，保留现有 [JNI](../../engine/bridge_android.go) 和 [Android 服务](../../app/src/main/java/dev/axiomcap/CaptureService.kt) 的生存期。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Store.kt](../../app/src/main/java/dev/axiomcap/Store.kt#L17) | 1–5 | 将会话查询、配置生成、规则适用性、写入约束分别交给 Go。逐步收窄 CapApp，见下表 | Application 初始化、宿主协调、生命周期与 Android 视图状态 |
| [MainActivity.kt](../../app/src/main/java/dev/axiomcap/MainActivity.kt#L173) | 3 | 把 change、startAuthorizedMode 中的能否切换、等待事项和确认原因整理成统一的操作结果 | 系统权限启动、确认 UI、界面可见时的刷新、导航 |
| [Traffic.kt](../../app/src/main/java/dev/axiomcap/Traffic.kt#L26) | 1、2、3 | canStartCapture、HTTP/修改/计时判定、CaptureEffects、计数与会话状态。复用 Go 流量计数 | 应用名与图标、列表虚拟化、速率图、颜色与耗时格式 |
| [Features.kt](../../app/src/main/java/dev/axiomcap/Features.kt#L39) | 1、4 | 维护功能与业务操作的对应关系。插件可用性从核心能力和安装状态读取 | 中文搜索、别名评分、工具箱排列和快捷入口 |
| [WorkspaceNavigation.kt](../../app/src/main/java/dev/axiomcap/WorkspaceNavigation.kt#L87) | 界面 | 启动操作交给业务入口，当前路由、最近使用和返回栈无需同步 | 每端独立的页面、标签、筛选跳转和返回行为 |
| [WorkspacePages.kt](../../app/src/main/java/dev/axiomcap/WorkspacePages.kt#L96) | 3 | 停止确认统一提交同一条操作，防止弹窗用过期状态决定能否停止 | 页面组合、遮罩、弹窗及确认交互 |
| [WorkspaceComponents.kt](../../app/src/main/java/dev/axiomcap/WorkspaceComponents.kt#L52) | 界面 | 无共用业务计算 | 通用组件、主题选项、导航与状态展示 |
| [WorkspaceTheme.kt](../../app/src/main/java/dev/axiomcap/WorkspaceTheme.kt#L10) | 界面 | 无 | 外观和颜色 |
| [Design.kt](../../app/src/main/java/dev/axiomcap/Design.kt#L43) | 界面 | 向查询传数字时间、单位和时区，避免用显示字符串决定结果 | 排版、交互、日期和字节格式 |
| [Glyph.kt](../../app/src/main/java/dev/axiomcap/Glyph.kt#L4) | 界面 | 无 | 图标 |
| [CaptureShortcuts.kt](../../app/src/main/java/dev/axiomcap/CaptureShortcuts.kt#L27) | 宿主 | 磁贴最终调用阶段 3 的同一启停入口 | TileService、锁屏交互、一次性启动凭据和 Intent 校验 |
| [FloatingControls.kt](../../app/src/main/java/dev/axiomcap/FloatingControls.kt#L23) | 宿主 | 打点、暂停、停止调用共享操作，不单独决策 | 悬浮窗权限、位置、手势与反馈 |

### Store.kt 建议沿这些边界拆开

| 入口 | 谁决定结果 | 谁保留状态 |
| --- | --- | --- |
| [Bridge 与 JSON 辅助函数](../../app/src/main/java/dev/axiomcap/Bridge.kt) | Go 统一状态码和规则分类，JNI 只做有类型的适配 | Kotlin 持有 Android 回调，Go 保留内部命令 |
| [setup 与设置](../../app/src/main/java/dev/axiomcap/Store.kt#L80)、[onCreate](../../app/src/main/java/dev/axiomcap/Store.kt#L339) | Go 根据配置、证书可用性和后端能力计算候选配置 | Kotlin 先负责读取旧偏好和设备事实，主题等一直本地保存 |
| [rootCheckFor 到 lookupRootUid](../../app/src/main/java/dev/axiomcap/Store.kt#L131) | 宿主判定系统资源和探测结果，Go 只消费结构化能力 | Android 独占进程、连接、锁、网络对象与 UID 查询 |
| [viewedSession 到 filteredRows](../../app/src/main/java/dev/axiomcap/Store.kt#L245) | 客户端选会话和条件，Go 计算匹配集合与排序 | 当前页、筛选草稿和冻结视图按客户端隔离 |
| [config](../../app/src/main/java/dev/axiomcap/Store.kt#L475)、[update](../../app/src/main/java/dev/axiomcap/Store.kt#L528)、[applicability](../../app/src/main/java/dev/axiomcap/Store.kt#L552) | Go 生成生效计划、校验作用范围、应用版本化变更 | 永久配置、当前会话临时规则、日常防护三者分开 |
| [start 到 shutdown](../../app/src/main/java/dev/axiomcap/CaptureCoordinator.kt#L76) | 宿主串行调度，Go 验证业务前置条件、提交引擎状态 | Android 拥有系统资源，核心拥有已生效的会话和采集状态 |
| [refresh](../../app/src/main/java/dev/axiomcap/Store.kt#L726)、[loadSession](../../app/src/main/java/dev/axiomcap/Store.kt#L828) | 核心管理数据版本、淘汰和存档读策略 | Kotlin 串行合并增量快照并保留页面缓存，远程读取不触发本机打开历史 |
| [replay、标注](../../app/src/main/java/dev/axiomcap/Store.kt#L780)、[remove](../../app/src/main/java/dev/axiomcap/Store.kt#L874) | 核心返回变更及失效范围 | 客户端自行清理选中项、搜索摘录及重发标签，决定是否跳转 |

## 2. 采集配置与 Android 系统能力

已有 [Go 应用范围校验](../../engine/capture_apps.go)、[HTTPS 策略](../../engine/https_policy.go) 和 [存储约束](../../engine/recording.go)。Android 负责提供真实设备状态。区分「下次配置」「已生效配置」「本次实际转发能力」，历史会话继续引用当时的快照。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [CaptureService.kt](../../app/src/main/java/dev/axiomcap/CaptureService.kt#L195) | 3 | 提取启停前置条件、待处理项、恢复防护意图及失败结果，复用 Go 的 switch、health | 前台通知、权限撤回、系统资源申请与释放、启动失败后的实际恢复 |
| [CaptureApps.kt](../../app/src/main/java/dev/axiomcap/CaptureApps.kt#L22) | 3、4 | 应用选择模式、旧 Target 与 Apps 互斥、规则适用范围、AppGroup 校验和去重。区分空条件与未知归属 | 包是否存在及 UID 的权威校验、旧偏好读写适配 |
| [AppGroups.kt](../../app/src/main/java/dev/axiomcap/AppGroups.kt#L27) | 4 | 分组新增、重命名、同名替换、应用时复制名单，不改已生效范围 | 输入、确认与列表 |
| [AppPicker.kt](../../app/src/main/java/dev/axiomcap/AppPicker.kt#L64) | 3 | 对宿主返回的可用应用校验提交目标，拒绝缺失或无效名单 | PackageManager 枚举、名称图标、检索、未确认的选择 |
| [Settings.kt](../../app/src/main/java/dev/axiomcap/Settings.kt#L27) | 3、4 | 后端切换约束、端口范围、规则域名合法性与保存 | 设备信息、网络权限、控件和输入提示 |
| [CaptureOptions.kt](../../app/src/main/java/dev/axiomcap/CaptureOptions.kt#L40) | 3、4 | 生效时机、记录配额选项和条件交给配置操作 | 紧凑布局、浮窗和通知偏好 |
| [CaptureMethodGuide.kt](../../app/src/main/java/dev/axiomcap/CaptureMethodGuide.kt#L20) | 3 | 复用后端声明和设备实际能力，区分预检与运行结果 | 说明、建议文字与对比表 |
| [RootCheck.kt](../../app/src/main/java/dev/axiomcap/RootCheck.kt#L40) | 宿主 | 向核心发布能力、来源、时效和可能需要本机确认的状态 | 默认网络、探测时钟、可用性复核和系统交互 |
| [RootCoverage.kt](../../app/src/main/java/dev/axiomcap/RootCoverage.kt#L13) | 宿主 | 核心接收按地址族、协议区分的结果，供诊断和适用性判断 | 平台回执解析、覆盖范围核对和降级检测 |
| [RootProxy.kt](../../app/src/main/java/dev/axiomcap/RootProxy.kt#L36) | 宿主 | 只暴露状态与受限的生命周期操作 | 本机资源管理、应用归属、健康检查和清理 |
| [ManagedObserver.kt](../../app/src/main/java/dev/axiomcap/ManagedObserver.kt#L24) | 宿主 | 报告是否可用、只读约束和故障。复用现有 Go 观察器逻辑 | 本机软件包、系统文件选择、外部进程及退出清理 |
| [AxiomCapCa.kt](../../app/src/main/java/dev/axiomcap/AxiomCapCa.kt#L36) | 宿主 | 核心消费可用性和有效期等事实，复用现有证书接口 | Keystore、系统信任状态、设备签名回调 |
| [CertificateSettings.kt](../../app/src/main/java/dev/axiomcap/CertificateSettings.kt#L28) | 宿主 | 对外只描述能力、状态与需在设备继续的动作 | 本机交互、系统设置、证书文件选择与保存 |
| [UnpinManager.kt](../../app/src/main/java/dev/axiomcap/UnpinManager.kt#L514) | 宿主 | 只提供必要的状态、错误类别和本机操作提示 | 设备模块、凭据、同步、监测和设备管理操作 |

## 3. 查询、分析与选择

Go 已有[历史摘要和标注](../../engine/history.go)、[全文搜索](../../engine/search.go)、[消息分页](../../engine/message_history.go)、[被动检查](../../engine/passive.go)和[时间标记](../../engine/moments.go)。现在还要从页面中提取选择数据集、解释结果、汇总和失效处理。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Filter.kt](../../app/src/main/java/dev/axiomcap/Filter.kt#L13) | 1、2 | Go 已统一异常、状态筛选、分类、组合条件与排序。区分实时关键词和固定搜索结果 | 输入草稿、筛选摘要、是否暂时停用条件 |
| [FilterPresets.kt](../../app/src/main/java/dev/axiomcap/FilterPresets.kt#L15) | 2、4 | 保存条件的白名单、校验、序列化和重新查询。预设不保留行 ID、命中片段和本次固定时间区间 | 命名与替换确认，过渡期读取 analysis 偏好 |
| [TargetScope.kt](../../app/src/main/java/dev/axiomcap/TargetScope.kt#L15) | 2、4 | TargetAddress、ScopeRule 和 TargetScope 的解析、去重、排除优先、子域、端口、精确与分段路径匹配 | 输入和预览。它只描述分析范围，与抓包应用名单、接口权限分别处理 |
| [HistorySearch.kt](../../app/src/main/java/dev/axiomcap/HistorySearch.kt#L48) | 2 | 把标签收集、负向搜索、结果快照、失效与缩窄逻辑放到现有 search 前后。保留命中版本和消息序号 | 高亮、跳转、取消输入，按失效通知清旧摘录 |
| [TagAnalysis.kt](../../app/src/main/java/dev/axiomcap/TagAnalysis.kt#L19) | 2 | TagFilter、TagStats、批量扫描时机和每条标签去重。未完成或失败不能记作无标签 | 进度、百分比展示、颜色与选项 |
| [Protocols.kt](../../app/src/main/java/dev/axiomcap/Protocols.kt#L18) | 1、2 | protocolTags、多层协议关系、加密连接和证书建议的判定 | 协议简写、标识与提示文案 |
| [Analysis.kt](../../app/src/main/java/dev/axiomcap/Analysis.kt#L162) | 2 | 提取排名、HTTP 数、异常数、消息数、检查项数、分位数及可下钻的记录引用 | 分析来源选择、页签、图形和跳转顺序 |
| [Timeline.kt](../../app/src/main/java/dev/axiomcap/Timeline.kt#L20) | 2 | Go 汇总有效耗时、分位数、含等待的时间跨度与路由统计 | 瀑布条和坐标绘制、单位 |
| [SiteMap.kt](../../app/src/main/java/dev/axiomcap/SiteMap.kt#L12) | 2 | Go 负责分组和排序。按 Origin、方法、去查询串的编码路径分组，保留端口与编码斜杠 | 目录展开层、返回上级、滚动 |
| [Diagnosis.kt](../../app/src/main/java/dev/axiomcap/Diagnosis.kt#L13) | 2、4 | 从记录聚合解析状态、失败原因和不完整计数。收口透传候选判断与策略保存，复用 Go TLS 校验 | 采集当前设备状态、确认及本地化说明。历史结论与当前设备能力分栏 |
| [Passive.kt](../../app/src/main/java/dev/axiomcap/Passive.kt#L29) | 2 | CheckSummary 和 groupedFindings，区分检查项数、命中记录数、未完成数。按插件、版本、规则与目标分组 | 严重度样式、详情展开和证据导航 |
| [MessageHistory.kt](../../app/src/main/java/dev/axiomcap/MessageHistory.kt#L15) | 2 | 由 Go 根据明确的查询范围得到候选连接，再使用现有 messages，保持原始序号 | 翻页、方向选择、点击定位 |
| [Annotations.kt](../../app/src/main/java/dev/axiomcap/Annotations.kt#L36) | 2、5 | 统一 annotated 条件，复用现有注释与批量标记校验，写入后通知其他端 | 调色板、备注输入、颜色渲染 |
| [CaptureMoments.kt](../../app/src/main/java/dev/axiomcap/CaptureMoments.kt#L15) | 2、3 | 核心已有打点。按标记限定的时间段统一按左闭右开计算，暂停采集走控制入口 | 标记插入位置、暂停列表、唤起目标应用与按钮 |
| [SelectRecords.kt](../../app/src/main/java/dev/axiomcap/SelectRecords.kt#L22) | 2、5 | 冻结选中集合及顺序、校验缺失记录和操作可用性。批量标注沿用 Go 原子检查 | 勾选、在选择框内再次搜索和显示隐藏项数 |

## 4. 会话、存档与文件

[recordOpen](../../engine/recording_history.go#L215) 会填充共享工作集。[recordPage、recordDetail 与 recordSlice](../../engine/recording_read.go#L354) 能单独读取存档。远程读操作应走后者，明确返回实际覆盖的数据。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Sessions.kt](../../app/src/main/java/dev/axiomcap/Sessions.kt#L14) | 1、2、5 | Session、sessions 合并内存和落盘摘要，冷历史搜索用 recordMatch。Go 根据存档索引和冻结选区选择完整来源，删除前复核工作集和存档文件 | 应用显示名、历史页的筛选输入、当前选中的会话和弹窗 |
| [RecordingStore.kt](../../app/src/main/java/dev/axiomcap/RecordingStore.kt#L71) | 1、3、5 | 将活动、收尾、未完整写入、保存量和配额映射为统一状态。选项档位与引擎可接受范围分开 | 提供私有目录、剩余空间事实、ContentResolver、FD 所有权交接和临时图片 |
| [Recordings.kt](../../app/src/main/java/dev/axiomcap/Recordings.kt#L65) | 1、2 | 封装磁盘页、单条记录、各侧可读长度与损坏状态。对外使用记录引用和游标，内部解析 Offset | 分页控件、重试、原生文件保存 |
| [SessionImport.kt](../../app/src/main/java/dev/axiomcap/SessionImport.kt#L38) | 5 | Go 复用离线 HTTP、HAR 和 JSON 解析器。预览与提交绑定文件、原始协议及被移出记录的版本 | 系统选取文件、样例资源、显示名称和读取句柄 |
| [SessionExport.kt](../../app/src/main/java/dev/axiomcap/SessionExport.kt#L28) | 5 | Go 绑定选区顺序、来源、报文版本及时间标记范围，流式校验输出后再申请写入句柄 | 文件选择器、MIME、扩展名和结果提示 |

## 5. 详情、解析与对比

**阶段 2C**　[CoreMessages.kt](../../app/src/main/java/dev/axiomcap/CoreMessages.kt)从本机详情取得 Go 计算的版本和查询预览。`snapshot_inspect`、`snapshot_compare` 只处理 Android 当前冻结报文，旧 Kotlin 算法仅在测试包内用于同输入对照。按引用读取的 `records_inspect`、`records_compare` 由 [CoreReader.kt](../../app/src/androidTest/java/dev/axiomcap/CoreReader.kt)、网页和 MCP 共用。具体边界见[详情与对比](CORE-COMPARE.md)。

已有 [Go 正文预览](../../engine/preview.go)、[转换](../../engine/decoder.go)、[智能解码](../../engine/smart_decode.go)、[类型库](../../engine/proto_library.go)和[消息解码](../../engine/proto_decode.go)。先统一对比所用的原始数据、解析结果、截断和错误。可见区域内的排版、折叠和高亮由客户端决定。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Detail.kt](../../app/src/main/java/dev/axiomcap/Detail.kt#L198) | 1、2、4、5 | 规范 Request、Sent、Response、Delivered 的选择与回退，给出可用动作和原因。按来源、CanReplay、握手状态等判断，支持从记录生成规则草稿 | 选中的页签和版本、弹窗、导航、展示文案 |
| [Comparison.kt](../../app/src/main/java/dev/axiomcap/Comparison.kt#L22) | 2 | relatedRequests 在同会话查同 Origin、方法和去查询串的编码路径，缺 Origin 时核对主机、端口和协议。排除自己、等待中和重放子项。结果是候选，不能据此断言发生了重试 | 左右选中项、前后顺序与跳转 |
| [ComparisonData.kt](../../app/src/main/java/dev/axiomcap/ComparisonData.kt) | 2 | Go 选择报文版本并对比重复参数、头与尾部字段、结构化 JSON、限长文本和字节偏移 | 旧详情版本兼容、差异行样式、折叠与滚动 |
| [Inspector.kt](../../app/src/main/java/dev/axiomcap/Inspector.kt#L25) | 2 | Query 中加号按字面保留，表单中解作空格。保留重复项、顺序、原始编码、flag 与 flag=、Cookie 与 Set-Cookie 语义。沿用 512 项预览上限 | 分组展示、选择和复制 |
| [MessageFields.kt](../../app/src/main/java/dev/axiomcap/MessageFields.kt#L16) | 界面 | 接口保留多值字段的顺序，避免合并成单个字符串 | 按名称排序、折叠、换行和复制 |
| [JsonFields.kt](../../app/src/main/java/dev/axiomcap/JsonFields.kt#L21) | 2 | 按 token 读取，保留重名键序号、特殊路径和大整数原文。对齐 500 个叶子、深度 64 及路径累计 256 × 1024 个 UTF-16 代码单元的限制 | 结构化字段的呈现和选择 |
| [JsonInspector.kt](../../app/src/main/java/dev/axiomcap/JsonInspector.kt#L15) | 2 | 统一 BOM、完整性、空结构和解析失败状态，避免把不完整正文解释成完整 JSON | 树形视图与字段选择 |
| [BodyReader.kt](../../app/src/main/java/dev/axiomcap/BodyReader.kt#L21) | 界面 | 跨记录检索复用 search，当前文本内查找无需上移 | 本地 UTF-16 分页索引、上下命中与高亮 |
| [BodyPreview.kt](../../app/src/main/java/dev/axiomcap/BodyPreview.kt#L71) | 2 | 统一可用原文、解码预览、存档内容和不完整标识。复用 Go 预览，避免为了预览读取整份大正文 | ImageDecoder、位图预算、缩放与临时图片 |
| [CodeBox.kt](../../app/src/main/java/dev/axiomcap/CodeBox.kt#L252) | 2 | 统一压缩、媒体类型、字符集和格式化选择。格式化只影响派生视图，原始字节保留 | 语法着色、十六进制布局与复制 |
| [Decoder.kt](../../app/src/main/java/dev/axiomcap/Decoder.kt#L17) | 2 | 复用 transform、smartDecode 和输入限制，提供一致的转换结果与失败原因 | 交互历史、撤销和剪贴板 |
| [ProtoMessage.kt](../../app/src/main/java/dev/axiomcap/ProtoMessage.kt#L18) | 2 | 按方向、帧和生效 schema 选择消息，复用 Go 解码。允许调用方明确指定本次解释类型 | 树展开及本次手选类型 |
| [ProtoLibrary.kt](../../app/src/main/java/dev/axiomcap/ProtoLibrary.kt#L33) | 5 | Go 预览和提交共用类型库校验，绑定文件摘要、分组和目录版本 | 系统文档选择、受限读取和确认 |

## 6. 规则、改写与重放

[Rule.matches](../../engine/model.go#L319)、[脚本匹配](../../engine/script.go)、[改写执行](../../engine/rewrite.go)和[重放](../../engine/http.go#L714)已有 Go 实现。配置预览与实际执行应共享同一套规范化和匹配逻辑。保存配置与处理一条正在等待的记录需要分开授权。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Rules.kt](../../app/src/main/java/dev/axiomcap/Rules.kt#L479) | 4、5 | 规则校验与规范化、样本预览、命中汇总、复制到防护时默认禁用。临时拦截和复制预览的简化比较改用执行匹配器。处理等待项时复核期限与可执行状态 | 表单、倒计时、确认和命中跳转 |
| [Editor.kt](../../app/src/main/java/dev/axiomcap/Editor.kt#L21) | 5 | [Go 编辑校验](../../engine/mutation_local_traffic.go)按引用取源，处理重复头、正文和尾部字段。提交时复核断点阶段、期限或重放影响 | 未提交内容、光标和变更预览界面 |
| [RepeaterEntries.kt](../../app/src/main/java/dev/axiomcap/RepeaterEntries.kt) | 5 | 已发送记录按会话和标签标识归组。手机只为已保存会话另记主动加入的原记录 ID 和标签 ID | [请求列表](../../app/src/main/java/dev/axiomcap/RepeaterOverview.kt)、切换标签和未发送的编辑保留在手机。关闭标签放弃未发送的修改 |
| [ReplayHistory.kt](../../app/src/main/java/dev/axiomcap/ReplayHistory.kt#L15) | 2、5 | Go relations 按同会话的父子 ID 查重放历史，处理缺失祖先和环。replayFamily 兼容来源已淘汰或快照失效的详情 | 版本选择和原记录跳转 |
| [PacketEditor.kt](../../app/src/main/java/dev/axiomcap/PacketEditor.kt#L24) | 4 | 把改动、样本和预览结果绑定，保存前复查。样本失效时让调用方重选 | 表单、预览选择、未提交的编辑 |
| [PacketPlugin.kt](../../app/src/main/java/dev/axiomcap/PacketPlugin.kt#L70) | 4 | 只展开有修改的阶段，区分未改与清空，保留重复头的索引。复用现有生成器 | 编辑控件与选区 |
| [Rewrite.kt](../../app/src/main/java/dev/axiomcap/Rewrite.kt#L143) | 4 | 改写步骤的阶段限制和候选字段提取。保存选择的字段名，避免把样本原值自动带入配置 | 选择器和草稿输入 |
| [RewriteOrder.kt](../../app/src/main/java/dev/axiomcap/RewriteOrder.kt#L46) | 4 | RewritePlan 合并脚本和插件的分阶段顺序。保留禁用项的位置，去掉已删除项，追加新项。区分完全覆盖和可能重叠 | 拖动、分组和提示样式 |
| [ScriptEditor.kt](../../app/src/main/java/dev/axiomcap/ScriptEditor.kt#L389) | 4 | 统一命名、作用域和长度约束，兼容旧值，复用 checkScript 与 testScript | 编辑器、样本选择和试跑输出 |
| [Scripts.kt](../../app/src/main/java/dev/axiomcap/Scripts.kt#L46) | 4 | UserScript.normalized、最多合计 16 项、表单数据往返和执行配置投影。持久化保留可编辑结构，运行只下发已保存的脚本及范围 | 未保存草稿、示例和本地化默认名 |

## 7. 插件

现有 Go [安装存储](../../engine/plugin_host.go)、[运行时](../../engine/plugin_runtime.go)、[目录验证](../../engine/plugin_catalog.go)和[网络模拟](../../engine/network_plugin.go)继续使用。将非界面的授权与适用性检查收口，客户端展示核心返回的动作及缺失条件。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [ExtensionCenter.kt](../../app/src/main/java/dev/axiomcap/ExtensionCenter.kt#L85) | 4 | 将启停、更新、已安装项识别和改写冲突判断纳入同一变更流程 | 扩展中心导航和面板状态 |
| [Plugins.kt](../../app/src/main/java/dev/axiomcap/Plugins.kt#L136) | 2、4 | 合并 AppPlugin.matches 与运行时的范围判定。迁移 PluginTagIndex 的分批调度、错误和缓存失效。记录版本、插件版本、配置与授权变化都要使旧结果失效 | 安装列表呈现、任务进度和重试交互 |
| [PluginSources.kt](../../app/src/main/java/dev/axiomcap/PluginSources.kt#L42) | 4 | 订阅源校验、目录版本与摘要、包身份及更新判定。复用 Go 校验，迁移 pluginCatalogs 中的业务配置 | 宿主按批准的来源获取受限输入，负责文件与确认交互 |
| [PluginPage.kt](../../app/src/main/java/dev/axiomcap/PluginPage.kt#L273) | 4 | 统一配置字段、授权范围、保存和禁用约束。根据授权决定样本与数据可见性 | 设置表单、预览、设备确认 |
| [PluginViews.kt](../../app/src/main/java/dev/axiomcap/PluginViews.kt#L123) | 4 | 将可调用动作、输入校验、结果与输入版本的关联纳入核心。复用插件运行时 | 原生面板和导出文件选择 |
| [NetworkPlugin.kt](../../app/src/main/java/dev/axiomcap/NetworkPlugin.kt#L109) | 4 | 整理目标范围和模拟预览、确认及失效条件，生效前复核会话和配置 | 应用候选、本机确认、状态横幅 |

## 8. 从功能入口反查遗漏

### 跨端任务清单

2026-12-27，按 [Feature](../../app/src/main/java/dev/axiomcap/Features.kt) 的 44 个入口、详情与批量操作、系统入口和插件贡献核对。表内 Web 名称取自[手机提供的页面](../../engine/remote_web/index.html)，MCP 名称对应 [v1 操作](remote-v1.yaml)。同一能力可从多个入口到达。分析工具的输入、上限和复验结果见[阶段 8](CORE-TOOLS.md)。

[一次配对](CORE-REMOTE.md)后，同一台电脑的 Web、MCP 和 CLI 共用权限。所有现有和新增会话都可访问。`capabilities` 返回支持的操作、字段和配置域，`plugin_actions` 列出已启用的贡献，`plugins_list` 列出所有已安装插件。配置从 `config_get` 读取，用 `config_preview` 校验、`config_apply` 提交，手机自动保存。采集控制与记录变更均可按操作 ID 查 `operations_get`。

#### 从手机功能入口查找

| Android 入口与任务 | Web 入口 | MCP 工具 | 操作条件及手机接续 |
| --- | --- | --- | --- |
| `REMOTE` 工具 → 远程连接 | 顶部连接状态 | `capabilities` | CLI 独立处理 `pair` 与 `unpair`。手机核对六位码，`standby` 域可设置普通待命 |
| `HISTORY` 会话历史 | 会话 → 实时工作集、抓包中快照或已关闭存档，删除会话 | `sessions_list`、`session_get`、`records_list`、`records_get`、`session_delete` | 抓包时用 `liveHistory` 固定快照，已有存档和正在传输的记录可一起分页。临时练习记录不进入历史。删除会清除整个会话 |
| `FILTER` 筛选记录 | 查询、更多筛选、手机设置 → 分析范围与预设 | `records_list`、`config_get` | 筛选时按条件匹配目标和标注。用 `analysis` 域保存预设 |
| `SEARCH` 全文搜索 | 更多筛选 → 全文搜索 | `records_list` 的 `filter.text` | 会话。按搜索域匹配 `targets`、`headers`、`bodies`、`messages` 或 `annotations` |
| `SCOPE` 目标范围 | 更多筛选 → 添加范围规则，手机设置 → 分析范围与预设 | `records_list` 的 `filter.scope`、`config_get` | 用 `analysis` 域保存目标范围 |
| `SELECT` 多选记录 | 勾选记录、选择本页、批量色标、导出记录 | `records_annotate`、`session_export` | 勾选状态由各端保管，见下表 |
| `NEW` 新抓包 | 采集控制 → 开始、暂停、继续、打标记、停止 | `capture_status`、`capture_preflight`、`capture_start`、`capture_pause`、`capture_resume`、`capture_mark`、`capture_stop` | 启动使用手机已保存的配置。MCP 和 CLI 支持[本次原始包选项](../packets.md#从-axiomcap-mcp-启动)，其余控制绑定当前抓包。系统授权和更换 VPN 回手机 |
| `TARGET` 目标应用 | 手机设置 → 下次抓包设置 | `capture_apps`、`config_get`、`config_preview`、`config_apply` | 可按包名或显示名查找应用、查看或编辑下次配置。按包名维护目标和分组 |
| `OPTIONS` 其他设置 | 手机设置 → 记录配额、显示与通知 | `config_get`、`config_preview`、`config_apply` | `display` 管理外观、列表密度、速率、悬浮控件和断点通知。系统授权和磁贴由手机管理 |
| `METHOD` 抓包方式 | 采集控制、手机设置 → 采集后端 | `capture_status`、`config_get` | `backend` 和 `observer` 域可设置后端及旁路订阅偏好。Root 操作、系统检查和授权在手机 |
| `GUIDE` 抓包方式对比 | 手机设置只显示可选后端 | `config_get` | 查看 `backend` 域。完整说明和设备适用性在手机「抓包方式对比」 |
| `HTTPS` HTTPS 解析 | 手机设置 → HTTPS 解析范围 | `config_get`、`config_preview`、`config_apply` | `https` 域。证书安装和信任设置回手机 |
| `UNPIN` 设备增强 | 回手机的 HTTPS 解析页 | 无远程操作 | 仅手机。系统资源、Root 和相关授权不对远端开放 |
| `RANK` 耗时排行 | 分析全部命中 → 耗时、排行 | `records_analyze` | 会话。统计覆盖全部命中，示例条数另有限制 |
| `TIMELINE` 请求时间线 | 记录列表按时间排序、记录详情 | `records_list`、`records_get` | 会话。瀑布图、缩放与定位在手机，客户端也可按时间和耗时展示 |
| `SITES` 站点地图 | 分析全部命中 → 站点和路由 | `records_analyze`、`records_list` | 按站点或路由条件下钻 |
| `PRACTICE` 分析练习 | 手机「分析 → 练习」 | 仅本机 | 临时会话复用分析页，不对外发布。跨端演练可手动导入同一份文件 |
| `DATA` 字段索引 | 手机「分析 → 数据」 | `records_fields`、`records_explore`、`records_inspect` | 按固定版本汇总会话内字段名、方向、类型和频次，逐条读取接口模式、字段与长连接消息下标，隐藏值不用于关联 |
| `OPERATIONS` 操作记录 | 手机「分析 → 操作」 | `session_get`、`records_list` | 可在同一快照读取全部时间标记，按时间区间查记录 |
| `DIAGNOSIS` 抓包诊断 | 分析全部命中 → 诊断、采集控制 | `records_analyze`、`capture_status` | 系统证书、网络和应用归属问题在手机排查 |
| `MESSAGES` 消息历史 | 扩展分析 → 消息历史 | `records_messages` | 按方向、协议、类型和消息预览查询 |
| `COMPARE` 记录对比 | 记录详情 → 选为 A → 与 A 对比 | `records_compare` | 用 `rightSource` 和 `rightVersion` 可跨会话、跨快照对比。摘要可直接比较，内容按需读取 `url`、`headers`、`bodies` |
| `DECODER` 编解码 | 分析工具 → 字节转换、智能解码 | `bytes_transform`、`bytes_smart_decode` | 只处理客户端输入，无需会话。插件编码和解码见下表 |
| `PROTOBUF` 类型库及报文选类型 | Protobuf 类型库，记录详情 → 用此记录分析 → Protobuf 报文 | `schema_list`、`files_stage`、`schema_import`、`schema_select`、`schema_remove`、`protobuf_types`、`records_protobuf` | 管理类型库或根据保留的正文解码。自动匹配方法使用记录网址 |
| `BREAKPOINTS` 断点规则 | 手机设置 → 断点与日常防护规则，分析工具 → 规则预览，记录详情 → 等待项 | `config_get`、`rules_preview`、`pending_resolve` | 保存至 `rules` 域。可对当前等待项原样放行或终止，编辑放行回手机 |
| `INTERCEPT` 本次拦截 | 分析工具 → 规则预览 | `rules_preview` | 按记录预览规则。建立、开关和移除临时拦截回手机 |
| `GUARD` 日常防护 | 手机设置 → 断点与日常防护规则，分析工具 → 规则预览 | `config_get`、`rules_preview` | `rules` 保存持久规则，`guard` 设置防护目标。`guard_events` 查看防护命中。启停和通知操作在手机 |
| `QUICK` 快速改包 | 分析工具 → 脚本试跑，手机设置 → 脚本与改写顺序 | `scripts_test`、`config_get` | 试跑文本草稿。手机表单生成、手工编辑和发送副本在手机，保存使用 `extensions` 域 |
| `SCRIPT` 新建脚本 | 分析工具 → 检查语法、试跑脚本 | `scripts_check`、`scripts_test` | 语法检查无需会话，试跑使用指定版本的记录样本 |
| `REWRITES` 改写规则 | 手机设置 → 脚本与改写顺序 | `config_get`、`config_preview`、`config_apply` | `extensions` 域。新增或修改后先保存停用版本，再启用 |
| `ORDER` 改写顺序 | 手机设置 → 脚本与改写顺序 → 请求或响应阶段 | `config_get`、`config_preview`、`config_apply` | `extensions` 域。各阶段分别排序，插件本身的授权回手机 |
| `REPEATER` [重发器](REPEATER.md) | 重发 → 切换工作区，历史 → 打开重发器，或记录详情 → 发送到重发器 | `records_get`、`records_inspect`、`records_analyze`、`records_compare` | 网页可并排回看报文、查找同源重放和对比。切换会话、恢复标签、编辑和发送 HTTP(S) 请求均在手机操作 |
| `REPLAY_HISTORY` 发送历史 | 记录详情 → 独立重放、查看会话内关联 | `records_replay`、`records_analyze` | 重放仅限工作集中指定版本的完整请求。手机可按工作区浏览已发送记录、恢复版本和比较结果 |
| `CHECKS` 被动检查 | 扩展分析 → 被动检查 | `records_checks` | 只汇总已有结果，重新检查和插件管理回手机 |
| `JSON` JSON 工具箱 | 分析工具 → 插件动作 | `plugin_actions`、`plugin_tool`、`plugin_transform` | 手机先启用插件。远端每次都从空白临时存储开始 |
| `WEAK` 弱网模拟 | 插件动作 → 网络配置 → 手机接续 | `plugin_actions` | 可用 `plugins_list` 查看表单。效果预览和启用确认在手机 |
| `MOCK` 本地 Mock | 插件动作 → 模拟响应 → 手机接续 | `plugin_actions` | 可用 `plugin_configure` 保存已安装插件的设置和范围。启用与授权在手机 |
| `PLUGIN_TOOLS` 插件工具 | 分析工具 → 插件动作 | `plugin_actions`、`plugin_tool`、`plugin_session` | 会话动作受插件自己的 `session.read` 声明和范围约束 |
| `LIBRARY` 插件库 | 手机设置 → 插件订阅源 | `config_get`、`config_preview`、`config_apply` | `sources` 域。可刷新、修改源。浏览包、安装与更新在手机 |
| `INSTALLED` 我的插件 | 分析工具 → 插件动作 | `plugin_actions`、`plugins_list`、`plugin_configure` | 读取表单、修改设置和范围、停用或上移。启用、授权、更新、回滚和移除在手机 |
| `IMPORT_PLUGIN` 导入插件 | 回手机「工具 → 导入插件」 | 无远程操作 | 仅手机选择安装包并核对权限。文件暂存不能安装插件 |
| `OPEN_SOURCE` 开源许可与致谢 | 手机「工具 → 更多操作」 | 仅本机 | 查看随应用分发的开源组件、版权信息和许可文本 |
| `IMPORT` 导入记录 | 导入会话 → 上传并导入 | `files_stage`、`session_import` | 新会话直接可见。单条离线 HTTP 报文可用 .http 或 .https 文件 |
| `EXPORT` 导出记录 | 导出记录 → 导出 → 下载文件 | `session_export`、`files_read` | 文件有下载时限，详见[文件契约](CORE-MUTATIONS.md) |

#### 详情、批量与系统入口

| Android 操作 | Web 入口 | MCP 工具 | 范围和接续 |
| --- | --- | --- | --- |
| [详情](../../app/src/main/java/dev/axiomcap/Detail.kt) → 参数检查器、查看不同报文、复制、编解码 | 记录详情 → 查看报文、复制完整引用、用此记录分析 | `records_get`、`records_inspect`、`records_body`、`records_protobuf` | `records_body` 可分段读取已保存正文。手机剪贴板留在本机 |
| 更多操作 → 添加到目标范围、筛选同域名、透传此域名 | 更多筛选 → 主机或添加范围规则，手机设置 → 分析范围与预设或 HTTPS 解析范围 | `records_list`、`config_get`、`config_preview`、`config_apply` | 匹配 `targets`，保存需 `analysis` 或 `https` 域。按记录创建的未提交草稿仍在手机 |
| 创建拦截、复制到日常防护、请求和响应断点、快速改包、用脚本试跑 | 用此记录分析 → 规则预览或脚本试跑，手机设置 → 对应域 | `rules_preview`、`scripts_check`、`scripts_test`、`config_preview`、`config_apply` | 临时规则和修改放行在手机，持久规则与脚本通过预览后保存 |
| 重放完整请求副本、与其他记录对比、重放对比、处理结果 | 记录详情 → 查看会话内关联、与 A 对比、重放或处置 | `records_analyze`、`records_compare`、`records_replay`、`pending_resolve`、`operations_get` | 处理日志、编辑与发送新副本在手机。同一台电脑的三个入口共用操作回执 |
| 标记与备注、导出记录 | 记录详情、导出记录 | `records_annotate`、`session_export` | 更新工作集标注时复核行版本。导出可指定范围 |
| [批量选择](../../app/src/main/java/dev/axiomcap/SelectRecords.kt) → 全选、剔除失效项、按顺序对比、标色、导出 | 选择本页、清空选择、选为 A、更新所选色标、仅勾选的记录 | `records_list`、`records_compare`、`records_annotate`、`session_export` | 选区由客户端维护。按顺序提交确定的 ID，旧版本须重选。整个来源忽略筛选 |
| [通知](../../app/src/main/java/dev/axiomcap/CaptureService.kt) → 打点、停止、关闭防护，[待命通知](../../app/src/main/java/dev/axiomcap/RemoteStandbyService.kt) → 关闭远程 | 采集控制 → 打标记、停止抓包 | `capture_mark`、`capture_stop` | 当前抓包及对应控制。处理等待项、关闭防护或远程窗口回手机 |
| [磁贴](../../app/src/main/java/dev/axiomcap/CaptureShortcuts.kt)和[悬浮窗](../../app/src/main/java/dev/axiomcap/FloatingControls.kt) → 启停、暂停、继续、打点、返回 | 采集控制 → 对应按钮 | `capture_start`、`capture_stop`、`capture_pause`、`capture_resume`、`capture_mark` | 与新抓包相同。系统解锁、跳转、显示权限及快捷方式在手机 |

#### 按动态插件贡献查找

[Android 插件管理器](../../app/src/main/java/dev/axiomcap/Plugins.kt)按启用状态和贡献类型生成入口。Web 的「分析工具 → 插件动作」和 MCP 的 `plugin_actions` 列出相同的贡献。查看标签与已有检查结果也可直接走「扩展分析」。

| 贡献类型及 Android 入口 | Web 入口 | MCP 工具 | 输入与影响 |
| --- | --- | --- | --- |
| `tools` 工具箱 | 插件动作 → 工具 | `plugin_tool` | 按声明的表单输入 |
| `encoders`、`decoders` 编解码 | 插件动作 → 编码或解码 | `plugin_transform` | 输入和输出都限 256 KiB |
| `inspectors` 报文详情 | 用此记录分析 → 插件动作 → 详情 | `plugin_inspect` | 样本须在插件范围内并具有动作列出的 `requiredFields` |
| `analyzers`、`exporters` 会话分析和导出 | 插件动作 → 会话分析或导出 | `plugin_session` | 只给插件范围内的摘要，返回面板或报告文本，保存文件由各端决定 |
| `annotations` 流量标签 | 扩展分析 → 插件标签 | `records_tags` | 会话和读取 `tags`。运行标签插件。版本变化后废弃旧结果及游标 |
| `passive` 被动检查 | 扩展分析 → 被动检查 | `records_checks` | 会话和读取 `checks`。保留检查时的插件版本 |
| `request`、`response` 请求和响应改写，`responders` 本地应答，`networkProfiles` 网络模拟 | 插件动作显示手机接续提示 | `plugin_actions` 返回 `needs_device_action` | 无可调用引用。运行中的流量动作、启停和权限在手机管理 |

权限、作用范围或版本不满足时，客户端按[不可用原因](CORE-TOOLS.md#错误与失效)处理。安装包、设置、私有存储、内部 JNI 命令和任意脚本入口均不作为远程插件动作。

## 9. 从 Go 内部命令反查职责

下表覆盖基线 [Engine.execute](../../engine/api.go#L61) 的 59 个顶层命令名。这里记录的是已有引擎能力和复用边界。客户端使用[面向任务的操作](AI-REMOTE.md)，不直接接收内部命令或完整返回值。一个内部命令可以承载多个子动作，同一业务任务也可能需要多个内部调用。

**当前入口**　暂停、继续与打点通过 [controlSubmit](../../app/src/main/java/dev/axiomcap/CaptureCoordinator.kt) 提交，单条和批量标注共用 [records_annotate](../../app/src/main/java/dev/axiomcap/CoreMutations.kt)。会话导入、导出、删除和类型库变更均走[预览与提交](CORE-MUTATIONS.md)。[只读分发](../../engine/read_dispatch.go)由 JNI 和 HTTP 共用。下表保留迁移前的名称。

| 领域 | 基线中的命令名 | 迁移时需要做的判断 |
| --- | --- | --- |
| 实时状态与记录 | `health`、`traffic`、`captureView`、`snapshot`、`detail`、`guardHits` | 先限定调用者可见范围，区分采集、防护和会话状态。快照含全局顺序，详情按会话和记录共同校验 |
| 采集控制 | `switch`、`pauseCapture`、`resumeCapture`、`markMoment` | 宿主执行系统操作，控制绑定会话。暂停列表仍由客户端管理 |
| 存档查询 | `recordList`、`recordStatus`、`recordMatch`、`recordPage`、`recordDetail`、`recordBodyInfo`、`recordSlice` | 允许只读分页和按需切片，分别处理活动、收尾、损坏和已关闭状态 |
| 变更回执 | `operations_get`、`sessionImportPreview` / `sessionImport`、`sessionExportPreview` / `sessionExport`、`sessionDeletePreview` / `sessionDelete`、`schemaChangePreview` / `schemaChange` | 仅同一手机进程可消费本机预览。选择器 URI 留在 Android，已提交的操作只查状态 |
| 存档变更与输出 | `recordOpen`、`recordExport`、`recordDelete` | 打开会话会影响内存工作集，导出与删除须校验目标和版本 |
| 检索、检查与标注 | `search`、`messages`、`recheck`、`annotate`、`markRecords` | 区分按快照查询、重新执行检查及变更记录。检查失败与无命中分开 |
| 规则与处置 | `validateTLS`、`rules`、`editorBuild`、`resolve`、`replayPreview`、`replay` | 配置校验、生效、持久化和单次处置分开。重放由核心重新取源 |
| 脚本与插件 | `checkScript`、`testScript`、`scriptSample`、`generateScript`、`packageScript`、`plugin` | 按贡献类型、授权、配置和副作用判断。插件管理与运行分开授权 |
| 内容与类型 | `preview`、`transform`、`smartDecode`、`protoSchema`、`protoDecode` | 限制输入输出，区分临时解码和类型库变更 |
| 会话交换 | `import`、`inspectHAR`、`importHAR`、`inspectJSON`、`importJSON`、`previewHAR`、`exportHAR`、`previewJSON`、`exportJSON` | 离线 HTTP、HAR、JSON 的输入和确认流程不同，分别绑定目标和影响范围 |
| 归档与内存管理 | `open`、`meta`、`archive`、`delete` | 保留现有内部调用边界，避免将本机文件路径或内存删除操作直接作为远程接口 |
| 设备与宿主 | `cert`、`rootPorts`、`observerPackage`、`observerInstall`、`observerImport`、`unpinMac` | 仅提供必要的可用性和本机接续状态，系统资源、模块管理与凭据留在设备 |

## 10. 可直接复用的回归测试

以下链接定位已有测试。迁移时沿用其输入和断言，另补主方案中的跨端样例、读取隔离和权限测试。

| 迁移内容 | 现有测试入口 |
| --- | --- |
| 记录与状态 | [阻断和交付状态](../../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt#L701)、[快照顺序](../../engine/engine_test.go#L525)、[淘汰按会话计数](../../engine/https_policy_test.go#L67)、[超出内存的历史会话](../../engine/recording_history_test.go#L117) |
| 范围与查询 | [转义路径与端口](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L107)、[负向查询和预设](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L200)、[标签失败](../../app/src/androidTest/java/dev/axiomcap/PluginTest.kt#L434)、[容量上限时的搜索](../../engine/history_test.go#L241)、[消息分页](../../engine/message_history_test.go#L12) |
| 时间与对比 | [打点区间](../../app/src/androidTest/java/dev/axiomcap/CaptureControlsTest.kt#L27)、[分位数与等待](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L318)、[同路由候选](../../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt#L518)、[重名键、长文本和字节](../../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt#L630) |
| 采集控制 | [暂停与待处理项](../../engine/capture_pause_test.go#L30)、[调试与防护切换](../../engine/engine_test.go#L290)、[分组、会话与防护独立](../../app/src/androidTest/java/dev/axiomcap/CaptureAppsTest.kt#L184) |
| 配置与改写 | [损坏的 HTTPS 偏好](../../app/src/androidTest/java/dev/axiomcap/CaptureControlsTest.kt#L48)、[Kotlin 顺序与覆盖提示](../../app/src/androidTest/java/dev/axiomcap/PluginTest.kt#L668)、[Go 混合改写顺序](../../engine/plugin_test.go#L459) |
| 变更与文件 | [重放关系](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L401)、[重发列表隔离](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L421)、[批量标注](../../engine/history_test.go#L52)、[文件替换](../../app/src/androidTest/java/dev/axiomcap/SessionFileTest.kt#L223)、[确认绑定与淘汰](../../engine/json_import_test.go#L150) |
