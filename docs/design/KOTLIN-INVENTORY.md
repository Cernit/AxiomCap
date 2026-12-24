# Kotlin 业务逻辑清单

[重构总方案](CORE-REFACTOR.md) · [远程与 AI 提案](AI-REMOTE.md) · [性能与模块边界](CORE-PERFORMANCE.md) · [验证记录与验收矩阵](CORE-VALIDATION.md)

**清点基线**　2026-12-23，`b5b8bbe`。范围是 [app 主程序](../../app/src/main/java/dev/axiomcap/) 的全部 75 个 Kotlin 文件，共 21,151 行，含界面、注释和空行。未计入测试、NetLab 和第三方模块。第 1–7 节按文件给出迁移建议，第 8–9 节从 UI 入口和引擎命令复核覆盖，第 10 节列出已有测试。

**基线之后**　新增 [CoreReader.kt](../../app/src/main/java/dev/axiomcap/CoreReader.kt)，通过 JNI 调用 `capabilities`、`capture_status`、`sessions_list`、`records_list`、`records_get`。这五项[只读操作](CORE-READ.md)单独验收，未计入下表的 59 个基线命令。阶段 2A 增加 [CoreQuery.kt](../../app/src/main/java/dev/axiomcap/CoreQuery.kt)，将列表和预览切到 Go，`snapshot_select`、`query_scope`、`query_presets` 仅供本机使用。[迁移范围与兼容路径](CORE-QUERY.md)单独记录。

**阶段 2D**　[CoreTags.kt](../../app/src/main/java/dev/axiomcap/CoreTags.kt)合并标签请求，通过本机 `snapshot_tags` 和 `cancel_tags` 调度扫描。Go 按记录与插件版本缓存结果，`snapshot_analyze` 汇总被动检查和标签。CoreReader 增加 `records_messages`、`records_checks`、`records_tags`，详见[扩展分析](CORE-EXTENSIONS.md)。

**阶段 3**　[CaptureActions.kt](../../app/src/main/java/dev/axiomcap/CaptureActions.kt)负责手机确认和权限交互，[CaptureCoordinator.kt](../../app/src/main/java/dev/axiomcap/CaptureCoordinator.kt)处理共享计划、生命周期和结果。[Go 核心](../../engine/capture_control.go)负责权限、会话、等待项、串行预约与去重。见[控制契约](CORE-CONTROL.md)。

**远程连接**　新增 [RemoteAccess.kt](../../app/src/main/java/dev/axiomcap/RemoteAccess.kt) 和第 39 个功能入口 `REMOTE`。Android 在本机显示配对码并选择会话，经 JNI 调用 `remoteStart`、`remoteStatus`、`remoteApprove`、`remoteRevoke`、`remoteStop`。端口、授权和撤销由 [Go 管理](../../engine/remote.go)。阶段 3.1 由 [RemoteStandbyService](../../app/src/main/java/dev/axiomcap/RemoteStandbyService.kt) 通过 `remoteStandby` 上报本次待命和后台启动条件。阶段 6 由 [RemoteLan.kt](../../app/src/main/java/dev/axiomcap/RemoteLan.kt)检查权限、识别并跟踪局域网，宿主通过 `remoteStartLAN` 和 `remotePairing` 开启加密监听或重新接受配对。以上宿主命令不对外开放。[Root 电池设置](../../app/src/main/java/dev/axiomcap/StandbyPowerManager.kt)只由手机手动管理。

**阶段 4**　[WorkspaceSettings.kt](../../app/src/main/java/dev/axiomcap/WorkspaceSettings.kt)适配旧偏好和实际提交结果，[RemoteSettings.kt](../../app/src/main/java/dev/axiomcap/RemoteSettings.kt)显示待确认变更。目标、分组、配额和[其他六类配置](../../engine/workspace_domains.go)的校验与版本由 [Go](../../engine/workspace.go)管理。`workspaceRuntime` 生成当前模式的规则和改写，`workspaceRulePreview` 按样本判断单条规则，`plugin.catalogUpdates` 按已安装摘要判断更新。`workspaceLoad`、`workspaceDecode`、`workspacePrepare`、`workspaceDecide`、`workspaceFinish` 仅供本机调用，外部仅提供[已授权的配置操作](CORE-CONFIG.md)。

**阶段 5**　[CoreMutations.kt](../../app/src/main/java/dev/axiomcap/CoreMutations.kt)传递冻结的引用、版本和编辑表单。[本机操作回执](../../engine/mutation_local.go)与[远端变更计划](../../engine/mutation_plan.go)各自去重，共用来源、影响范围及提交校验。[RemoteMutations.kt](../../app/src/main/java/dev/axiomcap/RemoteMutations.kt)展示授权、审批及本机和远端的审计结果。文件选择器、编辑器和未提交草稿保留在 Android。[变更接口](CORE-MUTATIONS.md)说明了 JNI 与远端之间的边界。

表中每行给出一个定位入口。阶段数字对应主方案，出现多个数字表示按职责分次迁移。「宿主」表示设备能力长期由 Android 实现，「界面」表示按客户端独立维护。已在 Go 完成的工作只需复用。文件大小不代表迁移工作量。

## 1. 应用、导航与运行状态

最先拆的是 [CapApp](../../app/src/main/java/dev/axiomcap/Store.kt#L153) 的依赖。它同时拥有设备资源、业务配置、数据缓存和界面选择。迁移按调用路径推进，保留现有 [JNI](../../engine/bridge_android.go) 和 [Android 服务](../../app/src/main/java/dev/axiomcap/CaptureService.kt) 的生存期。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Store.kt](../../app/src/main/java/dev/axiomcap/Store.kt#L153) | 1–5 | 将会话查询、配置生成、规则适用性、写入约束分别交给 Go。逐步收窄 CapApp，见下表 | Application 初始化、宿主协调、生命周期与 Android 视图状态 |
| [MainActivity.kt](../../app/src/main/java/dev/axiomcap/MainActivity.kt#L173) | 3 | 把 change、startAuthorizedMode 中的能否切换、等待事项和确认原因整理成统一的操作结果 | 系统权限启动、确认 UI、界面可见时的刷新、导航 |
| [Traffic.kt](../../app/src/main/java/dev/axiomcap/Traffic.kt#L42) | 1、2、3 | canStartCapture、HTTP/修改/计时判定、CaptureEffects、计数与会话状态。复用 Go 流量计数 | 应用名与图标、列表虚拟化、速率图、颜色与耗时格式 |
| [Features.kt](../../app/src/main/java/dev/axiomcap/Features.kt#L39) | 1、4 | 维护功能与业务操作的对应关系。插件可用性从核心能力和安装状态读取 | 中文搜索、别名评分、工具箱排列和快捷入口 |
| [WorkspaceNavigation.kt](../../app/src/main/java/dev/axiomcap/WorkspaceNavigation.kt#L87) | 界面 | 启动操作交给业务入口，当前路由、最近使用和返回栈无需同步 | 每端独立的页面、标签、筛选跳转和返回行为 |
| [WorkspacePages.kt](../../app/src/main/java/dev/axiomcap/WorkspacePages.kt#L96) | 3 | 停止确认统一提交同一条操作，防止弹窗用过期状态决定能否停止 | 页面组合、遮罩、弹窗及确认交互 |
| [WorkspaceComponents.kt](../../app/src/main/java/dev/axiomcap/WorkspaceComponents.kt#L51) | 界面 | 无共用业务计算 | 通用组件、主题选项、导航与状态展示 |
| [WorkspaceTheme.kt](../../app/src/main/java/dev/axiomcap/WorkspaceTheme.kt#L10) | 界面 | 无 | 外观和颜色 |
| [Design.kt](../../app/src/main/java/dev/axiomcap/Design.kt#L43) | 界面 | 向查询传数字时间、单位和时区，避免用显示字符串决定结果 | 排版、交互、日期和字节格式 |
| [Glyph.kt](../../app/src/main/java/dev/axiomcap/Glyph.kt#L4) | 界面 | 无 | 图标 |
| [CaptureShortcuts.kt](../../app/src/main/java/dev/axiomcap/CaptureShortcuts.kt#L27) | 宿主 | 磁贴最终调用阶段 3 的同一启停入口 | TileService、锁屏交互、一次性启动凭据和 Intent 校验 |
| [FloatingControls.kt](../../app/src/main/java/dev/axiomcap/FloatingControls.kt#L23) | 宿主 | 打点、暂停、停止调用共享操作，不单独决策 | 悬浮窗权限、位置、手势与反馈 |

### Store.kt 建议沿这些边界拆开

| 入口 | 谁决定结果 | 谁保留状态 |
| --- | --- | --- |
| [Bridge 与 JSON 辅助函数](../../app/src/main/java/dev/axiomcap/Store.kt#L51) | Go 统一状态码和规则分类，JNI 只做有类型的适配 | Kotlin 持有 Android 回调，Go 保留内部命令 |
| [setup 与设置](../../app/src/main/java/dev/axiomcap/Store.kt#L218)、[onCreate](../../app/src/main/java/dev/axiomcap/Store.kt#L501) | Go 根据配置、证书可用性和后端能力计算候选配置 | Kotlin 先负责读取旧偏好和设备事实，主题等一直本地保存 |
| [rootCheckFor 到 lookupRootUid](../../app/src/main/java/dev/axiomcap/Store.kt#L272) | 宿主判定系统资源和探测结果，Go 只消费结构化能力 | Android 独占进程、连接、锁、网络对象与 UID 查询 |
| [viewedSession 到 filteredRows](../../app/src/main/java/dev/axiomcap/Store.kt#L387) | 客户端选会话和条件，Go 计算匹配集合与排序 | 当前页、筛选草稿和冻结视图按客户端隔离 |
| [config](../../app/src/main/java/dev/axiomcap/Store.kt#L650)、[update](../../app/src/main/java/dev/axiomcap/Store.kt#L721)、[applicability](../../app/src/main/java/dev/axiomcap/Store.kt#L749) | Go 生成生效计划、校验作用范围、应用版本化变更 | 永久配置、当前会话临时规则、日常防护三者分开 |
| [start 到 shutdown](../../app/src/main/java/dev/axiomcap/Store.kt#L822) | 宿主串行调度，Go 验证业务前置条件、提交引擎状态 | Android 拥有系统资源，核心拥有已生效的会话和采集状态 |
| [refresh](../../app/src/main/java/dev/axiomcap/Store.kt#L982)、[loadSession](../../app/src/main/java/dev/axiomcap/Store.kt#L1108) | 核心管理数据版本、淘汰和存档读策略 | Kotlin 暂留旧快照合并和页面缓存，远程读取不触发本机打开历史 |
| [replay、标注](../../app/src/main/java/dev/axiomcap/Store.kt#L1045)、[remove](../../app/src/main/java/dev/axiomcap/Store.kt#L1156) | 核心返回变更及失效范围 | 客户端自行清理选中项、搜索摘录及对应草稿，决定是否跳转 |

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
| [CaptureMethodGuide.kt](../../app/src/main/java/dev/axiomcap/CaptureMethodGuide.kt#L82) | 3 | 复用后端声明和设备实际能力，区分预检与运行结果 | 说明、建议文字与对比表 |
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
| [Filter.kt](../../app/src/main/java/dev/axiomcap/Filter.kt#L13) | 1、2 | 先统一 isFailure 和状态筛选，再迁 RecordFilter.select/matches 的分类、组合条件与排序。区分实时关键词和固定搜索结果 | 输入草稿、筛选摘要、是否暂时停用条件 |
| [FilterPresets.kt](../../app/src/main/java/dev/axiomcap/FilterPresets.kt#L15) | 2、4 | 保存条件的白名单、校验、序列化和重新查询。预设不保留行 ID、命中片段和本次固定时间区间 | 命名与替换确认，过渡期读取 analysis 偏好 |
| [TargetScope.kt](../../app/src/main/java/dev/axiomcap/TargetScope.kt#L15) | 2、4 | TargetAddress、ScopeRule 和 TargetScope 的解析、去重、排除优先、子域、端口、精确与分段路径匹配 | 输入和预览。它只描述分析范围，与抓包应用名单、接口权限分别处理 |
| [HistorySearch.kt](../../app/src/main/java/dev/axiomcap/HistorySearch.kt#L48) | 2 | 把标签收集、负向搜索、结果快照、失效与缩窄逻辑放到现有 search 前后。保留命中版本和消息序号 | 高亮、跳转、取消输入，按失效通知清旧摘录 |
| [TagAnalysis.kt](../../app/src/main/java/dev/axiomcap/TagAnalysis.kt#L19) | 2 | TagFilter、TagStats、批量扫描时机和每条标签去重。未完成或失败不能记作无标签 | 进度、百分比展示、颜色与选项 |
| [Protocols.kt](../../app/src/main/java/dev/axiomcap/Protocols.kt#L18) | 1、2 | protocolTags、多层协议关系、加密连接和证书建议的判定 | 协议简写、标识与提示文案 |
| [Analysis.kt](../../app/src/main/java/dev/axiomcap/Analysis.kt#L162) | 2 | 提取排名、HTTP 数、异常数、消息数、检查项数、分位数及可下钻的记录引用 | 分析来源选择、页签、图形和跳转顺序 |
| [Timeline.kt](../../app/src/main/java/dev/axiomcap/Timeline.kt#L20) | 2 | measuredResponse、Latencies、RequestTimeline、含等待的时间跨度、路由统计 | 瀑布条和坐标绘制、单位 |
| [SiteMap.kt](../../app/src/main/java/dev/axiomcap/SiteMap.kt#L12) | 2 | SiteScope、observedSites 的分组和排序。按 Origin、方法、去查询串的编码路径分组，保留端口与编码斜杠 | 目录展开层、返回上级、滚动 |
| [Diagnosis.kt](../../app/src/main/java/dev/axiomcap/Diagnosis.kt#L13) | 2、4 | 从记录聚合解析状态、失败原因和不完整计数。收口透传候选判断与策略保存，复用 Go TLS 校验 | 采集当前设备状态、确认及本地化说明。历史结论与当前设备能力分栏 |
| [Passive.kt](../../app/src/main/java/dev/axiomcap/Passive.kt#L29) | 2 | CheckSummary 和 groupedFindings，区分检查项数、命中记录数、未完成数。按插件、版本、规则与目标分组 | 严重度样式、详情展开和证据导航 |
| [MessageHistory.kt](../../app/src/main/java/dev/axiomcap/MessageHistory.kt#L15) | 2 | 由 Go 根据明确的查询范围得到候选连接，再使用现有 messages，保持原始序号 | 翻页、方向选择、点击定位 |
| [Annotations.kt](../../app/src/main/java/dev/axiomcap/Annotations.kt#L36) | 2、5 | 统一 annotated 条件，复用现有注释与批量标记校验，写入后通知其他端 | 调色板、备注输入、颜色渲染 |
| [CaptureMoments.kt](../../app/src/main/java/dev/axiomcap/CaptureMoments.kt#L21) | 2、3 | 核心已有打点。按标记限定的时间段统一按左闭右开计算，暂停采集走控制入口 | 标记插入位置、暂停列表、唤起目标应用与按钮 |
| [SelectRecords.kt](../../app/src/main/java/dev/axiomcap/SelectRecords.kt#L22) | 2、5 | 冻结选中集合及顺序、校验缺失记录和操作可用性。批量标注沿用 Go 原子检查 | 勾选、在选择框内再次搜索和显示隐藏项数 |

## 4. 会话、存档与文件

[recordOpen](../../engine/recording_history.go#L215) 会填充共享工作集。[recordPage、recordDetail 与 recordSlice](../../engine/recording_read.go#L348) 能单独读取存档。远程读操作应走后者，明确返回实际覆盖的数据。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Sessions.kt](../../app/src/main/java/dev/axiomcap/Sessions.kt#L14) | 1、2、5 | Session、sessions 合并内存和落盘摘要，冷历史搜索用 recordMatch。Go 根据存档索引和冻结选区选择完整来源，删除前复核工作集和存档文件 | 应用显示名、历史页的筛选输入、当前选中的会话和弹窗 |
| [RecordingStore.kt](../../app/src/main/java/dev/axiomcap/RecordingStore.kt#L71) | 1、3、5 | 将活动、收尾、未完整写入、保存量和配额映射为统一状态。选项档位与引擎可接受范围分开 | 提供私有目录、剩余空间事实、ContentResolver、FD 所有权交接和临时图片 |
| [Recordings.kt](../../app/src/main/java/dev/axiomcap/Recordings.kt#L65) | 1、2 | 封装磁盘页、单条记录、各侧可读长度与损坏状态。对外使用记录引用和游标，内部解析 Offset | 分页控件、重试、原生文件保存 |
| [SessionImport.kt](../../app/src/main/java/dev/axiomcap/SessionImport.kt#L38) | 5 | Go 复用离线 HTTP、HAR 和 JSON 解析器。预览与提交绑定文件、原始协议及被移出记录的版本 | 系统选取文件、样例资源、显示名称和读取句柄 |
| [SessionExport.kt](../../app/src/main/java/dev/axiomcap/SessionExport.kt#L28) | 5 | Go 绑定选区顺序、来源、报文版本及时间标记范围，流式校验输出后再申请写入句柄 | 文件选择器、MIME、扩展名和结果提示 |

## 5. 详情、解析与对比

**阶段 2C**　[CoreMessages.kt](../../app/src/main/java/dev/axiomcap/CoreMessages.kt)从本机详情取得 Go 计算的版本和查询预览。`snapshot_inspect`、`snapshot_compare` 只处理 Android 当前冻结报文，旧 Kotlin 算法用于同输入对照和本机兼容。按引用读取的 `records_inspect`、`records_compare` 由 [CoreReader.kt](../../app/src/main/java/dev/axiomcap/CoreReader.kt)、网页和 MCP 共用。具体边界见[详情与对比](CORE-COMPARE.md)。

已有 [Go 正文预览](../../engine/preview.go)、[转换](../../engine/decoder.go)、[智能解码](../../engine/smart_decode.go)、[类型库](../../engine/proto_library.go)和[消息解码](../../engine/proto_decode.go)。先统一对比所用的原始数据、解析结果、截断和错误。可见区域内的排版、折叠和高亮由客户端决定。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Detail.kt](../../app/src/main/java/dev/axiomcap/Detail.kt#L330) | 1、2、4、5 | 规范 Request、Sent、Response、Delivered 的选择与回退，给出可用动作和原因。按来源、CanReplay、握手状态等判断，支持从记录生成规则草稿 | 选中的页签和版本、弹窗、导航、展示文案 |
| [Comparison.kt](../../app/src/main/java/dev/axiomcap/Comparison.kt#L22) | 2 | relatedRequests 在同会话查同 Origin、方法和去查询串的编码路径，缺 Origin 时核对主机、端口和协议。排除自己、等待中和重放子项。结果是候选，不能据此断言发生了重试 | 左右选中项、前后顺序与跳转 |
| [ComparisonData.kt](../../app/src/main/java/dev/axiomcap/ComparisonData.kt#L138) | 2 | comparisonMessage 与 compareMessages 决定原始或修改版本，对比重复参数、头与尾部字段、结构化 JSON、限长文本和字节偏移。保留退化提示 | 差异行样式、折叠与滚动 |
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

[Rule.matches](../../engine/model.go#L302)、[脚本匹配](../../engine/script.go)、[改写执行](../../engine/rewrite.go)和[重放](../../engine/http.go#L714)已有 Go 实现。配置预览与实际执行应共享同一套规范化和匹配逻辑。保存配置与处理一条正在等待的记录需要分开授权。

| Kotlin 入口 | 阶段 | 业务决策与 Go 复用 | Android 或客户端保留 |
| --- | --- | --- | --- |
| [Rules.kt](../../app/src/main/java/dev/axiomcap/Rules.kt#L479) | 4、5 | 规则校验与规范化、样本预览、命中汇总、复制到防护时默认禁用。临时拦截和复制预览的简化比较改用执行匹配器。处理等待项时复核期限与可执行状态 | 表单、倒计时、确认和命中跳转 |
| [Editor.kt](../../app/src/main/java/dev/axiomcap/Editor.kt#L21) | 5 | [Go 编辑校验](../../engine/mutation_local_traffic.go)按引用取源，处理重复头、正文和尾部字段。提交时复核断点阶段、期限或重放影响 | 未提交内容、光标和变更预览界面 |
| [ReplayDrafts.kt](../../app/src/main/java/dev/axiomcap/ReplayDrafts.kt#L26) | 5 | 提交引用包含会话、记录及当前行版本。手机在内存中按会话和记录隔离快速草稿与命名副本，最多 12 份、合计 2 MiB | 默认每端独立的内存草稿，命名、切换和删除。不能自动把草稿共享给其他调用方 |
| [ReplayHistory.kt](../../app/src/main/java/dev/axiomcap/ReplayHistory.kt#L15) | 2、5 | Go relations 按同会话的父子 ID 查重放历史，处理缺失祖先和环。replayFamily 只在快照已替换时兼容旧视图 | 版本选择和原记录跳转 |
| [PacketEditor.kt](../../app/src/main/java/dev/axiomcap/PacketEditor.kt#L99) | 4 | 把改动、样本和预览结果绑定，保存前复查。样本失效时让调用方重选 | 表单、预览选择、未提交的编辑 |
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
| [Plugins.kt](../../app/src/main/java/dev/axiomcap/Plugins.kt#L158) | 2、4 | 合并 AppPlugin.matches 与运行时的范围判定。迁移 PluginTagIndex 的分批调度、错误和缓存失效。记录版本、插件版本、配置与授权变化都要使旧结果失效 | 安装列表呈现、任务进度和重试交互 |
| [PluginSources.kt](../../app/src/main/java/dev/axiomcap/PluginSources.kt#L42) | 4 | 订阅源校验、目录版本与摘要、包身份及更新判定。复用 Go 校验，迁移 pluginCatalogs 中的业务配置 | 宿主按批准的来源获取受限输入，负责文件与确认交互 |
| [PluginPage.kt](../../app/src/main/java/dev/axiomcap/PluginPage.kt#L273) | 4 | 统一配置字段、授权范围、保存和禁用约束。根据授权决定样本与数据可见性 | 设置表单、预览、设备确认 |
| [PluginViews.kt](../../app/src/main/java/dev/axiomcap/PluginViews.kt#L123) | 4 | 将可调用动作、输入校验、结果与输入版本的关联纳入核心。复用插件运行时 | 原生面板和导出文件选择 |
| [NetworkPlugin.kt](../../app/src/main/java/dev/axiomcap/NetworkPlugin.kt#L109) | 4 | 整理目标范围和模拟预览、确认及失效条件，生效前复核会话和配置 | 应用候选、本机确认、状态横幅 |

## 8. 从功能入口反查遗漏

### 跨端任务清单

截至 `29d1718`，[Feature](../../app/src/main/java/dev/axiomcap/Features.kt#L39) 含基线 38 个入口和新增的 `REMOTE`。一个入口可对应多个任务，同一任务也可从多个入口发起。「已开放」按 Web 与 MCP 共用的 [v1 契约](remote-v1.yaml)登记，实际可用性还取决于设备、授权和数据范围。阶段 8 逐项补各端入口与实测记录，见[剩余验收事项](CORE-VALIDATION.md#剩余验收事项)。

| 手机入口 | 已开放的远程任务 | 需本机继续、纯界面或待实现 |
| --- | --- | --- |
| `REMOTE` | [配对与能力查询](CORE-LAN.md)，Web 与 MCP 分开申请 | 需本机继续　开启监听、批准或撤销、待命开关、Root 电池设置 |
| `HISTORY` | 查询可见会话、区分工作集与存档、分页、详情、完整性、历史搜索和申请删除 | 需本机继续　确认删除 |
| `FILTER`、`SEARCH`、`SCOPE`、`SELECT` | [组合查询和全文匹配](CORE-QUERY.md)、保存范围与预设、按选区批量标注和导出 | 纯界面　各端独立维护选中状态和列表位置 |
| `RANK`、`TIMELINE`、`SITES`、`DIAGNOSIS` | [耗时、路由分组、诊断及关联记录](CORE-ANALYSIS.md) | 纯界面　图表布局、展开和跳转 |
| `MESSAGES`、`COMPARE` | [消息检索](CORE-EXTENSIONS.md)、[按记录及报文版本对比](CORE-COMPARE.md) | 纯界面　左右选择、着色、折叠 |
| `DECODER` | 按授权查看报文内容和字节预览 | **待实现**　独立的受限字节转换和智能解码 |
| `PROTOBUF` | 查看类型库，申请导入、选择和移除分组 | **待实现**　按方向、帧和类型解码指定报文 |
| `HTTPS`、`UNPIN`、`METHOD`、`GUIDE` | 查看采集状态，配置支持的后端和 HTTPS 策略 | 需本机继续　设备增强、证书和系统权限。说明页属纯界面 |
| `OPTIONS`、`TARGET`、`NEW` | [按批准配置启停](CORE-CONTROL.md)、维护目标应用、分组和存储配额 | 需本机继续　Root 代理启动、替换已有 VPN。外观偏好各端独立 |
| `BREAKPOINTS`、`INTERCEPT`、`GUARD` | 保存持久规则，申请原样放行或终止等待项 | **待实现**　指定样本的规则匹配预览。临时拦截、防护目标和编辑报文目前在手机操作 |
| `QUICK`、`SCRIPT`、`REWRITES`、`ORDER` | [预览配置变更、保存、启停及调序](CORE-CONFIG.md) | **待实现**　单独检查脚本、用指定样本试跑。保存仍需手机确认 |
| `CHECKS`、`WEAK`、`MOCK`、`JSON`、`PLUGIN_TOOLS` | 查看已有被动检查结果和插件标签 | **待实现**　按插件贡献和授权发现工具及会话动作，区分只读与改变状态的操作 |
| `LIBRARY`、`INSTALLED`、`IMPORT_PLUGIN` | 管理插件订阅源并申请刷新 | 需本机继续　安装、更新、卸载和变更插件授权 |
| `DRAFTS` | 查询重放关系，按工作集引用申请重放已保留版本 | 需本机继续　编辑、管理和发送手机草稿 |
| `IMPORT`、`EXPORT` | [分块文件交换、预览、提交与授权下载](CORE-MUTATIONS.md) | 需本机继续　审批远端请求，选择手机上的系统文件 |

阶段 8 验收时分别对照 [Android 编解码](../../app/src/main/java/dev/axiomcap/Decoder.kt)、[Protobuf 消息](../../app/src/main/java/dev/axiomcap/ProtoMessage.kt)、[规则匹配](../../app/src/main/java/dev/axiomcap/Rules.kt)、[脚本试跑](../../app/src/main/java/dev/axiomcap/ScriptEditor.kt)和[插件贡献](../plugins.md)。用同一份授权样本核对 Web 与 MCP 的结果、版本和限制。内部命令名只供实现定位，新增任务须单独定义权限和契约。

以下入口不单独增加 Feature 数量。列表暂停、折叠树形、复制文本和页面跳转仍由各端本地处理。

| 入口 | 操作与现状 | 阶段 |
| --- | --- | --- |
| [详情与菜单](../../app/src/main/java/dev/axiomcap/Detail.kt#L442) | 按引用核对有限详情已有进程内读操作。报文对比、标注、导出和重放已接入 Go 校验。详情菜单、规则草稿与脚本试跑界面由手机负责 | 1、2、4、5 |
| [批量选择](../../app/src/main/java/dev/axiomcap/SelectRecords.kt#L48) | 全选结果、移除失效项、按顺序对比、批量标色、导出。提交时复核选区，不能因隐藏项或新记录改变范围 | 2、5 |
| [服务通知](../../app/src/main/java/dev/axiomcap/CaptureService.kt#L75) | 打点、停止抓包、关闭防护。有等待项时回到手机确认 | 3 |
| [磁贴](../../app/src/main/java/dev/axiomcap/CaptureShortcuts.kt#L49)和[悬浮窗](../../app/src/main/java/dev/axiomcap/FloatingControls.kt#L155) | 磁贴发起启停。悬浮窗暂停、继续、打点和返回工作区。解锁与跳转保留在 Android | 3 |
| [插件贡献](../../app/src/main/java/dev/axiomcap/Plugins.kt#L145) | 由启用的插件枚举工具、会话动作、检查器和标注等。安装、授权、启停与卸载后更新可用性。首批只读查询不运行插件 | 2、4、5 |

## 9. 从 Go 内部命令反查职责

下表覆盖基线 [Engine.execute](../../engine/api.go#L120) 的 59 个顶层命令名。这里记录的是已有引擎能力和复用边界。客户端使用[面向任务的操作](AI-REMOTE.md)，不直接接收内部命令或完整返回值。一个内部命令可以承载多个子动作，同一业务任务也可能需要多个内部调用。

| 领域 | 基线中的命令名 | 迁移时需要做的判断 |
| --- | --- | --- |
| 实时状态与记录 | `health`、`traffic`、`captureView`、`snapshot`、`detail`、`guardHits` | 先限定调用者可见范围，区分采集、防护和会话状态。快照含全局顺序，详情按会话和记录共同校验 |
| 采集控制 | `switch`、`pauseCapture`、`resumeCapture`、`markMoment` | 宿主执行系统操作，控制绑定会话。暂停列表仍由客户端管理 |
| 存档查询 | `recordList`、`recordStatus`、`recordMatch`、`recordPage`、`recordDetail`、`recordBodyInfo`、`recordSlice` | 允许只读分页和按需切片，分别处理活动、收尾、损坏和已关闭状态 |
| 变更回执 | `operations_get`、`sessionImportPreview` / `sessionImport`、`sessionExportPreview` / `sessionExport`、`sessionDeletePreview` / `sessionDelete`、`schemaChangePreview` / `schemaChange` | 仅同一手机进程可消费本机预览。选择器 URI 留在 Android，已提交的操作只查状态 |
| 存档变更与输出 | `recordOpen`、`recordExport`、`recordDelete` | 打开会话会影响内存工作集，正文导出与删除需独立授权 |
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
| 记录与状态 | [阻断和交付状态](../../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt#L705)、[快照顺序](../../engine/engine_test.go#L681)、[淘汰按会话计数](../../engine/https_policy_test.go#L65)、[超出内存的历史会话](../../engine/recording_history_test.go#L17) |
| 范围与查询 | [转义路径与端口](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L111)、[负向查询和预设](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L204)、[标签失败](../../app/src/androidTest/java/dev/axiomcap/PluginTest.kt#L430)、[容量上限时的搜索](../../engine/history_test.go#L207)、[消息分页](../../engine/message_history_test.go#L12) |
| 时间与对比 | [打点区间](../../app/src/androidTest/java/dev/axiomcap/CaptureControlsTest.kt#L27)、[分位数与等待](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L318)、[同路由候选](../../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt#L419)、[重名键、长文本和字节](../../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt#L637) |
| 采集控制 | [暂停与待处理项](../../engine/capture_pause_test.go#L30)、[调试与防护切换](../../engine/engine_test.go#L293)、[分组、会话与防护独立](../../app/src/androidTest/java/dev/axiomcap/CaptureAppsTest.kt#L176) |
| 配置与改写 | [损坏的 HTTPS 偏好](../../app/src/androidTest/java/dev/axiomcap/CaptureControlsTest.kt#L48)、[Kotlin 顺序与覆盖提示](../../app/src/androidTest/java/dev/axiomcap/PluginTest.kt#L621)、[Go 混合改写顺序](../../engine/plugin_test.go#L459) |
| 变更与文件 | [重放关系](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L397)、[草稿限制](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt#L417)、[批量标注](../../engine/history_test.go#L13)、[文件替换](../../app/src/androidTest/java/dev/axiomcap/SessionFileTest.kt#L182)、[确认绑定与淘汰](../../engine/json_import_test.go#L167) |
