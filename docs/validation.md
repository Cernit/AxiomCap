# 0.1 验收记录

以下结果限于所列样本。当前工作区的设计与验收场景见[抓包工作区](design/CAPTURE-FIRST.md#实现与验收)。

## 大会话导入和重新导出

2026-12-29。[流式读写测试](../engine/import_stream_test.go)在宿主机按块生成合成文件，用尾部 JSON 空白补到精确的输入上限。预览和确认分别读取文件。导入后重开存档，导出整个会话，再用新引擎重新导入。

| 样本 | 结果 |
| --- | --- |
| 8 GiB AxiomCap JSON，150,000 条，其中 47 条含大正文 | 导出 8,492,844,790 字节，再导入仍有 150,000 条。核对原始请求、响应的 SHA-256，包含单侧 64 MiB 的样本。重放关系、报文版本和时间标记保留，最近 500 条进入工作集 |
| 512 MiB HAR，5 条 | 导出 448,773,143 字节，再导入仍有 5 条。核对跨 64 KiB 边界的 UTF-8 文本、转义字符和 Base64 二进制响应 |
| 文件、记录条数或单侧正文超限 | 超出 1 字节或 1 条即拒绝。文件尾损坏、标记非法或预览后文件变化时清理临时存档，原有工作集不变 |
| 工作集达到 500 条或 16 MiB | 等待中的记录保留。较早的导入记录仍可从磁盘分页读出 |

在仓库根目录运行以下命令。第二条会同时占用原文件、导出文件、暂存文件和存档的磁盘空间，建议预留 35 GiB。只需要较小样本时可去掉 `AXIOM_LARGE_SESSION=full`。

```sh
(cd engine && go test -count=1 -run '^Test(Archive|Streamed|ImportRejectsOversized|ImportedPartial|StagedSession)' .)
(cd engine && AXIOM_LARGE_SESSION=full GOMEMLIMIT=128MiB go test -count=1 -timeout 30m -v -run '^TestStreamed(SessionRoundTrip|HARTextAndBinary)$' .)
```

Android 12（4 KiB 页）和 Android 17（16 KiB 页）ARM64 模拟器各通过 20 项相关测试。[Android 文件测试](../app/src/androidTest/java/dev/axiomcap/SessionFileTest.kt)用本机文件描述符导入 520 条、超过 32 MiB 的会话，重新打开后读取首条响应末尾 3 字节，再导出、导入并重复核对。[导入面板测试](../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt)核对 520 条保存、500 条缓存的预览，确认后按最早时间排序，打开缓存外的第一条记录。GiB 级压力测试只在宿主机上执行。

## 配对电脑的大文件传输

2026-12-29。[配对往返测试](../engine/transfer_roundtrip_test.go)用临时配对身份和本机回环 TLS 接口逐块上传以上两份上限样本。手机引擎导入并导出整个已关闭存档后，测试端按 `next` 读取每个分块，同一台电脑用新上传编号逐块传回并再次导入。两份文件的导出字节数、重新导入的条数与上表一致。两次导入都读取了首条记录并核对大正文的 SHA-256，缓存数量和字节数未超过原上限。

[存储与过期测试](../engine/transfer_space_test.go)覆盖两台电脑的并发预留、重复分块、长时间读文件、上传和下载续期、闲置回收及中途丢失可用空间。首条记录落盘后模拟空间不足，临时目录被移除，原有工作集不变。恢复空间后可用原文件重试。导出失败时不会生成可下载的文件引用。

[网页测试](../tools/phase7/remote_web.test.mjs)检查分块写入、过大文件、取消保存、异常偏移、电脑空间不足和长任务轮询。确认手机建档失败后，手动重试会复用同一上传文件并生成新的操作编号。更换文件或引用过期后重新上传。[MCP 测试](../tools/axiomcap-mcp/mutations_test.go)覆盖 8 GiB 文件最后一字节的偏移和超出上限的请求。

在 Android 12 和 Android 17 ARM64 模拟器上，除上述 20 项本机测试外，另各通过 4 项[配对文件测试](../app/src/androidTest/java/dev/axiomcap/CoreMutationsTest.kt)。超过 32 MiB 的 JSON 由模拟器内的配对客户端按 192 KiB 分块上传、导入、导出并传回。两次导入均保存 520 条、缓存 500 条，磁盘内首条响应的末尾均为 `xyz`。两台模拟器另用声明大小为 8 GiB、首块仅 1 字节的上传检查额度，未在模拟器上生成 8 GiB 文件。

执行最后一条命令前建议预留 35 GiB 磁盘空间。去掉 `AXIOM_LARGE_SESSION=full` 可使用小样本。去掉 `AXIOM_TRANSFER_HTTP=1` 时，首尾分块和跨 2 GiB、4 GiB 的分块仍经过 TLS，其余分块直接调用同一套传输函数。

```sh
node --test tools/phase7/remote_web.test.mjs
(cd tools/axiomcap-mcp && go test -count=1 ./...)
(cd engine && go test -race -count=1 -run '^Test(Paired|Transfer|SessionTransfer|StagedSession|FileChunk)' .)
(cd engine && AXIOM_LARGE_SESSION=full AXIOM_TRANSFER_HTTP=1 GOMEMLIMIT=128MiB go test -count=1 -timeout 45m -v -run '^TestPairedSessionRoundTrip$' .)
```

## 双向连接内容与 Root 原始包

2026-12-28。在隔离的 Android 12 ARM64 userdebug 模拟器上，使用独占 UID 的测试客户端和宿主机回环回显服务，核对[连接内容和 IP 包](packets.md)。在 Android 17 ARM64 模拟器（16 KiB 内存页）上另行复测了 VPN 与查看界面。未使用个人手机、实际聊天或外部测试服。

- [VPN 界面测试](../app/src/androidTest/java/dev/axiomcap/CaptureVpnTest.kt)关闭原始包录制，从实时详情打开上行和下行，分别核对三次写入组成的 17 字节 TCP 文本。停采后从历史详情打开 UDP 数据报，检查方向、长度和相邻记录切换。
- [Root 转发测试](../app/src/androidTest/java/dev/axiomcap/RootProxyTest.kt)分别使用普通 IPv4 TCP REDIRECT 和开启原始包的双栈 TUN。两种模式均逐字节核对 TCP 上下行，以及同一 UDP 套接字发往两个端口的 17、1,350、4,096 字节数据报和回包。原始包模式还核对了同一端口的 TCP 和 UDP 双向包、导出文件长度和 PCAPNG 文件头。模拟部分转发路径不可用时，原始包模式在关联 OUTPUT 前退出。
- [Go 转发测试](../engine/transport_content_test.go)与[存储测试](../engine/internal/packets/payload_test.go)覆盖空数据报、65,507 字节数据报、超过 10 MiB 的 TCP 字节流、短写、暂停恢复、单方向缺口、队列溢出、配额、索引校验、重启读取和删除。[虚拟网卡测试](../engine/tun_protocol_test.go)核对 IPv4 与 IPv6 上 HTTP/2 和 HTTP/3 的应用侧双向内容与 IP 包。

复验时按[Root 透明代理的 UDP 和 HTTP/3](#root-透明代理的-udp-和-http3)准备隔离模拟器、回显服务和测试客户端。在删除测试客户端前执行以下用例。第二条命令要求模拟器已经授予 AxiomCap VPN 权限，且没有其他 VPN 或抓包任务运行。

```sh
adb shell am instrument -w -e rootUdp yes -e class dev.axiomcap.RootProxyTest#emulatorUdp,dev.axiomcap.RootProxyTest#emulatorTunOnly,dev.axiomcap.RootProxyTest#emulatorIndependentPathsAndOwnership dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e contentVpn yes -e class dev.axiomcap.CaptureVpnTest#contentWithoutPackets dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

## Android 长会话列表

2026-12-27，在本机 Go 引擎和 ARM64 Android 12 模拟器上用合成记录复验。实时用例只向模拟器内的回环端口发送固定测试报文，未采集外部应用流量。

| 场景 | 验收结果 |
| --- | --- |
| 499 → 640 → 1,100 条 | 原请求停在屏幕相同位置，新记录提示先为 141 条，再为 601 条。点击后回到最新请求 |
| 打开第 1 条详情后新增 621 条 | 位置变为第 622/1,120 条，仍可切换相邻记录。返回列表后原请求位置保持不变 |
| 同一毫秒内开始的 3 条请求 | 第 2 条离开内存后才收到响应。更新前、更新后和重启后「最早在前」均保持原顺序 |
| 暂停列表后再接收 220 条 | 暂停时可按「最早在前」查看第一条，恢复后共 1,320 条。停止后仍可按相同顺序查看 |
| 打开多选后从 499 条增长到 1,120 条 | 全选、导出预览和批量标色只包含开始时的 499 条，停止后按颜色筛选仍为 499 条 |
| 已保存 1,240 条 | 排序、按异常筛选、正文搜索、跨页对比、备注和导出预览覆盖早期记录。页面重建和跨页切换详情后返回，列表仍停在第 631 条 |
| 全选 1,240 条 | 多选页重建后保留勾选和滚动位置。批量标色后按颜色筛选仍能查到全部 1,240 条 |
| 620 条带插件标签的记录 | 只有第一条有特定标签。标签统计、筛选和搜索都能定位该条 |
| 152 条较大的记录，内存内容超过 16 MiB | 第一条已经离开内存，仍能按「大正文」和「有发现」查回。另测旧索引文件可直接读取，原文件不变 |
| 5,200 条 JSON 与 700 条 HAR 导出 | 按文件内容校验条数和顺序。预览后新增请求不混入选区，已选请求变化时不打开目标文件 |
| 100,000 条短请求 | 在引擎的实时列表和冷启动存档中读回第一条。在模拟器重新打开历史，显示 100,000 条和 25,000 条异常，能按排序跳转、查看详情并检索第一条响应正文 |

在仓库根目录执行引擎测试。Android 用例见 [SessionRowsTest](../app/src/androidTest/java/dev/axiomcap/SessionRowsTest.kt) 和 [PluginTest](../app/src/androidTest/java/dev/axiomcap/PluginTest.kt)。在专用模拟器安装调试包和测试包并指定 `ANDROID_SERIAL` 后，用第二条命令启用大样本测试。

```sh
(cd engine && AXIOM_LARGE_SESSION=1 go test -run '^TestSession(Page|ListExport|Notes)' -count=1 -v .)
adb shell am instrument -w -e largeSession yes -e class dev.axiomcap.SessionRowsTest dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

大样本的每条短请求只写一帧。实际容量还受单次存储预算、可用空间和每个文件 150,000 帧的保护限制。同一请求的进度、检查结果和备注可能占用多帧。正文检索使用已保留的预览。测试未覆盖真机持续高流量时的帧率。

## 从历史会话恢复重发记录

2026-12-27，使用本机合成记录验证。打开历史会话后，重发器恢复该会话的列表和发送历史，点选后才打开标签。没有恢复未发送的编辑，也没有因打开历史而发送请求。

| 场景 | 验收结果 |
| --- | --- |
| 当前会话和所选历史会话不同 | 返回历史列表再点底栏「重发」，仍显示刚才选中的会话。右上角的重发入口也先显示列表 |
| 505 条记录，其中原请求、两次发送和单次独立重放均早于最近 500 条 | 已标记的原请求仍可打开。两次发送归在同一行，能查看各自响应。独立重放只在发送历史中出现 |
| 最近一次发送仍在内存，原请求和较早的发送只在存档 | 最近一次只显示一次。标签菜单可查看原请求，切换发送次数能读取较早的响应。切换工作区和删除会话会清理对应引用 |
| 601 条记录中标记 501 个原请求 | 保留全部 501 个标记，按加入顺序展示，其中 101 个从存档分批读取 |
| 冷启动后打开含 507 条记录的会话 | 引擎工作集载入 500 条，重发器显示 4 组请求、3 次发送。较早的那次响应正文与样本一致 |
| 只读原因 | 分别核对存档、导入、只读采集、非回环地址、请求未完成、正文缺失、超出大小限制和协议升级。可编辑范围保持不变 |

[存档测试](../engine/repeater_session_test.go)另行覆盖 16 MiB 上限、跨 80 条分页和缺失的原记录。列表摘要不返回请求头、查询参数、正文或可编辑版本号。Android 12（4 KiB 页）共通过 134 项不同用例，包含 133 项回归和后续新增的跨页标记测试。Android 17（16 KiB 页）通过 30 项重发器和相邻入口测试。

## 重发器的请求列表和发送历史

2026-12-27。底栏「重发」只列出已加入的请求、打开的标签和重发器的发送记录。旧验收记录里提到的重放草稿和命名副本已移除，当前入口见[重发器](design/REPEATER.md)。

| 操作 | 验收结果 |
| --- | --- |
| 加载会话，在重发器中打开「从记录选择」 | 普通抓包记录只在选择页出现。关闭选择页不会自动添加请求 |
| 从请求详情加入，修改后返回列表，再点同一条 | 选回原标签，保留本次编辑，发送次数不变 |
| 修改后关闭从记录创建的标签，再次打开 | 恢复原请求。未发送的空白标签关闭后消失。列表在本机仅另记原记录和标签的标识 |
| 对同一原请求分别发送、复制标签、再次加入但不发送 | 已发送的版本按标签归组，未发送的原请求可单独重开。只在独立重放中发送的记录可从「工具 → 工具箱 → 发送历史」查看 |
| 删除会话 | 关联标签和列表引用一并清除。其他工作区的标签不受影响 |

Android 12（4 KiB 页）通过 130 项工作区、记录和会话回归。Android 17（16 KiB 页）用含 7 条记录的模拟会话复核。两次发送归为一行，再加上两条主动选入的记录，冷启动后共显示 3 行。另选一条请求，将 `lang=zh` 改为 `lang=en`，未发送即关闭。重启后原请求仍为 `lang=zh`。同时检查了横屏和 320 dp 宽、1.5 倍字体的布局。

相关测试见[重发器](../app/src/androidTest/java/dev/axiomcap/RepeaterTest.kt)、[发送历史与对比](../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt)和[编辑器与记录清理](../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt)。

## 本地 VPN 原始包录制

2026-12-27。仅用隔离的 Android ARM64 模拟器、NetLab 和宿主机回环服务。抓包目标为独占 UID 的单个测试应用。未连接商业游戏或公司测试服。[使用说明](packets.md)包含入口、观察位置、存储限制和测试命令。

- **双向录制**。[引擎联测](../engine/tun_protocol_test.go)覆盖 IPv4 和 IPv6。[存储与读取测试](../engine/internal/packets/archive_test.go)覆盖暂停、队列拥塞、配额和连接上限、索引损坏、按序号定位、TCP 分帧和 PCAPNG 回读。[会话测试](../engine/packet_local_test.go)检查启动范围、普通记录、服务端先发端口和存储预算。
- **MCP 远程启动**。Android 12 和 Android 17（16 KiB 内存页）均通过[熄屏测试](../tools/phase7/README.md#负载与变更)。工作区关闭后由 MCP 预检、开启本次录制、暂停、打点、继续和停止。最终复验各完成 25 个 NetLab 回显请求，分别归档 250 和 256 个原始包，本机漏记均为 0。`sessions_list` 返回的最终包数、连接数和漏记数与各自的手机归档一致。另测手机选项继承、显式关闭、指定服务端先发端口、重复操作 ID 及下一次恢复默认值。两版系统各跑一轮混合 TCP/UDP，均为 8 条流、28 个包。旧版桌面程序无参数启动也通过。见[控制测试](../engine/capture_packets_test.go)和[MCP 参数测试](../tools/axiomcap-mcp/capture_test.go)。
- **主线合并复验**。2026-12-28 在 Android 12 模拟器和 `axiomcap-mcp 2.6.0` 上复测。熄屏远程启动的 25 次请求归档 250 个包。另一轮 540 次请求全部归档，共 5,403 个原始包，两轮本机漏记均为 0。网页和 MCP 分别用各自的游标核对最新记录，两轮分别核对 25 条和 80 条。
- **协议与界面**。Android 12 和 Android 17（16 KiB 内存页）分别完成 7 类合成 UDP 头部提示验证。长度字段为大端 2 字节的 TCP 样例分两次写入，读取两帧 `hello` 和 `08 2a`。手机端选取 KCP 样例的 24 字节段头后 3 字节，按 Protobuf 读出字段 1 的值 150。系统文件选择器和引擎直接导出的同一份 28 包样例逐字节一致。
- **短时对照**。Android 12 上保持本地 VPN，交替关闭与开启原始包，各 4 轮。每档预热 1 秒，测量 10 秒。每秒 60、128、960 次请求的 P99 往返时间分别由 2.641、2.319、2.946 ms 变为 2.516、2.356、2.902 ms。高频档每秒发 120 批，每批 8 包。数值按各档合并样本计算，差异受本机调度影响。
- **三种路径**。Android 17 上按直连、普通 VPN、VPN 开原始包各测一轮，再按相反顺序测一轮。每秒 960 次请求时，三者 P99 分别为 1.883、3.446 和 3.399 ms。每秒 60 次请求时，普通 VPN 首轮遇到一次 120.77 ms 的延迟尖峰，同期客户端发送也出现推迟，原因未确定。第二轮与另一次独立复测未再出现同等尖峰。以上数据不能证明录制可以降低延迟。
- **较长会话**。同机每档 90 秒另加 1 秒预热，104,468 次请求全部收到回显。普通列表保留 3 条记录，原始包共 208,936 个。逐包核对 PCAPNG 的方向、长度、序号及合成载荷，本机漏记计数均为 0。会话使用 83.91 MiB，导出文件 90,487,536 字节。模拟器数据不能预测真机游戏的帧时间、发热、弱网表现或服务器端丢包。

## Root 双栈转发和后台检测

选择「Root 透明代理」、以该模式打开应用或更换抓包范围后，后台自动检测转发能力。预检需要 Root 授权，使用独立的临时链、标记和路由表，不挂接 OUTPUT 或 PREROUTING，不接管应用流量。从首页或快捷磁贴开始抓包，无需等待预检。切换页面保留结果，停止后显示最近一次实际转发范围。「抓包方式」支持重新检测。

**TCP 路径**　[Root 脚本](../app/src/main/assets/root_proxy.sh)分别为 IPv4 和 IPv6 选择第一条可用路径。单个地址族缺少 NAT 表不影响另一个地址族。原始包录制单独要求双栈 TCP 和 UDP 全走 TUN，条件不足时在挂接 OUTPUT 前退出。

| 路径 | 启动条件与行为 |
| --- | --- |
| REDIRECT | 回环监听与该地址族的 NAT 重定向可用。原有连接通常不受启停影响。 |
| [内核 TPROXY](https://docs.kernel.org/networking/tproxy.html) | 透明监听、策略路由、PREROUTING 和本机中继自检通过。TCP 经回环交给内核，不需要 IPv6 NAT。 |
| TUN | 通过临时的 `acudp*` 网卡交给 gVisor。TCP 和 UDP 各用独立的转发链，共用该地址族的 TUN 策略路由。 |
| 直连 | 该地址族无可用 TCP 入口。界面标明未接管的范围。所有协议都无可用路径时，抓包不会启动。 |

**UDP 和 QUIC 路径**　每个地址族独立尝试 [UDP TPROXY](../engine/cmd/rootrelay/udp_linux.go)、TUN，最后才直连并提示。预检只验证透明绑定、规则和路由。抓包启动时还要通过本机双向自检。辅助进程从每条数据报获取原始目的地址，将 4096 字节随机数据经应用引擎回送，校验内容及来源地址和端口。自检不访问外网，不产生记录或流量统计。TCP 和 UDP 各有独立的中继进程与 PREROUTING 链，同一地址族可共用本地路由。UDP 自检失败会撤销本次 UDP 的挂接，保留已就绪的 TCP。原始包录制跳过两种原生中继。

TPROXY 和 TUN 均对匹配应用的每个 TCP 包和 UDP 数据报写入路由标记。第三次握手的 ACK、请求正文、重传和关闭包无需依赖 `CONNMARK`。启用时已有连接可能重连。按 [AOSP 的 Fwmark 定义](https://android.googlesource.com/platform/system/netd/+/refs/heads/main/include/Fwmark.h)避开低 21 位和最高 3 位，并避开实测 OEM 掩码 `0x0ce00000`。仅使用 `0x13000000` 中的三位，保留其余位。TUN 使用 `0x11000000` 和表 `45942`，TPROXY 使用 `0x12000000` 和表 `45946`。预检分别用表 `45941`、`45945`。这些位在其他 ROM 上仍可能被占用，启动时检查现有标记、优先级与路由表冲突。

**监听与清理**　预检只尝试透明绑定和未挂接的规则。实际启动时，[Root 辅助进程](../engine/cmd/rootrelay/main_linux.go)持有回环透明监听，应用和辅助进程通过随机命名的本机 Unix 套接字互验 UID。中继交付原始两端地址与 TCP 字节流或[逐条分帧的 UDP 数据报](../engine/internal/rootrelay/datagram.go)，应用引擎继续负责归属、解析、录制和上游连接。启用应用的 OUTPUT 规则前，TCP 辅助进程向另一个预留回环端口发起带标记的握手，核对原始目标和来源并通过应用回送随机数据。自检不会生成抓包记录。失败时撤销该地址族的临时监听、钩子和路由，再尝试 TUN。停止和控制管道关闭时只清理本次会话创建的资源。

**UDP 映射**　[转发引擎](../engine/udp_mapping.go)按抓包会话、应用和本地源 IP、端口复用普通 UDP 的上游套接字。目标 IP 相同且只有一条候选流时，可接收来自另一端口的回包并保留实际来源端口。DNS、已识别的 QUIC 透传和归属不明的流只接受原目标回包。普通 UDP 空闲 2 分钟后释放，DNS 为 1 分钟。HTTP/3 解析允许同一五元组上并发的同名主机连接，逐次检查解析权限。未实现跨网络迁移。UDP 原生中继每个地址族最多维护 512 条流，每条排队 32 个数据报，合计最多 1024 个。超出容量时会丢包。

**抓包诊断**　约每 5 秒检查监听进程、转发链、钩子和策略路由。系统命令支持按标记查路时，还通过 `ip route get` 确认实际命中接口，不发送外部探测包。确定转发失效时停止抓包。HTTP/3 仍依赖对应地址族的 UDP 路径。

- UDP 按地址族统计引擎从应用侧读入和写回的数据报，包括 QUIC。单向发送、主动阻断或对端不回包时，两侧计数可以不同。写回计数不保证应用已收到。
- SYN 数包含重传，只有 TPROXY 或 TUN 且内核支持 TCP 标志匹配时显示。统计规则放在逐包 MARK 之后，不参与选路。
- 已建立、收到数据和回送数据各按连接计一次。至少出现 3 个 SYN、再经一次检查仍未建立新连接时，诊断页与通知提示检查该地址族。请求取消也可能出现同样现象，单凭此信号不会中断会话。有新连接、计数重置或持续空闲后解除提示。
- 已建立但无数据时先看应用是否实际发送了内容。已有收发记录但无法解析 HTTPS 时，再检查证书信任、服务器名和解析范围。

**2026-12-28 回归**　[Android 12 ARM64 模拟器](../app/src/androidTest/java/dev/axiomcap/RootProxyTest.kt)保持 SELinux enforcing，无 IPv6 NAT 表。双栈虚拟 `wlan0` 上 IPv4 自动选 REDIRECT、IPv6 自动选 TPROXY。另测双栈强制 TPROXY、TUN、原始包、无 TUN、监听进程退出、预检与启动重叠、策略冲突、路由遮蔽、同名链保护和控制管道关闭。

模拟厂商在 OUTPUT 内为测试地址逐包清除连接标记并修改 `0x0ce00000` 字段，核对 TPROXY 与自检失败后回退的 TUN 均保留 OEM 位，且非 SYN 包仍带正确的路由标记。每个地址族复用一条 TCP 连接完成 3 次 HTTP/2 请求，核对本地 403、会话、连接、应用归属和双向数据。再向宿主机双栈 TCP 回显服务发送多段数据，IPv6 另发 8 KiB 跨包载荷，逐字节核对客户端收包与抓包存档的两个方向。主动丢弃测试连接的非 SYN 包时，第二次检查只对 IPv6 提示握手停滞，恢复收发后提示解除。另测 QUIC v1、v2、UDP 回显与 [Root 界面](../app/src/androidTest/java/dev/axiomcap/CaptureMethodGuideTest.kt)。[引擎回归](../engine/tun_protocol_test.go)覆盖两种 TUN 在 1.5 秒后重用源端口。复验见下文[模拟器命令](#root-透明代理的-udp-和-http3)。本轮没有在实体设备上运行，虚拟 Wi-Fi 无法覆盖具体厂商的内核模块。

**历史记录，2026-12-22，加入原生 TPROXY 之前**　Android 15 ARM64 测试机由 KernelSU 向应用授权。抓包前显示 IPv4 TCP 使用 REDIRECT、IPv6 TCP 使用 TUN、双栈 UDP 均可转发。设备当前网络缺少 IPv6 默认路由，测试单独为 shell UID 到 `2001:db8::7/128` 添加临时测试路由，结束后清理。双栈 HTTP/2 和 HTTP/3（QUIC v1、v2）六个请求都由应用内的路径规则返回 403。该测试只验证设备上的接管、协议协商和本地响应，不验证公网 IPv6 可达性、运营商兼容性或长期吞吐。

**真机复验**。只在专用测试机运行，设置 `ANDROID_SERIAL` 指向该设备。先安装下文的调试 APK、测试包并构建独立客户端。预检用例不接管流量。收发用例需要应用取得 Root 授权，会临时接管 shell UID 的流量，生成或复用调试 CA。`deviceDualStackTcp` 要求两个测试目标都经指定的双栈接口选路，例如 `wlan0`。该用例分别验证自动路径和强制 TUN，无需 UDP，也不允许 `dummyRoute`。`deviceTraffic` 同时检查 TCP 和 UDP。在只有 IPv4 的环境中，仅 `deviceTraffic` 可加 `-e dummyRoute yes` 补充临时测试路由，这不能替代正常双栈接口的测试。

```sh
adb shell am instrument -w -e rootProbe yes -e class dev.axiomcap.RootProxyTest#devicePreflight dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb push app/build/axiomcap-h3 /data/local/tmp/axiomcap-root-check-h3
adb shell chmod 755 /data/local/tmp/axiomcap-root-check-h3
adb shell am instrument -w -e rootDualStack wlan0 -e class dev.axiomcap.RootProxyTest#deviceDualStackTcp dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e rootTraffic yes -e class dev.axiomcap.RootProxyTest#deviceTraffic dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb shell rm -f /data/local/tmp/axiomcap-root-check-h3
```

## 正文导出与字段原值

2026-12-22。Android 12 和 Android 17 ARM64 模拟器各通过 25 项专项测试。以下结果取代早期版本中关于导出遮盖和搜索跳过头部值的描述。

- [正文导出与搜索](../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt)用临时文件模拟系统选择器返回的保存位置。分别点一次「导出正文」，逐字节核对请求、响应和仅保存前 2 B 的响应。另测 Cookie 原值搜索、定位到响应头和完整复制。
- [HAR](../engine/har_test.go) 和 [JSON](../engine/json_export_test.go) 验证头部原值、重定向地址、正文选项和重新导入。JSON 还验证尾部字段、多个报文版本和旧文件标记。[磁盘导出](../engine/recording_history_test.go)覆盖超出内存上限的会话。
- 脚本和插件仍按原权限处理头部。引擎通过 `go vet` 和全量竞态测试。主应用通过 5 项 JVM 单测、Debug 和 AndroidTest 构建。Debug Lint 仅提示 Gradle 有新版。
- 调整默认勾选项后，在 Android 12 模拟器上通过 15 项导出相关测试。[导出面板测试](../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt)直接以默认选项保存商城 HAR 和 JSON 文件，核对请求 URL 查询串、请求和响应正文及备注。

## 历史与包详情交互

2026-12-22。按[历史与包详情交互改进](design/HISTORY-DETAIL.md)验证。样例来自内置商城 HAR、本地测试服务和构造的头部字段。保留分析页现有布局和入口。

- **测试范围**　Android 12（API 31，4 KiB 页）与 Android 17（API 37，16 KiB 页）ARM64 模拟器安装同一份调试 APK，分别通过主应用 16 个测试类的 128 项常规测试。未启用需单独指定 `rootUdp` 的 3 项测试。Android 15 真机通过 ADB 覆盖安装，核对了 APK 摘要和启动入口，未在真机上运行自动化测试。Android 12 有一次压缩正文搜索等待超时，改为解压提示出现后再点全屏，并核对传入的搜索词，单独连跑 6 次与整套复测均通过。
- **历史会话**　筛选到单条 503 后，从详情返回仍保留搜索、分类和排序。退出会话再打开，列表从「全部」展示 6 条已加载记录。查看当前抓包的历史记录，按时间标记和同域名筛选，抓包页的暂停状态、分类和筛选保持不变。
- **详情和对比**　验证普通正文与仅保存前 2 B 的 128 B 响应。HTTPS 结果行只读，域名透传需从菜单确认。取消和确认都不改写原记录。用 503 请求选取同一路径的 200 重试，耗时从 910 ms 降至 254 ms。交换顺序后差异反向。重建页面保留对比对象和选择范围，系统返回键先关闭对比页。独立重放仍可直接与原记录对比。
- **字段显示**　确认请求头、响应头、同名尾部字段、参数检查器及本地对比可查看实际采集值。验证 Cookie 和 Authorization 独立折叠、折叠时完整复制、多个 Set-Cookie 依序分行，以及超长字段翻到第 3 页后收起。另测全文搜索和 HAR / JSON 导出的既有脱敏行为。
- **屏幕适配**　Android 17 模拟器在 320 dp 宽度、1.15 倍字体和深色模式下通过 17 项专项测试。手动检查浅色与深色界面、详情和会话菜单图标、横屏滚动候选列表及旋转后的记录对比。
- **记录读写**　引擎中 34 项相关测试通过，覆盖历史会话重开、搜索、HAR 和 JSON 导入导出、默认脱敏、大正文和尾部字段。
- **构建**　主应用的 5 项 JVM 单测、Debug、AndroidTest、未签名 Release 构建通过。Debug 和 Release Lint 均无问题。调试 APK 通过签名验证，两种 APK 均通过 16 KiB 对齐检查。

## 一体化 Zygisk 模块（应用层 Java/ART 绕过 · 二期）

2026-12-19。依据[一体化 Zygisk 模块设计方案](design/SSL-PINNING-ZYGISK.md)完成第二期（M2.1–M2.4）实现，覆盖 LSPlant 独立动态库接入与 LGPL-3.0 合规分离、Boot/App ClassLoader `ca_bound` 应用层 Hook、混淆版 OkHttp 有界 DEX 扫描与 Companion 缓存、优雅降级及 UI/诊断联动。本次在 macOS ARM64 宿主机与独立的 Android 12（API 31，4 KiB 页）及 Android 17（API 37，16 KiB 页）ARM64 模拟器完成原生、JVM、ART Hook 与应用仪器测试，未在刷入 Magisk Zygisk 或 KernelSU + ZygiskNext / ReZygisk 的真机或自定义镜像上执行刷入重启后的真实注入联调。

- **LSPlant 分离分发与三架构编译**　引入 LSPlant（`ad954eb`，LGPL-3.0）作为独立动态库 `lib/<abi>/liblsplant.so`，仅导出 7 个 `lsplant_c_*` C ABI 符号，不与 MIT 许可的 `zygisk/<abi>.so` 静态链接；运行期由 Companion 通过 Unix Socket `SCM_RIGHTS` 传递文件描述符并经 `android_dlopen_ext` 加载，ARM64/ARM32 复用 MIT ShadowHook，x86_64 仅使用 Apache-2.0 LSPosed/Dobby。NDK 28.2.13676358 + CMake 3.31.6 产出 `arm64-v8a.so`（509 KiB）、`x86_64.so`（511 KiB）、`armeabi-v7a.so`（329 KiB）与 `liblsplant.so`（ARM64 460 KiB / x86_64 468 KiB / ARM32 285 KiB），64 位产物全部满足 `PT_LOAD >= 16384` 与符号收敛；主 APK `lib/` 仍仅含 64 位引擎库，全部 Zygisk/LSPlant 二进制仅打入 `assets/zygisk-unpin/`。已补齐 `lsplant@ad954eb.txt`（含 LGPL-3.0 + 完整 GPL-3.0 原文、本地改动说明与复现编译命令）、`dex_builder@ac7fb22.txt`、`parallel-hashmap@v2.0.0.txt` 与 `dobby@c1da031.txt` 至 [notices](../app/src/main/assets/notices/)。
- **宿主机原生测试（ASan + UBSan）**　[zygisk/tests](../zygisk/tests/) 全部 5 项 CTest 用例（`ca_verifier_test`、`config_parser_test`、`breaker_test`、`flutter_scanner_test`、`dex_scanner_test`）在 `-fsanitize=address,undefined` 下全部通过。新增的 [dex_scanner_test](../zygisk/tests/dex_scanner_test.cpp) 覆盖混淆版 OkHttp 3/4 特征定位、`const-string/jumbo`、全前缀截断零崩溃、APK ZIP（stored 与 deflated）直读、超时预算保护，以及 Companion 缓存读写、版本/时间戳失效与注入字符拒绝。
- **Android 12（API 31）与 Android 17（API 37，16 KiB 页）真实 ART Hook 实测**　在独立 `androidTest` 测试库中加载真实 `liblsplant.so` 与嵌入的 `java_hooks_dex`（未打入任何生产 APK），两台模拟器均全通过 [Phase2JavaUnpinTest](../netlab/src/androidTest/java/dev/netlab/Phase2JavaUnpinTest.kt) 与 [LibraryTest](../netlab/src/androidTest/java/dev/netlab/LibraryTest.kt)（各 6 项）。实测验证：缺失 `liblsplant.so` 时干净触发 `JAVA_DEGRADED` 且零崩溃；真机同款 ART 环境下 `lsplant_c_init`、`MakeDexFileTrusted` 与 Stage A 5 组 Boot Hook / Stage B App Hook 均正常生效；逐一核对 `SSLContext.init`（`X509TrustManager` 与 `X509ExtendedTrustManager`）、`HttpsURLConnection`（默认与实例 `HostnameVerifier`，含 Android `DelegatingHttpsURLConnection`）、`WebViewClient.onReceivedSslError`（不调用 `super` 的子类）、真实 OkHttp 4.12.0 `CertificatePinner` over TLS `MockWebServer` 与混淆类 DEX 扫描均按 `ca_bound` 放行合法 AxiomCap Debug CA 证书，并拒绝同名伪造 ECDSA P-256 CA 与 SAN 不匹配证书。
- **主应用测试与控制脚本**　[UnpinUnitTest](../app/src/test/java/dev/axiomcap/UnpinUnitTest.kt) 覆盖 `enable_java` 默认开启、`javaDegraded` 状态解析与 `java_init` 熔断记录；Android 12 与 Android 17 模拟器各通过 [CertificateTest](../app/src/androidTest/java/dev/axiomcap/CertificateTest.kt)（5 项，含 v2.1 `versionCode=210` 与 `lib/<abi>/liblsplant.so` 打包与 16 KiB 对齐校验）、[UnpinUiTest](../app/src/androidTest/java/dev/axiomcap/UnpinUiTest.kt)（2 项，覆盖应用层绕过开关与降级提示「当前系统仅启用底层绕过，应用层暂不可用」）、[CaptureMethodGuideTest](../app/src/androidTest/java/dev/axiomcap/CaptureMethodGuideTest.kt)（2 项）与 [CaptureAppsTest](../app/src/androidTest/java/dev/axiomcap/CaptureAppsTest.kt)（5 项），每台 14 项全通过。在 Android 12 `su 0` 下复测 [unpin_ctl.sh](../app/src/main/assets/unpin_ctl.sh) 写入配置与状态输出（确认 `enable_java=1` 及目录/文件权限 `0700`/`0600 root:root`）。
- **构建、Lint 与对齐**　`:app` 与 `:netlab` 的 JVM 单测、Debug、AndroidTest、未签名 Release 及 `:app:lintDebug` / `:app:lintRelease` 均通过且零新增告警，`app-debug.apk`、`app-release-unsigned.apk` 与 `netlab-debug.apk` 通过 `zipalign -c -P 16 4`，`app-debug.apk` 通过 `apksigner verify`，`cd engine && go vet ./...` 通过。

## 一体化 Zygisk 模块（系统 CA + 证书固定绕过 · 一期）

2026-12-19。依据[一体化 Zygisk 模块设计方案](design/SSL-PINNING-ZYGISK.md)完成第一期实现，并完成宿主机原生测试、JVM 单元测试、Android 12 模拟器仪器测试、Root 控制脚本实测与构建合规检查。本次未在刷入 Magisk Zygisk 或 KernelSU + ZygiskNext / ReZygisk 的真机或自定义镜像上执行刷入重启后的真实注入联调。

- **原生验签、协议、熔断与 Flutter 扫描**　在 macOS ARM64 宿主机以 `-fsanitize=address,undefined` 编译并运行 [zygisk/tests](../zygisk/tests/) 全部 4 项 CTest 用例（`ca_verifier_test`、`config_parser_test`、`breaker_test`、`flutter_scanner_test`），全部通过。`ca_verifier_test` 使用 Go `crypto/x509` 按 [certificate.go](../engine/certificate.go) 同款参数生成的 ECDSA P-256 夹具，核对合法证书放行、同名伪造 CA 拒签、过期/未生效与时钟容差、SAN 不匹配、全前缀截断与超长/不定长畸形 DER 零崩溃。
- **三架构原生模块编译与符号收敛**　通过 NDK 28.2.13676358 与 CMake 3.31.6 交叉编译产出 `arm64-v8a.so`（434 KiB）、`x86_64.so`（389 KiB）与 `armeabi-v7a.so`（270 KiB）。经 `llvm-strip` 与版本脚本收敛，三架构仅导出 `zygisk_module_entry` 与 `zygisk_companion_entry` 两个符号；64 位库全部通过 `PT_LOAD >= 16384` 对齐检查。所有 Zygisk 二进制仅打入 `assets/zygisk-unpin/`，主 APK `lib/` 仍仅包含 64 位引擎库。
- **应用测试与控制脚本**　[UnpinUnitTest](../app/src/test/java/dev/axiomcap/UnpinUnitTest.kt) 覆盖 `config.v1` 序列化、黑名单拦截与注入防护、五态解析、熔断记录、旧 PID 检测与检索词。Android 12（API 31）模拟器通过 [CertificateTest](../app/src/androidTest/java/dev/axiomcap/CertificateTest.kt)（5 项，含 v2 `axiomcap-module.zip` 全部条目、`versionCode=200`、无私钥与 ZIP 内嵌 64 位 `.so` 的 16 KiB ELF 对齐校验）、[UnpinUiTest](../app/src/androidTest/java/dev/axiomcap/UnpinUiTest.kt)（2 项，覆盖未 Root / 未安装 / 仅 CA / 旧版本 / 已就绪、熔断重置、重启目标应用提示及诊断页应用层固定归因）、[CaptureMethodGuideTest](../app/src/androidTest/java/dev/axiomcap/CaptureMethodGuideTest.kt)（2 项）与 [CaptureAppsTest](../app/src/androidTest/java/dev/axiomcap/CaptureAppsTest.kt)（5 项），共 14 项全通过。在模拟器 `su 0` 下实测 [unpin_ctl.sh](../app/src/main/assets/unpin_ctl.sh) 的 `status`、`write-config`、`heartbeat` 与 `reset-breaker`，核对 `/data/adb/axiomcap` 为 `0700 root:root`、`config.v1` 为 `0600 root:root`。
- **NetLab 证书固定场景**　在 [netlab](../netlab/) 中新增 `Scene.Pinning`（`NSC <pin-set>`、自定义 `X509TrustManager` 与 `OkHttp CertificatePinner`），JVM 单测与 Android 12 模拟器 5 项 [LibraryTest](../netlab/src/androidTest/java/dev/netlab/LibraryTest.kt) 全部通过。
- **构建与 Lint**　`:app` 与 `:netlab` 的 Debug、AndroidTest、未签名 Release 全部构建通过，`:app:lintDebug` 与 `:app:lintRelease` 零新增告警，两份主 APK 均通过 `zipalign -c -P 16 4` 与调试签名校验，`cd engine && go vet ./...` 通过。已补齐 `bhook`、`shadowhook`、`xDL`、`micro-ecc`、`linux-syscall-support` 与 `zygisk-api` 许可文本至 [notices](../app/src/main/assets/notices/)。

## 多应用抓包、排除名单与常用分组

2026-12-19。Android 12（API 31，4 KiB 页）和 Android 17（API 37，16 KiB 页）两台 ARM64 模拟器各通过 114 项常规仪器测试，零跳过。Android 12 另执行了 3 项需要测试 shell Root 的用例。

- [应用选择与分组](../app/src/androidTest/java/dev/axiomcap/CaptureAppsTest.kt)覆盖跨搜索多选、空名单、取消、切换范围、复用分组、更新成员、改名、删除、旧配置和缺失应用。Android 17 在 320 dp 宽、1.15 倍字体下另通过 6 项相关测试。Android 12 人工核对横屏输入、旋转后保留选择和更新分组。
- **本地 VPN**。在两台设备上分别安装 3 个不同 UID 的临时测试应用 A、B、C，同时请求宿主机的 HTTP 服务和 UDP 回显服务。指定 A、B 后只看到它们的 2 条 HTTP 和 2 条 UDP 记录。重启应用并改为排除 A、B 后，三个测试应用中只看到 C 的 1 条 HTTP 和 1 条 UDP 记录。两轮所有客户端均收到 204 与原样回显。按端口和包名核对本机存档，另行区分系统后台流量。
- **Root 透明代理**。Android 12 用上述 3 个应用复测，指定和排除结果与 VPN 相同。[转发规则测试](../app/src/androidTest/java/dev/axiomcap/RootProxyTest.kt)检查 IPv4 TCP、IPv4 和 IPv6 UDP 的多 UID 匹配、放行顺序和停止清理。删除一条选中 UID 的规则后健康检查失败。该内核没有 IPv6 NAT 表，IPv6 TCP 走直连。复验命令见[Root 联调](#root-透明代理的-udp-和-http3)。
- **eCapture**。在 Android 17 上从手动订阅入口接入本机模拟源，使用 v2.12.0 二进制样本，交错上报 A 的子进程、B、C、AxiomCap、线程名和空进程名共 6 对请求响应。指定 A、B 时保留 2 对，排除 A、B 时保留 C 的 1 对。确认自动模式会在启动全局采集前提示，取消后不启动。未运行真实 eBPF 探针，未在真机上测试。
- [引擎回归](../engine/capture_apps_test.go)可用 `cd engine && go test -run CaptureApps ./...` 复验。新增 6 项测试在两台模拟器各执行 5 轮。主机通过 `go vet ./...` 与 3 轮随机顺序竞态测试。主应用 Debug、AndroidTest、未签名 Release 构建通过，Debug 与 Release Lint 均无问题。核验了调试签名、APK 的 16 KiB ZIP 对齐及两种 ABI 的引擎库与 TUN 辅助程序的 ELF 对齐。

## 暂停抓包、插件标签、会话交换与自动保存联合回归

2026-12-19。在两个独立的 ARM64 模拟器上运行主应用仪器测试。Android 12（API 31，4 KiB 页）和 Android 17（API 37，16 KiB 页）各通过 109 项，含单独执行的 `RootProxyTest#coverageAndFallback`。未启用需要 Root 的两项 UDP 联调，也未在真机上测试。

- [暂停与存储](../engine/recording_history_test.go)用合成旁路事件核对暂停前后记录。暂停期间的请求没有进入历史和导出文件。导出会遮盖敏感头并移除查询串，改动预览后的文件会阻止导入。重新导入原文件并重建引擎后，时间标记和正文仍然可读。
- [插件标签](../app/src/androidTest/java/dev/axiomcap/PluginTest.kt)从磁盘重新加载 270 条记录，检查屏幕外记录的标签、筛选和统计。[会话文件](../app/src/androidTest/java/dev/axiomcap/SessionFileTest.kt)对照预览字节数与文件实际大小，复查再导入后的消息、修改版本及时间标记。
- Go 引擎通过 `go vet ./...` 和三轮开启竞态检测的随机顺序测试，每轮 175 个顶层测试及模糊测试种子。Debug、AndroidTest 与未签名 Release 构建通过。应用 Lint 无错误，仅提示 Gradle 有新版。Debug 签名、两份 APK 的 16 KiB ZIP 与 ELF 对齐、离线样本及业务插件内容检查通过。

## AxiomCap JSON 与 HAR 双向交换

2026-12-19。在 Android 12（API 31，4 KiB 内存页）和 Android 17（API 37，16 KiB 内存页）独立 ARM64 模拟器上执行，每台通过 101 项测试，零失败、零跳过。Android 17 在 320 dp 宽、1.15 倍字体下另通过 12 项相关测试。清单排除了需要单独启用的两项 Root UDP 测试。本轮未使用真机。

- **会话还原**　[Android 文件测试](../app/src/androidTest/java/dev/axiomcap/SessionFileTest.kt)覆盖旧版 JSON、两种文件后缀、选中范围、脱敏与预览后更换文件。[NetLab 样本](../tools/netlab.axcap)有 7 条记录、2 条 WebSocket 消息、2 个时间标记和 1 条改包记录。经 Android 系统文件选择器分别保存 `.axcap` 和 `.json`，重新打开，核对内容选项。保存完整会话并冷启动后，原始响应与实际交付版本、长连接消息和时间标记仍可查看。
- **格式边界**　[引擎测试](../engine/json_export_test.go)检查完整会话、默认脱敏副本、部分导出、只含 MQTT 的会话与保存版本。相同样本导出 HAR 只保留 6 条 HTTP 记录。[导入测试](../engine/json_import_test.go)覆盖重复导入、重放关系、过期预览、标识冲突和异常数据。导入不会恢复断点、触发重放或修改原会话。
- **大文件**　Android 12 导入 254 条记录，每条包含 64 KiB 响应正文。开启正文后连续切换查询串和敏感头选项 16 次，保存 21.4 MiB 文件并逐条比对正文，全部一致。再次预览时提示将移出 253 条旧记录。
- **构建**　Debug、AndroidTest、未签名 Release 和应用 Lint 通过。验证了调试签名、两个 APK 的 16 KiB ZIP 对齐和全部原生库的 ELF 加载段对齐。包内两个示例文件与仓库样本逐字节一致。Go 引擎通过常规测试、竞态检测和 `go vet`。

## 抓包记录自动保存

2026-12-18。使用独立模拟器和合成数据。本次改为在应用私有目录 `noBackupFilesDir/captures` 自动保存明文记录，不迁移旧版文件。下文较早的测试记录仅描述对应版本。

- **停止与冷启动**　在 Android 12 ARM64 模拟器上用本地 VPN 只抓 NetLab，向本机回环服务发送[验收目标](../netlab/README.md#在模拟器上验收-axiomcap)中的 4 个请求。停止后直接结束应用进程，冷启动后在历史中找到同一份会话和全部 4 条记录。再次抓包时直接结束进程，重新打开仍能读取 4 条已写入的记录，页面提示上次未正常停止。
- **原文与分享**　冷启动后查看 `/large` 的 6 段正文，末段为字节 327680–378040。通过系统选择器单独导出的 378,041 字节原文和整份 JSON 中还原的正文，与[服务端样本](../tools/origin.py)的 SHA-256 一致。JSON 已省略查询串并遮盖 `Set-Cookie`。从历史删除会话后，应用私有目录中的对应文件全部移除，手动导出的两份副本仍在。
- **实际容量**　当时版本首次抓包的上限为 1 GiB 和单侧 8 MiB。改为 512 MiB 和单侧 2 MiB 后结束进程，冷启动后界面与新会话实际使用的上限一致。另在 Android 12 和 Android 17 模拟器上分别用原生引擎连续写入合成记录。两次达到单次上限时，会话文件均为 1,073,668,520 字节。实时列表各有 214 条，已写入 174 条，明确提示后续 40 条没有写入。重开后早期 8 MiB 正文的末段仍与输入一致。
- **专项用例**　[原始 HTTP 正文](../engine/recording_test.go)同时发送和接收 8 MiB 加 17 字节，核对网络传输完整、两侧各保存前 8 MiB。[历史记录](../engine/recording_history_test.go)覆盖 525 条记录的检索、修改和整份导出，另测异常退出后编辑、独立重放、导入失败回滚及旁路 HTTP/1.1、HTTP/2 正文。旁路使用合成事件，未加载真实采集器。
- **回归**　Android 12（4 KiB 内存页）和 Android 17（16 KiB 内存页）ARM64 模拟器各通过 96 项仪器测试和 48 项原生专项测试。未启用需要 Root 的两项 UDP 联调用例。Android 12 在 360 dp 宽、1.15 倍字体下另通过 8 项专项测试，在 320 dp 宽、1.2 倍字体下复测了存储设置与旁路抓包的停止和回看。Go 引擎通过 5 轮随机顺序竞态检查。

## Android 五页工作区

2026-12-18。对照[交互稿](design/WORKSPACE-PREVIEW.md)，在独立的 Android 12（API 31，4 KiB 内存页）和 Android 17（API 37，16 KiB 内存页）ARM64 模拟器上验证。未在真机上复测 Root 透明代理与 eBPF 旁路。

- **设备回归**　两台模拟器各通过 96 项，共 192 项，零失败、零跳过。通过 AndroidJUnitRunner 的 `testFile` 指定测试清单，涵盖 12 个测试类。[RootProxyTest](../app/src/androidTest/java/dev/axiomcap/RootProxyTest.kt) 仅执行 `coverageAndFallback`。需要显式启用 `rootUdp` 的两项专项测试未列入常规回归。
- **实时抓包**　Android 12 仅选择 NetLab，通过本地 VPN 访问宿主机的测试服务。前四条请求均返回 200。暂停列表期间新增一条，恢复后可见五条。打点、清屏、重置筛选后，五条记录和标记仍在。
- **跨页断点与弱网**　在工具页看到响应断点倒计时，点「立即处理」后原样放行，回到工具页。NetLab 收到 200。停止时六条记录与一个标记均可保存。另一次抓包对 NetLab 启用高延迟预设，单条请求记录了 1315 ms 模拟延迟，客户端用时 1322 ms。
- **离线回看**　内置商城 HAR 预览为六条记录、两个主机、一条异常。会话耗时 P50 为 164 ms，P95 为 910 ms。保存后冷启动，用路径关键词 `items` 找回会话。对比 503 与后续 200，耗时从 910 ms 降至 254 ms。返回后列表仍只显示异常。仅筛选异常后，经系统文件选择器导出的 HAR 和 JSON 各含一条 503，默认均未带查询串与响应正文。
- **显示适配**　Android 17 切换深色后重启应用，主题仍保留。横竖屏切换后异常筛选仍生效。在 320 dp 宽、1.15 倍字体下复测[工作区交互](../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt)、抓包方式对比与历史冷启动搜索，共 12 项通过。
- **构建与配套测试**　Debug、测试 APK、未签名 Release 均构建通过。Debug 通过签名与 16 KiB ZIP 对齐检查。两个包内的 ARM64 和 x86_64 原生库均通过 16 KiB 加载段对齐检查。应用 Lint 未发现问题。Go 引擎常规测试、竞态检测与 `go vet` 通过。NetLab 回显服务仅监听本机，客户端 18 项测试（含两项联调）和服务端 5 项测试通过。NetLab Lint 仍有一项允许明文流量的警告。

## NetLab 真机局域网连接

2026-12-18。使用 macOS 和同一 Wi-Fi 上的 Android 15 真机。按[连接说明](../netlab/README.md#使用本地回显服务)运行新版脚本，核对 8765 同时监听回环和 Wi-Fi 的私有 IPv4，8766、8767 仅监听回环。

- 通过 ADB 从真机请求 `/health`，收到 HTTP 200 和 NetLab 服务标识。Protobuf 的响应与[离线样本](../tools/netlab-protobuf.http)逐字节相同，库存从 12 变为 9。SSE 收到 3 个事件，WebSocket 升级为 101，文本和二进制回显正确，关闭码为 1000。
- 在指定内网地址的模式下，使用 `run-as dev.netlab` 验证过商品接口及 Protobuf。熄屏后系统曾限制应用后台联网，同期 ADB 终端仍可连接。以上为真机网络测试，未更改设备的省电或 VPN 配置。
- [服务端测试](../netlab/test_echo.py)覆盖自动识别、离线回退、限定监听地址、拒绝通配和公网地址，以及健康检查。客户端的 53 项本机联调同时通过。

## NetLab 场景库

2026-12-18。按 [NetLab 使用说明](../netlab/README.md#使用本地回显服务)在电脑上启动回显服务，Android 12 和 Android 17 ARM64 模拟器选择「模拟器」目标，两台均收到 53/53 个响应或回显。虚拟 Wi-Fi 访问宿主机时遇到 EOF，改用模拟器的虚拟以太网后完成。本轮全量场景限于模拟器和本地服务。

- Android 12 上用 AxiomCap 本地 VPN 只抓 `dev.netlab`。计入两次重定向，抓包和服务端均新增 55 条记录。「异常」有 HTTP 404、500、503，以及 HTTP 200、gRPC 状态 7 的 gRPC-Web 请求。
- Android 17 模拟器用 `adb reverse` 转发三个端口，「USB」收到 53/53 个响应或回显。Android 12 在「局域网」填写模拟器宿主机别名 `10.0.2.2`，收到 50/50 个响应或回显，服务端共 52 条 HTTP 和 WS 日志。此项只验证了客户端选路，没有对外开放端口。
- `/proto/gzip` 的格式化预览解压后显示 [Item](../netlab/inventory.proto) 的 10 个顶层字段编号，包含「青柠」、两个 9 号标签和 10 号库存值 9。两条 MQTT 连接各有 9 条消息，5.0 的收发 PUBLISH 均为 `netlab/item` 的 67 字节 Protobuf。WebSocket 有 6 条消息。
- 长按「Protobuf · 商品库存」，把末尾字节从 `0c` 改为 `07`，发送前未产生流量。AxiomCap 预览显示请求的 10 号字段为 7，响应为 9。通过系统文件选择器导入 [409 字节离线样本](../tools/netlab-protobuf.http)，两侧正文均为完整的 67 字节，库存为 12 和 9。
- 启用「GraphQL 助手」「业务状态码」和「被动安全检查」。同为 HTTP 200 的记录分别显示 FindItem、GraphQL 错误、业务成功和业务异常 1001。`/checks/profile` 有 7 项发现，`/checks/public` 只有明文传输提示。
- 勾选「等待断点」，把 `/v2/items?page=1&run=before` 的响应库存从 12 改为 9，保留摘要头。NetLab 在 20,911 ms 后读到 200 和 54 字节正文，提示 SHA-256 不符。停用断点后，原「验收」目标的四条 GET 仍各到达一次并返回 200。
- [客户端与回显服务对照](../netlab/src/test/java/dev/netlab/EchoIntegrationTest.kt)还核对了 gRPC-Web 帧压缩与尾部状态、Connect 结束帧、原生 gRPC 的 HTTP/2 尾部字段和两种 DNS 查询编码。运行方法见 [NetLab 测试](../netlab/README.md#测试)。
- JDK 25、27 各通过 18 项 JVM 测试，含 2 项本地服务联调。两台模拟器各通过 5 项[界面测试](../netlab/src/androidTest/java/dev/netlab/LibraryTest.kt)，Android 12 另用 320 dp 宽、1.15 倍字体复测。Debug 和未签名 Release 构建通过，Lint 仅提示 NetLab 允许明文流量。

## NetLab 验收目标

2026-12-18。测试客户端已统一为 [NetLab](../netlab/README.md#在模拟器上验收-axiomcap)。下文实测记录中的 Probe 是当时使用的旧客户端，已从工程移除。复现旧用例时，请将抓包目标、规则、插件和脚本的应用范围改为 `dev.netlab`，在 NetLab 中选择「验收」。

在 Android 12 ARM64 只读模拟器上，本地 VPN 只抓 NetLab。「发送全部」后，服务端与抓包列表均有四条 GET 请求，全部返回 200。NetLab 读到 `/large` 的 378,041 字节正文。随后再次请求 `/items?page=1`，在响应断点把正文改为 `[]` 后放行。NetLab 显示 200、2 字节、耗时 40,494 ms，服务端只新增一条请求。

## 弱网模拟插件

2026-12-18。使用下文的 Android 12 ARM64 模拟器、本地 VPN、Probe 和本机测试服务。只抓取 Probe。模拟器 Wi-Fi 下直接访问本机服务失败，切换到模拟器移动网络，确认能访问测试服务后完成对照。

- 在插件库安装「弱网模拟」，用默认预设启用。一次 `/large` 请求返回 200，正文 369.2 KiB，总耗时 3370 ms，其中等待 443 ms，正文传输 2925 ms。点「关闭模拟」再请求同一地址，返回 200，耗时 16 ms。先前记录仍有模拟标记。以上为单次样本。
- 选择「自定义」，发送前中断概率设为 100%。Probe 请求 `/feed` 显示「模拟中断」，测试服务没有收到请求。停止并重新抓包，无需手动停用插件，同一请求返回 200，服务日志新增一条。
- [插件授权测试](../engine/network_plugin_test.go)覆盖全部预设、参数和权限校验、确认失效、替换、回退、会话边界及本地应答顺序。[传输测试](../engine/shaping_test.go)覆盖请求范围、上游前中断、等待期间停用、客户端取消与 HTTPS/2、HTTPS/3 逐流限速。[界面测试](../app/src/androidTest/java/dev/axiomcap/PluginTest.kt)覆盖安装、设置、预览、确认、切换目标、抓包中关闭与停止。
- `go vet ./...` 通过。153 项引擎测试及模糊测试种子完成 3 轮随机顺序竞态检查。另对等待期间关闭模拟的用例单独连续执行 12 次，全部通过。
- Android 12（360 dp 宽、字体倍率 1.15）和 Android 17（16 KiB 页）ARM64 模拟器各通过 87 项默认仪器测试。两项需要显式开启的 Root 测试均跳过。Android 17 首轮有一项压缩 JSON 搜索测试超时，未改动代码，单项和整套复测均通过。
- Debug 和未签名 Release 构建通过 16 KiB 对齐检查，两个 APK 中的 8 个插件包一致，包内文件与仓库源码逐字节相同。Debug 签名验证通过，应用 Debug Lint 未报告问题。

## 记录存储、本地 Mock 与自动检查

2026-12-18。使用独立 Android 12、Android 17 ARM64 模拟器，测试数据来自本机服务和仓库内样本。这轮没有在实体手机上安装或采集。操作入口见[真机调试与测试](../README.md#真机调试与测试)，扩展约定见[插件接口](plugins.md)。

### 在模拟器复现一次抓包

1. 按[外部客户端测试](#复现外部客户端测试)准备本地服务和模拟器，在 NetLab 选择「验收」。使用本地 VPN，只选择 `dev.netlab`。
2. 按[可选示例](plugins.md#可选示例)导入并启用「被动安全检查」。安装[本地 Mock](../plugins/local-mock)，把主机设为 `10.0.2.2`，方法设为 `GET`，路径设为 `/items`，使用默认固定响应，保存后再启用。可把两个插件的范围都限定在 NetLab。
3. 在「其他设置 → 记录存储」确认单次上限默认 1 GiB、单侧 HTTP 正文默认 64 MiB。可在此开启悬浮控制。如需模拟慢网，从「工具 → 插件库」安装[弱网模拟](../plugins/weak-network)，保留「弱网」预设，确认范围和参数后启用。开始抓包后，在 NetLab 中点 `/items?page=1`、`/ads`、`/large`、`/feed`。在两次请求间打点，尝试暂停列表、恢复和清屏。
4. 在 NetLab 的「记录」中确认 `/items` 收到 `200` 和 `{"code":0,"items":[]}`。本机服务只收到另外三个请求。抓包列表自动出现风险标记，`/large` 出现明文传输和两条 Cookie 属性提示。点 Cookie 发现可回到响应头。检查期间未额外请求测试服务。
5. 停止后留在列表中，或在「历史 → 抓包记录」中打开会话。在「筛选 → 内容状态」选择「有发现」或「大正文」，也可按时间标记筛选。打开 `/large` 的响应，正文共 378,041 字节，可分 6 段查看。仅对这份合成样本，选择「导出正文」后可以用下面的摘要核对字节。

```text
6d76065126aafd194fdd2d595eb93736748f5763fdea63a1752a627a340b9f37
```

**实测记录**　Android 12 上从快速设置磁贴启动，拖动并展开悬浮控件，打点两次。暂停期间新增 1 条，恢复后可见，标记区间选出 4 条中的 3 条。弱网预设下，大响应样本一次耗时 3278 ms，其中模拟等待 307 ms，下行上限 128 KiB/s。早期 Probe 把整段长文本绘制到屏幕，触发模拟器低内存回收。在冷启动后从本机恢复已落盘记录，导出的同一份测试正文逐字节一致。当时修复后的 Probe 读完整个响应，只显示前 256 个字符。

### 专项覆盖

- [应答插件](../engine/responder_test.go)覆盖顺序、参数、HEAD、大上传、响应头校验、脚本忙、停用、阻断优先和断点隔离。h2c、HTTPS/2、HTTPS/3 在同一连接内并存本地应答和真实回显，核对测试服务计数及检查结果来源。
- [自动检查](../engine/passive_test.go)覆盖权限、作用范围、压缩正文、脱敏头元数据、Cookie 有效期、重定向、规则开关、停用、会话切换、错误输出与超时。12 个约 60 KiB 的高度压缩 JSON 曾在合批后超过 VM 输入限制。按解压结果再次分批后，12 个样本均得到预期结果。
- [内置商城 HAR](../engine/har_test.go)在抓包期间导入 6 条样本。未显式重查时，全部保持未检查状态。重查后第 1 条有两项 Cookie 发现，其余 5 条没有命中。实时会话通知计数不变。
- [记录存储](../engine/recording_test.go)覆盖内存移出、分页、明文存储、残缺文件、容量耗尽、原始字节分段与导出。[历史记录](../engine/recording_history_test.go)验证会话重新打开、自动写入后续修改、整份导出和导入。固定让 552 条请求同时排队，512 条完成检查并写入发现，40 条明确标记为未完成。写入完成前删除内存会话，仍可读到最后一批存档发现。
- [范围](../engine/https_policy_test.go)和 [QUIC](../engine/quic_test.go)检查域名边界、排除优先和透传。[弱网](../engine/shaping_test.go)检查请求范围、限速、取消和到达上游前中断。[时间标记](../engine/moments_test.go)检查标记保存、会话隔离和筛选边界。
- [旁路测试](../app/src/androidTest/java/dev/axiomcap/ObserverTest.kt)使用本机模拟的 eCapture 事件，验证无须点开请求就能收到发现、标记和清屏、存档筛选与证据定位。未加载真实 eBPF 采集器。[插件界面](../app/src/androidTest/java/dev/axiomcap/PluginTest.kt)验证从记录填入配置和显式重查导入样本。

### 构建和测试环境

- macOS ARM64、Go 1.26.5 通过模块校验、`go mod tidy -diff` 和 `go vet ./...`。146 项引擎测试及 1 个模糊测试的种子用例完成 5 轮随机顺序竞态检查。单独运行整套引擎用例时语句覆盖率为 86.6%。
- Android 12（4 KiB 页）和 Android 17（16 KiB 页）各运行 2 轮 ARM64 原生专项用例，每轮 44 项。Android 12 专用 userdebug 模拟器额外运行 [Root 透明代理测试](#root-透明代理的-udp-和-http3)，3 项通过，包含默认跳过的两项。SELinux 保持 enforcing。
- Android 12 在 360 dp 宽、字体倍率 1.15 下通过 85 项默认仪器测试，Android 17 在默认尺寸下也通过 85 项。两台模拟器均另有两项需要 Root 参数的用例按条件跳过。小屏回归期间，新增 HTTPS 范围入口曾挤掉搜索命中的响应头。把已解析请求的入口移至概览后，该用例和全套回归均通过。
- 两台模拟器最终安装的 APK 摘要与交付调试包一致。Android 12 上另从空白应用数据开始安装插件，确认商城样本的 Cookie 值保持遮盖。「本地 Mock」从同一份样本填入配置时保留内容类型、状态码及正文，匹配路径去掉查询参数，未复制 Set-Cookie。Android 17 在系统确认后添加磁贴，首次启动按顺序请求通知和 VPN 授权。取消 VPN 后未启动，重试并同意后只抓 Probe，通知打点计数更新，点磁贴停止后服务和 TUN 均已退出。
- 生成 arm64-v8a 与 x86_64 双架构 Debug 和未签名 Release。调试应用、测试包及 Probe 通过签名验证。Debug 和 Release 应用通过 `zipalign -c -P 16 4`。对比两种构建的引擎、TUN 辅助程序和 7 个插件，内容一致。两架构的原生引擎和辅助程序均通过 16 KiB 段对齐检查，插件内文件与仓库逐字节相同。应用和 Probe 的 Debug Lint 均无报错或警告。

### 性能复验

[分段与分页基准](../engine/recording_bench_test.go)生成 20,000 条小记录和 1 条 8 MiB 的大响应。计时从首次索引和查询完成后开始，每次读取 80 条或 64 KiB。只缓存偏移和查询摘要，不缓存正文。初次筛选需要扫描索引。这组历史数据不含 JNI 和界面绘制，不能据此推算设备的抓包吞吐量。

| ARM64 模拟器 | 首次建索引后翻页 | 同一筛选条件下翻页 | 读取 8 MiB 正文末段 | 自动检查 500 条小请求 |
| --- | ---: | ---: | ---: | ---: |
| Android 12 | 0.54–0.75 ms | 0.57–0.63 ms | 0.94–1.08 ms | 86–146 ms |
| Android 17 | 0.21–0.68 ms | 0.21–0.66 ms | 0.33–1.04 ms | 32–109 ms |

前三列给出两次基准运行中每次操作的平均耗时范围。最后一列给出四轮批量测试的总耗时范围。每轮同时入队 502 条仅带合成查询串的 GET，内存列表保留其中 500 条。不同轮次的宿主机负载有差异，两台模拟器的速度不宜直接比较。用例包含入队和确认结果的时间，未计算网速与远端耗时。

```sh
cd engine
go test -race -shuffle=on -count=5 ./...
go test -run '^TestPassiveBurstAndEviction$' -count=3 -v
go test -run '^$' -bench '^BenchmarkRecording$' -benchmem
```

## 会话分析、重放与 HAR

2026-12-17。使用两个独立的 ARM64 模拟器，Android 12 为 4 KiB 页，Android 17 为 16 KiB 页。测试数据来自仓库内示例和本机回显服务。

| 验证过程 | 观察结果 |
| --- | --- |
| 从系统文件选择器导入 [shop.har](../tools/shop.har)，再用[商城练习中的库存与重试](../README.md#体验-android-会话分析)复核 | 6 条 HTTP 记录、2 个主机、1 条异常。P50 为 164 ms，P95 为 910 ms。第 2 页首次耗时 910 ms，返回 503，重试耗时 254 ms，返回 200。按时间先后勾选两条第 1 页记录，响应差异中 `items[0].stock` 从 12 变为 9。 |
| 导出已保存的 6 条记录，再单独导出选中的 2 条 | 开启查询串和正文时，6 条记录的地址、耗时、响应正文与样本一致。默认设置导出的两条耗时分别为 135 和 164 ms，不含查询串、正文、备注或原始 Cookie 值。两份文件及原样本均通过 `har-schema@2.0.0` 的 HAR 校验。 |
| 在 Android 17 先安装 `5cdb1dd` 的调试包，导入 [items-before.http](../tools/items-before.http)，加紫色标记和备注，保存并强制停止，随后覆盖安装新版 | 旧存档文件逐字节一致。原标记、备注和重复的 `tag` 参数均可查看。从站点地图加入 `shop.example.test`，保存筛选预设，冷启动后应用于商城示例，保留 5 条请求，排除静态站点的 CSS。 |
| 按[外部客户端测试](#复现外部客户端测试)在 Android 12 只抓 Axiom Probe。先选中 3 条记录，再让 Probe 请求 `/ads` | 退出多选后列表有 4 条。含查询串和正文的 HAR 只包含两条 `/items?page=1` 和一条 `/feed`，全部为 200，文件通过 HAR 校验。 |
| 停止抓包，把查询参数改为 `page=2`，另存为 `PageTwo`，确认发送一次 | 本机服务只收到一次新请求。响应对比准确列出 `page`、`items[0]` 和 `items[1]` 三处变化。原记录保留第 1 页的 `oak` 和 `lime`，重放草稿有 1 份副本、1 条发送历史。 |

另启动 [NetLab 本地回显服务](../netlab/README.md#使用本地回显服务)，在 Android 12 只抓 `dev.netlab`。切到「模拟器」目标，执行当时的 18 个本地样例，再单独执行 2 次 WebSocket。服务只监听电脑的回环地址。虚拟 Wi-Fi 访问宿主机时曾出现连接中断，改走该模拟器的虚拟以太网后完成测试。

- 计入两次重定向后共 22 条交换，其中 3 条为 WebSocket 握手。3 条连接共 18 条消息。选择接收方向，搜索 `netlab`，新连接加入后命中数从 2 变成 3。连续点「下一条消息」按顺序定位到不同连接中的第 3 条消息。二进制回显的原始值与编解码输入均为 `00 01 02 03 7f ff`。保存后覆盖安装，关闭帧显示 `1000 · "done"` 和 `03 e8 64 6f 6e 65`，存档文件字节不变。
- 主动开启查询串和正文后，HAR 中 22 条记录的地址、状态码、耗时和响应内容均与抓包数据核对一致。64 KiB 的二进制响应通过 Base64 还原。Gzip 的传输长度为 183 B，解压后为 214 B，导回应用后可以查看 14 个 JSON 字段。文件通过 HAR 校验。重新导入时有 1 条二进制请求正文不完整，0 条跳过。时间线计入 19 条样本，`/delay/2` 排名第一，耗时约 2 秒。
- 回显服务把 Cookie 原值写入响应正文。开启正文时，即使开启头部遮盖也能在预览看到 1 条重复值警告，预览本身不显示原值。每条交换最多检查 16 个长度至少为 4 字节的已遮盖值，范围限于本条记录将导出的文本正文。这个提示无法覆盖所有敏感内容。

[Android 测试](../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt)覆盖目录边界、预设、反向搜索、消息定位、分位数、多选、JSON 字段和命名副本。[HAR 测试](../engine/har_test.go)覆盖版本选择、遮盖、二进制、压缩与解压后的长度、预览与确认之间的数据变化及容量限制。[消息测试](../engine/message_history_test.go)覆盖分页、消息淘汰和并发更新。[解码测试](../engine/smart_decode_test.go)覆盖分层识别和输出边界。

本次回归结果如下。

- Android 12 和 Android 17 在默认尺寸下各通过 76 项，另有 2 项专用 Root 测试按条件跳过。Android 12 在 360 dp 宽、字体倍率 1.15 下也通过 76 项，同样跳过 2 项。两个模拟器上的安装包均与本地调试包的 SHA-256 一致。
- Android 15 ARM64 真机通过 ADB 覆盖安装，安装包 SHA-256 与本地调试包一致。冷启动耗时 749 ms，原有目标应用和抓包方式保留。内置 HAR 预览显示 6 条 HTTP 记录，内容不完整和跳过均为 0。此次真机验证未导入记录、启动抓包或测试 Root 透明代理。
- 修复了首次打开 HAR 导出面板时偶尔不显示统计的问题。面板打开后再生成预览，统计和保存按钮读取同一份结果。两台模拟器各连续通过 30 次冷启动导出预览测试。
- 在小屏幕上搜索应用时，软键盘会挤掉结果列表。搜索时收起说明、选中后关闭键盘，已通过[应用选择器测试](../app/src/androidTest/java/dev/axiomcap/ObserverTest.kt)和手动输入包名选择 NetLab 的验证。
- `go mod verify`、`go mod tidy -diff`、`go vet ./...` 和 `go test -race -shuffle=on -count=3 ./...` 通过。每轮运行 113 项常规测试和一组协议解析种子测试。
- 调试包、测试包和未签名 Release 包构建成功，Lint、调试包与测试包签名、16 KiB 对齐检查通过。分别检查了 ARM64、x86_64 单架构和双架构打包。调试包和 Release 包内置的 `shop.har` 均与仓库样本逐字节一致。

可在已安装当前调试包及测试包的专用模拟器上单独复验。下列命令中的 `ANDROID_SERIAL` 应指向该模拟器。

```sh
(cd engine && go test -race -run '^(TestHAR|TestMessageHistory|TestMessageProtocol|TestTextSearch|TestSmartDecode|TestMarkSelection)' ./...)
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class dev.axiomcap.ReviewTest dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

## 扩展中心

2026-12-17。在独立的 Android 12 ARM64 模拟器上，从 `1406891` 构建旧版，保存一份已启用的双向快速改包和一份停用的响应脚本，再安装并启用「Mock 响应」「业务状态码」。覆盖安装新版后，「我的扩展」显示已启用 3 / 4，旧版的匹配范围和开关保留。请求顺序中只有双向改包，响应顺序为改包、停用的脚本、Mock。点冲突提示的「调整」，将 Mock 上移两次，强制停止后冷启动，确认只有响应顺序改变。

- [Android 测试](../app/src/androidTest/java/dev/axiomcap/PluginTest.kt)验证范围完全覆盖和部分重叠的提示、跨类型调序、停用与再启用、界面重建、删除后的顺序、脚本生成插件和授权确认。360dp 宽、字体倍率 1.15 下通过 10 项脚本和 6 项插件测试。默认尺寸下 62 项通过，2 项专用 Root 测试按条件跳过。
- [引擎测试](../engine/plugin_test.go)用本机 HTTP 服务验证两种改写在不同阶段分别优先、相同 ID 的隔离、无修改或异常时不再执行下一项，以及脚本打包后的安装、匹配范围、权限和改写结果。通过 `go vet ./...` 和 `go test -race -shuffle=on -count=1 ./...`。
- Debug、未签名 Release 构建和 16 KiB 对齐检查通过，Debug 签名验证和 Lint 通过。本次没有在真机上抓包。

## 插件标签的筛选、统计与搜索

2026-12-19。在 Android 12 ARM64 模拟器上通过插件、工作区、历史记录、分析、抓包控制共 56 项测试，无跳过。调试包包含 ARM64 和 x86_64，Android Lint 未发现问题。引擎通过 `go vet ./...`、`go test -count=1 ./...` 及搜索相关测试的竞态检测。

- [界面测试](../app/src/androidTest/java/dev/axiomcap/PluginTest.kt)只启用「业务状态码」后导入[商城示例](../tools/shop.har)，核对 3 条成功、1 条异常、2 条无标签。验证点标签筛选、多选、预设读写、从统计返回列表、快速搜索、正则搜索及停用后清除旧结果。另用 270 条记录确认能找到列表末尾唯一的异常。
- 测试中打包一个只匹配 POST 的自定义插件，返回两个同名不同色的标签，核对单条记录只计一次，并与内置插件的同名标签分开筛选。故意抛出异常的回调验证失败记录不计入无标签和排除搜索结果。
- [搜索测试](../engine/history_test.go)覆盖来源快照与会话隔离、正则、大小写、排除匹配和全部字段搜索。下一次不带标签的搜索不会沿用上一次的标签。

## 插件

2026-12-17。按[插件说明](../README.md#插件)在 Android 12 ARM64 只读模拟器中安装「业务状态码」，确认安装后默认停用。授权后强制停止应用并冷启动，抓包首页仍显示已启用 1 个插件。另用[外部客户端测试](#复现外部客户端测试)的本地服务、Axiom Probe 和系统文件选择器验证从电脑导入、运行及导出。只抓 Probe 的流量，测试包限制为该应用、`GET`、`10.0.2.2`、`/items`，声明请求改写、响应改写、会话存储和列表标签。

| 操作 | 本地服务收到 | 客户端和列表 |
| --- | --- | --- |
| 连续请求两次 `/items?page=1` | 两次 `/items?page=2` | Probe 两次都收到第 2 页的 `pine`，计数依次为 1、2，列表显示两个「商品列表」标签 |
| 请求 `/feed` | `/feed` | 内容不变，无插件标签 |
| 在同一次抓包中停用并再次请求 | `/items?page=1` | 第 1 页的 `oak` 和 `lime`，之前的动态标签随停用消失 |

导出包和导入包的 SHA-256 一致。卸载后应用插件目录只剩索引。另从[接口文档](plugins.md)的示例直接生成安装包，用引擎验证 GET 记录的耗时标签与详情结果。

- [引擎测试](../engine/plugin_test.go)和[签名测试](../engine/plugin_catalog_test.go)覆盖 ZIP 路径与大小、检查期间不执行入口、权限裁剪、改写顺序、断点、超时、并发撤销、数据隔离、升级回退、输出限制、订阅签名、目录版本和包摘要。Android 12（4 KiB 页）与 Android 17（16 KiB 页）各通过 3 轮 ARM64 插件测试，每轮 9 项。macOS 通过 `go mod verify`、`go mod tidy -diff`、`go vet ./...` 以及 `go test -race -count=5 -shuffle=on ./...`。
- [Android 插件测试](../app/src/androidTest/java/dev/axiomcap/PluginTest.kt)覆盖授权、设置、界面重建、卸载、多个分析与标签同时运行、JSON 结构浏览、工具输入、编解码撤销、会话报告预览和签名目录。公钥、签名、索引与下载数据使用本地测试向量，未连接外部仓库。测试需要插件列表为空的专用模拟器。
- Android 12 和 Android 17 在默认尺寸下各通过 60 项，另有 2 项专用 Root 测试按条件跳过。Android 17 首轮模拟器在工作区测试期间因图形缓冲区错误退出，切换到主机图形后端后完整通过。
- 全量回归后补充了空表格行的校验和反例，防止插件返回 `rows: [null]` 时界面尝试读取空行。重新构建后，两版 Android 各重新通过 3 轮引擎插件测试及 4 项插件界面测试。其间 Android 12 模拟器的共享网络连接中断，重启测试实例后完成界面测试。
- Android 12 在 360dp 宽、字体倍率 1.15 下也通过了插件专项测试。原有应用选择器测试 `observerPickerSupportsAnyAppAndAllAppsWithoutManualSubscription` 在该尺寸下找不到「确认选择」。同环境下用改动前的 `e5455de` 构建也复现这一问题。此问题已在后续[会话分析验收](#会话分析重放与-har)中修复并回归。
- Debug APK 和测试包通过签名校验，Debug 和未签名 Release 通过 16 KiB 对齐检查，均含与构建产物一致的 5 个插件包。Debug Lint 无错误，保留一条 Gradle 版本更新提示。此次未在真机或 Root 透明代理上验证插件。

在已安装调试包与测试包的专用模拟器上，可单独复验插件。

```sh
(cd engine && go test -race -run '^TestPlugin' ./...)
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class dev.axiomcap.PluginTest dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

## 快速改包

2026-12-17。按[快速改包](../README.md#快速改包)操作，在 Android 12 ARM64 模拟器上直接编辑内置响应正文。使用 360dp 宽、字体倍率 1.15 的窗口检查键盘显示和全屏编辑。[10 项脚本仪器测试](../app/src/androidTest/java/dev/axiomcap/ScriptTest.kt)通过，覆盖以下场景。

- 同时修改请求头 `Accept` 和响应正文，页面重建和离线试跑后仍保留两边的修改。启用一个改包，抓包配置包含两个阶段。重新打开并还原响应正文后，保存会停用改包，只保留请求脚本。
- 导入有两条 `X-Tag` 的请求，清空再还原正文，单独把第二条头的值从 `two` 改成 `new`。试跑保留第一条的值 `one` 和原始正文。改包没有保存原正文、Cookie、未修改的自定义头值或查询串。
- 通过「按规则改写」从样本选择 JSON 字段、设置查询参数、调整顺序并保存。尝试设置 Cookie 时拒绝生成脚本。

[引擎回归](../engine/rewrite_test.go)使用本机 HTTP 服务确认客户端收到替换后的整段正文和指定响应头，原始响应仍保留在会话里。另验证后续请求的其他头部和正文保持各自的值，缺少指定的同名头时跳过。通过 `go vet ./...` 和 `go test -race -shuffle=on ./...`。Android 12 完整回归中 56 项通过，2 项专用 Root 测试按条件跳过。调试包通过签名和 16 KiB 对齐检查。本轮未在实体设备上验证。

## JavaScript 脚本

2026-12-17。按[外部客户端测试](#复现外部客户端测试)准备宿主机和 Android 12 ARM64 模拟器。用本地 VPN 只抓 Axiom Probe 的流量，点击 `/items?page=1`。从原记录的「⋮ → 用脚本试跑」新建两份脚本，分别导入 [page.js](../tools/scripts/page.js) 和 [items.js](../tools/scripts/items.js)。限制应用为当时的测试客户端、方法为 GET、主机为 `10.0.2.2`、路径为 `/items`。两个阶段分别试跑和保存后，在同一次抓包中启用，再停用。

| 操作 | 受控服务端收到 | Probe 收到 |
| --- | --- | --- |
| 启用前 | `/items?page=1` | 第 1 页，`oak`、`lime` |
| 离线试跑 | 无新增请求 | 原记录不变 |
| 同时启用请求和响应脚本 | 一次 `/items?page=2` | 第 2 页，仅 `pine` |
| 停用两份脚本 | `/items?page=1` | 第 1 页，`oak`、`lime` |

不匹配的 `/ads` 正常交付。停止抓包后，核对本机会话中同时保留原始请求、实际发送的请求、含 `pine` 和 `fir` 的上游响应、只含 `pine` 的交付正文及两次执行摘要。存档没有附带脚本源码或控制台日志。另在启用两份脚本后覆盖安装调试包，确认冷启动首页显示已启用 2 份，开始抓包后再次得到第 2 页的 `pine`，`/feed` 原样交付。

- **引擎**　macOS arm64、Go 1.26.5 通过 `go mod tidy -diff`、`go mod verify`、`go vet ./...`。78 项测试和 1 个模糊测试的种子用例通过 5 轮随机顺序竞态检查。另在 Android 12（4 KiB 页）和 Android 17（16 KiB 页）分别运行 3 轮 [13 项 ARM64 脚本测试](../engine/script_test.go)。覆盖 HTTP/1.1 分块读写、h2c、HTTPS/2、HTTPS/3、压缩正文、尾部字段、长流和大正文、规则顺序、并发、取消、超时、非法改写及重放隔离。
- **执行开销**　开发机 Apple M5 同时运行模拟器回归时，改写响应头、小 JSON 和约 60 KiB 的 JSON 各执行 1,500 次，单次均值约为 0.63、0.66 和 2.60 ms。另连续改写小 JSON 10,000 次，全部成功。计时包括新建运行时、数据转换、执行、验证和释放，不含网络和界面开销。手机上的延迟与内存占用需在目标设备上另测。
- **应用**　Android 12 和 Android 17 模拟器各通过 52 项默认仪器测试，另有 2 项专用 Root 用例按条件跳过。两台模拟器分别复跑 [6 项脚本仪器测试](../app/src/androidTest/java/dev/axiomcap/ScriptTest.kt)两轮，全部通过。复跑时 Android 12 使用 360dp 宽、字体倍率 1.15。覆盖离线试跑、敏感头、记录移出、编辑器重建、脚本排序、启用确认、修改后停用、删除与模式隔离。手动导入 32,767 字节、超过 8,000 行的脚本，确认能独立滚动代码、全屏编辑和试跑。超限输入回归确认代码与光标位置同时保留。
- **构建**　Debug、测试 APK 和未签名 Release 构建成功。Debug 和测试包通过签名验证。两种应用构建都通过 `zipalign -c -P 16 4`，arm64-v8a 和 x86_64 的引擎库与 TUN 辅助程序均通过 16 KiB 段对齐检查，同架构文件在两种构建中逐字节一致。已核对两份 QuickJS 许可文本。Debug Lint 无错误，app 有一条 Gradle 版本更新提示，probe 无警告。
- **真机**　Android 15 ARM64 设备覆盖安装后正常启动，安装包 SHA-256 与本机构建产物一致。分别用内置样本试跑请求和响应脚本，两个阶段都成功添加 `x-debug: AxiomCap`。本次真机验证未开启抓包，也未保存或启用脚本。

复验时先指定专用模拟器的 `ANDROID_SERIAL`，在仓库根目录执行以下命令。用法及使用限制见[脚本说明](../README.md#javascript-脚本)。

```sh
(cd engine && go test -race -shuffle=on -count=5 ./...)
(cd engine && go test -run '^$' -bench '^BenchmarkScriptResponse$' -benchtime=1500x)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb -s "$ANDROID_SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class dev.axiomcap.ScriptTest dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

## 会话分析和重放草稿

2026-12-17。按[离线体验步骤](../README.md#用两份-http-明文对比)在 Android 12 上从系统文件选择器导入两份样本。跨会话对比准确显示 `items[1].stock` 从 12 变为 9。检查器保留两个 `tag`、无等号的 `flag` 和空值 `empty=`。将 `state` 的解码值继续用 Base64 解码，得到 `{"page":1}`。搜索 `Lime` 后全屏正文定位至对应字段。

| 环境 | 结果 |
| --- | --- |
| macOS arm64，Go 1.26.5 | `go mod tidy -diff`、`go mod verify`、`go vet ./...` 通过。65 项测试及 1 个模糊测试的种子用例全部通过 5 轮随机顺序竞态检查，无跳过。 |
| Pixel 6，Android 12，4 KiB 页 | 开启下节所述的专用 Root 测试环境，48 项仪器测试全部通过。另在设备上直接执行 8 项 ARM64 引擎测试，全部通过。 |
| Pixel 10，Android 17，16 KiB 页 | 默认仪器测试 46 项通过，2 项 Root 用例按条件跳过。另在设备上直接执行 8 项 ARM64 引擎测试，全部通过。 |
| 构建 | Debug、测试 APK 和未签名 Release 构建成功。app 与 probe 的 Debug Lint 无问题。Debug 和测试包通过签名验证。两种应用构建均通过 `zipalign -c -P 16 4`，arm64-v8a 与 x86_64 的引擎库、TUN 辅助程序均通过 16 KiB 段对齐检查，同架构文件在两种构建中校验和一致。 |

[15 项新增仪器测试](../app/src/androidTest/java/dev/axiomcap/AnalysisTest.kt)覆盖搜索范围与隐私、匹配消息和修改版本导航、压缩 JSON 原文定位、跨页查找、标注保存与导出、站点归并、字段和字节差异、参数与编解码、独立草稿和容量清理。使用回环服务确认保存副本、取消发送均不产生请求，确认发送后只收到一次修改后的请求，结果归入原会话。另在 360dp 宽、字体倍率 1.15 的环境检查搜索面板和编解码的键盘交互。

原生测试见[历史与检索](../engine/history_test.go)和[编解码](../engine/decoder_test.go)，包括装入 501 条记录后仅返回保留的 500 条、并发更新保留用户备注、拒绝超限的解压结果。复验新增应用用例时，在专用模拟器上安装 Debug 与测试 APK，指定其 `ANDROID_SERIAL` 后执行以下命令。

```sh
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class dev.axiomcap.AnalysisTest dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
(cd engine && go test -race -shuffle=on -count=5 ./...)
```

**边界与观察**　本轮使用只读模拟器，没有在实体设备验证。开发初期在 Android 12 一次冷启动回归中，应用选择器测试结束销毁 Activity 时曾出现 Compose `SlotWriter` 越界异常。连续 5 轮 `ObserverTest`、后续完整回归及最终构建上额外 11 次进程冷启动复测（Android 12 上 8 次、Android 17 上 3 次）均未复现，根因尚未确认。

## Root 透明代理的 UDP 和 HTTP/3

**2026-12-28 双栈 UDP 回归**　Android 12 ARM64 只读模拟器使用双栈 `eth0`，SELinux 保持 enforcing。运行 [Root 转发](../app/src/androidTest/java/dev/axiomcap/RootProxyTest.kt)和[抓包方式界面](../app/src/androidTest/java/dev/axiomcap/CaptureMethodGuideTest.kt)两组测试，21 项通过，另有 3 项需要设备端授权环境的用例按条件跳过。

- 原生 UDP TPROXY、回退到 TUN、无 TUN 和原始包路径均做了双向回显。使用同一源端口访问宿主机两个端口，IPv4 载荷为 17、1350、4096 字节，IPv6 为 17、1200、1350 字节。另测双栈 HTTP/3、已连接 UDP 的 DNS 规则、应用归属和收发统计。
- 单独使 IPv6 UDP 启动自检失败，确认只有该路径回退到 TUN，IPv4 UDP 和双栈 TCP 仍走 TPROXY。主动结束 IPv4 UDP 中继后健康检查报错，结束会话后未见残留的转发链或策略路由。
- 在这个模拟器上，向宿主机 `fec0::2` 回显 4096 字节 IPv6 UDP 数据报时，直连、TPROXY 和 TUN 均超时。常规回显用例不依赖这项能力。原生中继的 4096 字节回环自检和 [gVisor 双栈测试](../engine/tun_protocol_test.go)通过，未验证实体网络的大包传输。
- [映射测试](../engine/udp_mapping_test.go)验证跨目标端口复用、同 IP 换端口回包、歧义丢弃、跨应用隔离和临时写失败恢复。[QUIC 测试](../engine/quic_test.go)让同一 UDP 五元组同时承载 v1 和 v2，验证关闭一条连接后另一条仍能处理请求，并拒绝另一主机名继承已有权限。

**历史记录，2026-12-17**　Android 12 ARM64 只读模拟器使用测试 shell 获取 Root，SELinux 保持 enforcing。[设备测试](../app/src/androidTest/java/dev/axiomcap/RootProxyTest.kt)运行正式的网卡辅助程序、转发脚本、应用 JNI 和引擎。测试只把独立客户端所在的 shell UID 送入代理。应用端使用实际套接字归属查询，测试客户端仅信任传入的本机调试 CA，未向系统安装证书。

- **协议与来源**。同一会话在 IPv4 的 443 和 IPv6 的 8443 端口分别发起 QUIC v1、v2 的 HTTP/3 请求，另发起 IPv4 TCP 上的 HTTP/2 请求。五次请求都在应用内按路径规则返回 403。核对客户端协议、ALPN、QUIC 版本、应用归属、目标 IP、Root 来源和双向流量。该模拟器缺少 IPv6 NAT 表，IPv6 UDP 仍生效。
- **数据报**。同一未连接套接字依次访问宿主机的两个本地 UDP 回显服务，17、1350、4096 字节的数据报均收到原始内容，来源 IP 和端口一致。另用已连接的 UDP 套接字验证根据查询名阻断 DNS。
- **降级和停止**。预先占用 IPv4 策略路由优先级 9971，外部规则保留，IPv6 UDP 独立工作。移除运行中的 IPv6 策略后健康检查失败。关闭控制管道模拟应用退出，确认转发链和路由消失。另验证无 TUN 时保留 TCP。两个模拟器分别重复执行 100 次 TCP 关闭测试，停止返回后旧监听端口不可连接。
- **主机和设备引擎**。57 项 Go 测试和解析器种子在 macOS 上通过 5 轮随机顺序竞态检查。覆盖 [TUN 接入及文件描述符释放](../engine/tun_protocol_test.go)、[IPv6 HTTP/3 上游](../engine/quic_test.go)、[按流断点和编辑](../engine/multiplex_test.go)、[独立重放](../engine/replay_protocol_test.go)。曾在改动前后复现双栈 UDP 套接字接收 IPv4 回包超时。已知目标 IP 时按地址族建套接字，三项曾超时的测试各连续通过 60 次。Android 12 和 Android 17 各通过 18 项 ARM64 原生网络测试。
- **HTTP/3 双向编辑**。在 Root 模式的 QUIC v2 测试中，请求断点把 `page=1` 改为 `page=2`，IPv6 上游确认收到修改后的参数。响应断点把上游的 200 和原文改为 201 和 `edited`。客户端收到修改后的响应，记录保留上游和实际交付的状态码。
- **应用与构建**。Android 12 上通过 33 项仪器测试。Android 17 上通过 31 项，跳过两项需要 Root 的测试。Debug 与未签名 Release 均构建成功，已核验 Debug 签名、两份 APK 的对齐，以及 arm64-v8a 和 x86_64 引擎库与 TUN 辅助程序的 16 KiB 段对齐。

**复验条件**。使用专用 Android 12 ARM64 userdebug 模拟器，需有 IPv4、IPv6 路由，且测试 shell 可执行 `su 0 sh`。只连接这一台模拟器，或设置 `ANDROID_SERIAL`。测试会临时修改网络规则并生成或复用测试应用的调试 CA。默认仪器测试不运行需要 Root 的用例。下方命令还会测试多应用排除模式，短暂接管除指定 UID 和自身以外的本机流量，请只在专用模拟器上执行。先在仓库根目录的一个终端启动[回显服务](../tools/root_udp_client.go)，结束后用 Ctrl+C 关闭。

```sh
(cd engine && go run ../tools/root_udp_client.go serve)
```

另一个终端运行以下命令。确保模拟器能通过 `10.0.2.2` 和 `fec0::2` 直接访问宿主机的回环服务。先用 `echo` 检查直连，再用 `echo6-large` 单独记录 IPv6 大包基线。下方命令假设双栈网卡为 `eth0`，请根据实际接口修改 `-e rootDualStack eth0`，省略此参数将跳过 TCP 网卡专项。

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
(cd engine && CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -o ../app/build/axiomcap-h3 ../tools/root_udp_client.go)
adb push app/build/axiomcap-h3 /data/local/tmp/axiomcap-h3
adb shell chmod 755 /data/local/tmp/axiomcap-h3
adb shell /data/local/tmp/axiomcap-h3 echo
adb shell /data/local/tmp/axiomcap-h3 echo6-large
adb shell am instrument -r -w -e rootUdp yes -e rootDualStack eth0 -e class dev.axiomcap.RootProxyTest,dev.axiomcap.CaptureMethodGuideTest dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
adb shell rm -f /data/local/tmp/axiomcap-h3
```

**验证边界**。设备上的 HTTP 请求由路径规则本地响应，实际 HTTP/3 上游往返使用引擎测试的本地 TLS 服务。Android 17 模拟器没有运行 Root 脚本。未验证 Magisk 或 KernelSU 真机授权、与其他 VPN 并行运行、长期吞吐或不同厂商内核的兼容性。

## HTTP/2、HTTP/3 及消息协议

2026-12-17。当前支持范围见[协议支持](../README.md#协议支持)。下方日期更早的验收记录只对应当时版本。

- **主机**。macOS arm64 和 Go 1.26.5。`go mod tidy -diff`、`go mod verify`、`go vet ./...` 通过。`go test -race -shuffle=on -count=5 ./...` 中 55 项测试均通过 5 轮，无跳过。主机语句覆盖率 84.4%。最终版 `FuzzProtocolParsers` 使用 3 个工作进程运行 2 分钟，完成 1,374,100 次输入，未发现崩溃。
- **Android**。Pixel 6（Android 12，4 KiB 页）和 Pixel 10（Android 17，16 KiB 页）两个只读模拟器各通过 30 项应用仪器测试和 23 项设备端 ARM64 Go 协议测试。Debug 与未签名 Release 均构建成功，两个 APK 中的 arm64-v8a、x86_64 原生库逐字节一致。已核验 Debug 签名、两份原生库的 16 KiB 段对齐及两个 APK 的对齐。Android Lint 无错误，app 有 5 条版本提示和 1 条已有的 Compose 参数顺序提示，probe 无警告。
- **多路复用**。[真实本地 TCP 和 UDP 服务](../engine/multiplex_test.go)验证 h2c、只提供 h2 的 TLS 客户端与 HTTP/3。当一条流等待断点时，同连接其他流能完成或命中拦截。覆盖请求及响应修改、取消后票据失效、gRPC 双向流与尾部状态、SSE 更新与淘汰、已知与未知长度的大正文回显。上游只支持 HTTP/1.1 时核对了实际协商版本及发送次数。
- **QUIC 与重放**。[QUIC 测试](../engine/quic_test.go)覆盖 v1、v2、按可见服务器名阻断、非 HTTP 的 DoQ、缺少调试 CA、应用未知或不匹配、损坏的首包和后续大数据报。检查透传时的数据报边界和原始内容。[独立重放](../engine/replay_protocol_test.go)在 h2c、TLS HTTP/2、两种 QUIC 版本上核对请求和响应尾部字段，并验证不受信的上游证书不会被接受。
- **消息与工作区**。[解析和预览](../engine/preview_test.go)覆盖 Protobuf、gRPC-Web 的分段 Base64 与内嵌状态、Connect、gzip、deflate、Brotli、Zstandard、解压上限与离线样本。[WebSocket](../engine/websocket_test.go)覆盖压缩、分片和中途控制帧。[其他协议](../engine/protocol_test.go)覆盖并行 A / AAAA、HTTPS 记录、TCP DNS、HTTP/3 上的 DoH GET / POST、MQTT 和协议特征。[工作区](../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt)及[流程测试](../app/src/androidTest/java/dev/axiomcap/WorkflowTest.kt)通过 JNI 验证导入、筛选、打开存档、展开消息、预览和尾部字段遮盖。

**复验边界**。[TUN 集成测试](../engine/tun_protocol_test.go)用第二个 gVisor 网络栈模拟客户端，以数据报套接字对替代 TUN 文件描述符。IPv4、IPv6 流量均经过正式引擎的转发入口，用路径规则在本地返回 403。应用归属和测试 CA 由测试提供。上游往返使用本地测试服务，未连接第三方站点。模拟器运行 QUIC 时系统只提供了 512 KiB 的 UDP 接收缓冲区，未调整系统配置。以上结果不代表真机持续吞吐、真实运营商网络表现或所有应用的证书兼容性。

**复验命令**。在仓库根目录执行，仪器测试使用专用测试模拟器。

```sh
(cd engine && go mod verify && go vet ./... && go test -race -shuffle=on -count=5 ./...)
(cd engine && go test -run '^$' -fuzz '^FuzzProtocolParsers$' -parallel 3 -fuzztime 2m)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:lintDebug :netlab:lintDebug :netlab:testDebugUnitTest
./gradlew :app:connectedDebugAndroidTest
```

## eCapture 安装、启停与只读订阅

2026-12-16，Pixel 6（Android 12）和 Pixel 10（Android 17）只读模拟器各通过 25 项仪器测试。双 ABI 调试包构建通过，Android Lint 报告 0 个错误、6 条警告（5 条版本提示，1 条已有的 Compose 参数顺序提示）。

- [Android 测试](../app/src/androidTest/java/dev/axiomcap/ObserverTest.kt) 使用本机 WebSocket 测试服务和 [v2.12.0 LogEntry 序列化的合成消息](../app/src/androidTest/assets/ecapture-v2.frames)。覆盖选择旁路、端口和配置、前台服务、JNI、请求列表与预览。单次 GET 和 200 响应合并为一条 54 ms 的只读记录，可独立重放，无断点入口。停止后测试服务检测到连接关闭，应用保留保存入口。端口不可用时不启动 VPN，也不替换旧会话。
- [Go 测试](../engine/ecapture_test.go) 覆盖握手与异常消息、旁路不应用拦截规则、进程名筛选、HTTP/1.x 顺序配对、HTTP/2 两个流逆序返回、二进制正文、截断和淘汰、停止后拒绝迟到记录、归档重开及向本机服务独立重放。通过 `go mod verify`、`go vet ./...` 和 `go test -race -count=2 ./...`。
- [安装器测试](../engine/ecapture_install_test.go) 覆盖架构、两层 SHA-256 校验、解压成员和权限、失败保留旧版、临时文件清理及随机订阅路径。另用 [v2.12.0 官方发布包](https://github.com/gojue/ecapture/releases/tag/v2.12.0) 实测了 ARM64 和 x86_64 两份压缩包的解压及哈希。两台 ARM64 模拟器均通过应用内下载、校验、移除和离线导入测试。下载测试使用 Android 系统 HTTP 代理。
- Android 仪器测试还覆盖了普通应用的搜索与选择、无匹配结果提示、全部应用、取消时保留配置、启动失败时关闭子进程、停止时保留外部进程。另用独立的 Android 12 ARM64 测试模拟器（内核 5.10）执行了[启动脚本](../app/src/main/assets/ecapture.sh)，确认错误哈希和提前退出得到处理。官方采集器就绪后关闭控制管道，观察到进程退出，临时目录已清空。
- 真实采集验证使用临时构建的调试版 probe，经 HTTPS 访问宿主机受控的 `/items?page=1`。官方 eCapture 上报的两条消息都没有进程名，AxiomCap 依据已限定的 UID 合并为一条状态码 200 的记录。对照组只改变采集 UID，同一请求仍返回 200，工作区没有产生记录。当时的默认 Probe 使用 HTTP，临时 HTTPS 证书与测试代码不随应用交付。
- 真实探针由模拟器的 Root 测试 shell 启动，订阅走应用 JNI。尚未在 KernelSU 或 Magisk 真机验证授权弹窗和完整启停链路。不同 TLS 库、与既有代理共存、异常断电和持续高吞吐仍需进一步测试。

## 全部应用 HTTPS 抓包与证书升级

2026-12-16，Pixel 6（Android 12，已安装用户 CA）和 Pixel 10（Android 17，未安装 CA）只读模拟器各通过 20 项仪器测试。切换目标应用不改变 HTTPS 状态。Android Lint 无错误，保留 5 条版本提示。

- Android 12 从旧版升级后，查看证书时原指纹和到期时间未变。通过系统文件选择器导出模块后，证书到期时间从 2027-01-15 变为 2125-12-16。ZIP 中的公开证书与再次导出的 `.crt` 逐字节一致。Android 17 上模拟写入失败后，旧证书指纹和到期时间保持不变。
- 在 Android 12 用户证书库安装新 CA，选择全部应用，两个不同 UID 的临时测试客户端在同一次抓包中访问本地测试地址。两个客户端均校验了 `sample.axiom.test` 的连接证书，路径规则 `/capture` 均返回本地 403。详情分别显示正确的包名、查询参数和 HTTPS/1.1。未向上游发送请求，未在真机上安装模块。
- [Go 测试](../engine/certificate_test.go) 覆盖指定应用和全部应用的 TLS 握手、证书有效期与到期拒绝签发，以及归属未知和不支持的协议透传。通过 `go vet ./...` 和 `go test -race -count=2 ./...`。

## 请求预览、采集设置与长列表

2026-12-16，在 Pixel 6（Android 12）和 Pixel 10（Android 17）只读模拟器上各通过 19 项仪器测试。

- [工作区测试](../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt) 从 500 条记录中按域名筛出 250 条，滚动到第 111 条，切换到「请求」后前后浏览，验证相邻记录遵循过滤顺序并保留页签。点预览外侧、点关闭按钮和系统返回键均可退出。关闭后核对筛选条件和列表位置。另覆盖目标选择立即持久化、停止后保存及「新抓包」返回首页。
- [证书测试](../app/src/androidTest/java/dev/axiomcap/CertificateTest.kt) 验证有效期与不同证书库匹配结果，检查面板只读检测和已移除的开关。本轮未在真机安装证书，也未验证外部应用的 HTTPS 往返。
- [引擎测试](../engine/engine_test.go) 在满 500 条时修改一条、新增一条。增量快照只返回这两条摘要和保留记录的 ID 顺序。另验证淘汰、停止中断、会话删除。通过 `go vet ./...` 和 `go test -race -count=2 ./...`。
- 在 Pixel 6 模拟器用含三个应用的 500 条合成 HTTP 记录，对改动前后的调试包各做三轮滑动。每轮预热后连续上滑八次，`dumpsys gfxinfo` 报告的第 95 百分位帧耗时分别在 14–20 ms 和 14–19 ms 之间。结果有波动，仅覆盖静态会话，未测量真机实时抓包时的帧率。

## 按应用调试 HTTPS 与证书安装检测（旧版手动开关）

2026-12-16 在 macOS ARM64 主机上验证了[抓包证书配置](../README.md#安装抓包证书)。

- Pixel 6（Android 12）和 Pixel 10（Android 17）只读模拟器各通过 17 项仪器测试。[证书测试](../app/src/androidTest/java/dev/axiomcap/CertificateTest.kt) 覆盖无域名开关、Keystore 证书复用、ZIP 内容与只读检测。利用内存证书库验证了系统、用户、两处均有、同名不同证书与哈希冲突。
- 在 Android 12 使用系统文件选择器导出 `axiomcap-ca.zip` 与 `axiomcap-ca.crt`，逐字节核对公开证书。OpenSSL 的 `subject_hash_old` 与 ZIP 内的 `2a0e98f0.0` 一致。手动运行启动脚本后，系统证书从 129 张增至 130 张，面板显示已安装。移除临时挂载后恢复为 129 张。
- 在同一台 Android 12 模拟器上，选择独立的临时测试应用并开启 HTTPS 调试。客户端向本地测试地址依次使用 `api.service.test`、`images.other.test` 和 `api.service.test` 发起 TLS 握手，系统校验均成功。两张连接证书的 SAN 分别只包含对应域名，第三次连接复用了第一张证书。
- [Go 测试](../engine/certificate_test.go) 在本地 TLS 连接中验证上述两个域名的 HTTP 请求都能命中同一路径规则并收到 403，还覆盖了过期、无效服务器名称、应用归属不符与仅支持 HTTP/2 时的透传判断。通过 `go vet ./...` 和 `go test -race -count=2 ./...`。
- 在临时 Android 14 AOSP 模拟器上用早期单域名样本验证了相同挂载脚本的 Conscrypt APEX 分支。已运行的应用未看到迟挂载的证书，在应用运行环境启动前挂载后可见。装入同名旧证书会提示不符，同时存在两张时能匹配正确证书。重复执行未重复添加。
- 尚未通过真机的 Magisk 或 KernelSU 管理器验证安装、冷启动和卸载全流程。未验证外部服务的完整 HTTPS 往返，也不保证目标应用接受系统 CA。

## 抓包工作区改版验证

2026-12-15 在 macOS ARM64 主机上使用两个只读 Android 模拟器。

- Pixel 6（Android 12）与 Pixel 10（Android 17）只读模拟器各通过 14 个 Android 仪器测试。覆盖停止后继续筛选及保存、新建抓包，以及原有导入、回看、重放、断点编辑和导出遮盖测试。
- 在 Pixel 6 上另外使用独立 Probe 和本地服务端。阻断 `/ads` 后，Probe 收到本地 403，`/feed` 返回 200。
- Android Lint 无错误，有 5 条构建工具与依赖版本提示。
- 未在真机验证，未逐项模拟恢复时授权被撤销、应用被卸载或 VPN 建立失败。

## 复现外部客户端测试

在宿主机项目根目录运行 `python3 tools/origin.py`。服务仅监听 `127.0.0.1:8888`，可在终端核对实际到达的路径与次数。另开终端安装主应用与独立测试应用。

```sh
./gradlew :app:assembleDebug :netlab:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r netlab/build/outputs/apk/debug/netlab-debug.apk
```

1. 在 Android Emulator 上打开 NetLab，点「目标 → 验收 → 保存目标」。在 AxiomCap 中将本地 VPN 目标设为 NetLab（`dev.netlab`）。Android 17 及以上分别在 NetLab 的目标面板和 AxiomCap 的采集设置中授予局域网权限。
2. 开始抓包，在 NetLab 的「请求库」点 `/items?page=1`。检查服务端日志、NetLab 的「记录」和抓包记录三处的页码与状态码。
3. 打开第一页记录，选择独立重放，把页码改为 `page=2` 并确认发送。核对服务端新增的一条日志和工作区中的响应差异。NetLab 仍只收到第一页。
4. 在原记录详情添加请求断点。在 NetLab 再点一次 `/items?page=1`，等待时检查服务端没有新增日志。修改为 `page=2` 后放行，确认 NetLab 收到第二页。
5. 在 NetLab 发送一次 `/ads`，从请求详情点「⋮ → 阻断此请求 → 保存改写」，确认「规则 → 改写 → 我的改写」显示默认关闭的规则。手动启用后再次触发 `/ads` 和 `/feed`，前者收到本地 403，后者正常。停止后新建会话、删除原会话并重启应用，确认规则仍启用。再次抓包核对阻断结果。手动停用后确认两条请求均正常，再删除规则。
6. 测试结束后停止抓包。用 Ctrl+C 结束本地服务。

## 改版前的实测结果

| 场景 | 环境与结果 |
| --- | --- |
| A01 普通手机抓包 | Pixel 6 Android 12、Pixel 10 Android 17 均能按包名选择 Probe，在本地 VPN 记录到 HTTP 方法、路径、应用归属与 200 响应。Android 17 采用 16 KiB 内存页。未在真机验证 |
| A04、A13 重放与停止 | Android 17 停止 VPN 后从原记录另发第二页。服务端日志新增一条 GET /items?page=2，工作区显示 200 和正文差异。原记录仍为第一页 |
| A05 请求断点 | Android 12 上等待时服务端无新增请求。修改放行后只收到一次第二页，Probe 实际收到 pine 和 fir。终止未发送由 Go 测试覆盖 |
| A06 响应断点 | Android 12 本机实验中将列表改为 []，客户端显示 200 和空数组。Go 测试另核对了服务端调用次数、原始响应与交付版本 |
| A08 失效 | Go 测试覆盖客户端取消、超时、切换模式和拒绝旧令牌，断点按请求和响应分别处置 |
| A09、A10、A11 规则范围 | Android 12 的 Probe 在调试时 /ads 返回 403，/feed 返回 200。Go 测试覆盖路径匹配、停用、未知域名与阻断优先级 |
| A12 历史 | 两台模拟器均通过存档、内存删除、重开和重放测试。Go 测试检查超过 64 KiB 的正文仍完整转发，记录显式标为截断。系统文件选择器的外部导出未逐项实测 |
| A15 只读观察 | 两台模拟器已验证离线明文导入不产生等待项，完整请求可建立副本。未验证实时 eBPF |

## 改版前的自动化与剩余范围

- [引擎测试](../engine/engine_test.go) 包括 9 个顶层测试。已通过 `go mod verify`、`go vet ./...` 和 `go test -race -count=5 ./...`。并发验证使用独立 HTTP/1.1 请求。
- [Android 测试](../app/src/androidTest/java/dev/axiomcap/WorkflowTest.kt) 在两个模拟器上各执行 3 项。覆盖 Compose 实验入口、JNI 断点与存档重放、离线明文。两套构建及 Android Lint 均通过。
- 证书测试使用本地 TLS 客户端与服务端，验证 ClientHello 域名识别、握手、证书作用域及仅导出公开证书。未对外部应用的完整 HTTPS 调试链路、证书固定、IPv6、加密 DNS 或 UDP 压力进行设备验收。
- A02、A03、A07、A14 所需的真机 Root 旁路、eCapture 同条件对照、HTTP/2 多路断点和既有代理出口对照尚未覆盖。性能候选值没有作为验收结果。
