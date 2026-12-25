# 阶段 1 · 远程只读测试连接

[重构方案](CORE-REFACTOR.md) · [查询口径](CORE-READ.md) · [OpenAPI 3.1](remote-v1.yaml) · [验收矩阵](CORE-VALIDATION.md)

2026-12-23，基于 `1728f2d`。这次交付 PR 3 的受限测试路径。手机在用户主动开启后提供同源网页和五项只读操作，电脑上的 MCP 适配器通过同一接口查询。数据只来自手机上的 Go 引擎。关闭工作区后无需界面轮询，应用进程仍须存活。

**阶段 2A 更新**　网页的「更多筛选」和 MCP 的 `records_list.filter` 已接入[统一查询](CORE-QUERY.md)。下方 503 示例无需额外权限。

**阶段 2B 更新**　[统计与关联](CORE-ANALYSIS.md)新增 `records_analyze`。查看站点分组和同目标请求时需额外授权匹配地址。

**阶段 2C 更新**　[详情与对比](CORE-COMPARE.md)新增 `records_inspect` 和 `records_compare`。仅核对状态、耗时和大小时选 `summary` 即可。若要查看参数、原文或内容差异，在第 3、4 步分别选择需要的「报文读取与对比」权限。

**阶段 2D 更新**　[扩展分析](CORE-EXTENSIONS.md)新增 `records_messages`、`records_checks`、`records_tags`。在「报文读取与对比」分别授权消息预览、已有检查结果和运行已启用的标签插件，三项均默认关闭。

**阶段 3 更新**　入口改名为「远程连接」。[采集控制](CORE-CONTROL.md)须逐项授权，默认全部关闭。下方只读样例无需勾选控制。授权启动时可不选读取会话，新会话的记录仍需单独授权。

**阶段 3.1 更新**　[独立待命](CORE-STANDBY.md)增加两个本机保活开关。下方样例仍可在默认关闭时执行。

**阶段 4 更新**　[跨端配置](CORE-CONFIG.md)有独立的查看和申请修改权限，默认关闭。除下次抓包设置外，另有六个可分别授权的配置域。可只授权设置，无需选择会话。手机确认每次变更后才可保存。

**阶段 5 更新**　[记录变更、文件和处置](CORE-MUTATIONS.md)分别授权。在「标注、文件与处置」中选择权限。标注可立即更新，其他变更须逐次在手机审核。只读样例无需勾选变更。

**阶段 6 更新**　下文保留 ADB 回环路径。在同一子网使用[局域网 HTTPS](CORE-LAN.md)时，改用连接程序和本次证书指纹，省去端口转发。

**阶段 8 更新**　在「解码、预览与插件工具」中逐项授权。[离线分析](CORE-TOOLS.md)可按记录运行，独立编解码与语法检查无需选择会话。

**阶段 9 更新**　[阶段 9 验收](CORE-REFACTOR.md#阶段-9-旧实现清理与发布验收)已用 macOS Edge 和 Codex CLI 的 MCP 客户端核对下方 503 样例、撤销、重新配对和断连。

## 用商城样例核对网页和 MCP

1. 在独立测试设备上打开 AxiomCap，从「工具 → 导入记录」导入内置 `shop.har`。返回「工具 → 远程连接」，点「开启 30 分钟」。开始抓包和开启远程互相独立。
2. 在可信电脑上将 `ANDROID_SERIAL` 设为测试设备序列号，`PORT` 设为手机显示的随机端口。在项目根目录执行下面的命令。两端端口必须相同，已有转发占用时请先检查归属。

   ```sh
   adb -s "$ANDROID_SERIAL" forward --no-rebind "tcp:$PORT" "tcp:$PORT"
   mkdir -p build
   (cd tools/axiom-mcp && go build -o ../../build/axiom-mcp .)
   ```

3. 在电脑浏览器打开手机显示的 `http://127.0.0.1:端口/`，点「申请配对」。对照两端显示的六位核对码，手机点「核对」，只选这次商城会话并授权。核对码只用于人工比对。看到自己没有发起的申请时请拒绝。
4. 为 MCP 客户端添加一个 stdio 服务，命令为上一步生成的 `build/axiom-mcp` 的绝对路径，参数为 `["-port", "手机显示的端口数字"]`。先调用无参数 `pair`，在手机对照 **AI · MCP** 请求的核对码并独立授权同一会话。云端模型可能接收查询结果，请先确认允许披露这些摘要。
5. 退出工作区，在网页选「已关闭存档」，上游状态码填 `503`，点「查询」并打开唯一一行。让 MCP 客户端依次调用 `capabilities` 和 `sessions_list`，取授权会话的 `sessionId`，再调用 `records_list` 和 `records_get`。下例中的引用和版本从本次结果复制。

   ```json
   {
     "sessionId": "<sessions_list 返回的 sessionId>",
     "source": "closedHistory",
     "filter": {"upstreamCode": 503}
   }
   ```

   ```json
   {
     "ref": {
       "instanceId": "<items[0].ref.instanceId>",
       "sessionId": "<items[0].ref.sessionId>",
       "recordId": "<items[0].ref.recordId>"
     },
     "source": "closedHistory",
     "version": "<records_list 返回的 version>"
   }
   ```

6. 两端都应得到 GET、上游 503、耗时 910 ms。用网页的「复制完整引用」逐项核对三个 ID。核对工作集时明确改用 `workingSet` 并重取列表版本。只凭状态码或耗时无法确认是同一条记录。
7. 在手机撤销 AI 后，用原引用再次请求应得到 `unauthorized`，网页仍可刷新。测试结束后点「关闭远程并撤销全部授权」，再在电脑执行 `adb -s "$ANDROID_SERIAL" forward --remove "tcp:$PORT"`。

## 授权、断连和限制

- **只供受控测试**。监听地址固定为手机 `127.0.0.1`。HTTP 使用明文，只在可信设备与受控转发环境测试。不能将端口转发给其他机器。局域网身份属于另一种连接方式，需先关闭回环再手动开启。
- **两端单独确认**。每个角色只能有一个待确认或已授权的客户端。申请最多保留 2 分钟，授权随本次 30 分钟窗口结束。只读时每端选择 1–16 个会话，允许读取已有和后续记录摘要及有限详情。设备采集状态默认关闭，单独勾选后可以查看运行模式和暂停状态，未授权会话的 ID 会隐藏。授权范围固定，修改范围需先撤销。
- **敏感条件单独勾选**。设备上展开「额外查询权限」可分别允许应用与地址、标记与备注、头和尾部字段、正文预览、消息。默认全部关闭。客户端先读 `capabilities.queryFields`，再按[权限表](CORE-QUERY.md#远程匹配权限)组合条件。即使看不到原文，反复查询也可能推断其中的内容。
- **报文原文单独授权**。「报文读取与对比」中的完整网址与查询参数、头与 Cookie、正文与字节默认全部关闭。授权后 `capabilities.detailFields` 分别列出 `url`、`headers`、`bodies`。同名查询权限只允许匹配。请留意网址、Cookie、凭据和正文都可能包含敏感信息，MCP 返回值可能进入云端模型的上下文。
- **凭据仅存内存**。`POST /v1/pair` 只接收 `client`。网页由同源 `Origin` 标识，MCP 请求不带 `Origin`。角色声明不证明身份。客户端保留随机令牌，以 `Authorization: Bearer` 发送，手机批准前读请求返回 `needs_device_action`。MCP 的 `pair` 工具只返回核对码和申请期限。网页刷新或 MCP 进程重启后需在手机撤销旧授权再申请。已交付的数据无法收回。
- **只读边界**。HTTP 只接收 [OpenAPI 中列出的 POST 操作](remote-v1.yaml)，读取请求体上限 4096 字节。已授权的新增配置域 `config_preview` 最多 256 KiB，`records_annotate` 和 `session_export` 最多 64 KiB，`files_stage` 最多 257 KiB。会话、计数、游标和详情均受同一授权约束。引用本身不授予权限。列表和 `records_analyze` 不返回报文原文。`records_get` 仅在授予 `notes` 或工作集标注权限时返回对应范围的色标和备注。报文读取、对比及扩展分析分别按 `detailFields` 返回相应内容。内部票据、文件路径和存档偏移不对外开放。
- **覆盖和一致性**。每页最多 80 条，网页每页取 40 条记录。区分 `upstreamCode`、`clientCode`、`grpcStatus` 和 `isFailure`。有 `nextCursor` 就能继续取页，包括空页。遇到 `cursor_expired` 或 `revision_conflict` 重查首页。扫描进度、淘汰、漏记和不完整记录见[只读查询口径](CORE-READ.md)。
- **断线和撤销**。连接上限为 12，每条连接只处理一个请求。读取请求头、请求体、执行业务和写响应分别设有超时。单次读操作限时 5 秒，存档读取、工作集全文检索、按引用检查和对比共用两个并发名额。断连取消当前读取。网页检测到断线后清空页面，恢复原转发后点「重新连接」重取首页。手机撤销会取消该客户端的任务并关闭对应连接，重授权不会复用旧游标。进程退出后所有令牌失效。
- **实现位置**。[Android 授权页](../../app/src/main/java/dev/axiomcap/RemoteAccess.kt)只通过 JNI 管理[监听与授权](../../engine/remote.go)。[HTTP 适配器](../../engine/remote_http.go)调用受限读者与授权控制操作，未接入内部命令分发。[网页](../../engine/remote_web/)随 Go 库打包。[MCP stdio](../../tools/axiom-mcp/)使用独立 Go 模块，在 ADB 模式固定连接电脑回环地址，禁用代理和重定向，不把 SDK 引入 APK。

## 复验命令

```sh
(cd engine && go vet ./... && go test -race -count=1 ./...)
(cd tools/axiom-mcp && go vet ./... && go test -race -count=1 ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class 'dev.axiomcap.RemoteReadTest,dev.axiomcap.CoreReadTest,dev.axiomcap.WorkspaceRedesignTest#finderResolvesAliasesAndOpensTheCorrectRuleTab,dev.axiomcap.ObserverTest#readOnlySubscriptionAndStop' dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

## 本次验证

| 环境 | 结果 |
| --- | --- |
| Go 1.26.5，macOS arm64 | 两个模块均通过 vet 和竞态检测。引擎 224 个顶层测试，含 5 个[远程测试](../../engine/remote_test.go)。另有 1 个 [MCP SDK 客户端测试](../../tools/axiom-mcp/main_test.go)。覆盖跨会话、错误来源、拒绝和撤销、过期、慢连接及扫描中断。 |
| Android 构建 | Debug、Release、测试 APK 及 5 个本地单元测试通过。Debug Lint 无错误，5 条依赖版本提示。两个 ABI 的 Go 库均含网页资源。只改 HTML 即可触发 buildEngine 重建。跳过独立的 buildZygisk 任务。 |
| Android 12 API 31 / Android 17 API 37，arm64 模拟器 | 两台各通过上面相同的 9 项插桩测试。[远程测试](../../app/src/androidTest/java/dev/axiomcap/RemoteReadTest.kt)在关闭 Activity 后读取导入存档，另用本地观察样例驱动 CaptureService，在工作区不可见时读取活动会话，验证关闭远程不停止采集、停采后仍可读取存档。 |
| macOS Edge 与 MCP stdio 经 ADB 连接 Android 17 模拟器 | 各自配对，退出工作区后查询内置商城存档，三个引用字段、503 和 910 ms 一致。中断并恢复 ADB 转发后，网页清空旧数据并重取首页，MCP 也能重连。单独撤销 MCP 后，网页仍能读取。撤销网页后，网页清空结果。使用本地协议客户端，未把样例交给云端模型。 |

两台模拟器各额外连续复跑 3 轮远程测试，均通过。MCP 适配器已在 macOS arm64 运行，并交叉编译通过 Windows 与 Linux amd64，后两者未运行。

后续已验证[短时待命](CORE-STANDBY.md)及[真机局域网配对](CORE-LAN.md#本次验证记录)。真机长时锁屏、切网、进程回收、功耗、不同桌面系统和实际 MCP 客户端的复验见[剩余验收事项](CORE-VALIDATION.md#剩余验收事项)。
