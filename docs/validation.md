# 0.1 验收记录

以下结果限于所列样本，对应[设计验收场景](../.dev/03-acceptance.md)。

## 请求预览、采集设置与长列表

2026-12-16，在 Pixel 6（Android 12）和 Pixel 10（Android 17）只读模拟器上各通过 19 项仪器测试。

- [工作区测试](../app/src/androidTest/java/dev/axiomcap/WorkspaceTest.kt) 从 500 条记录中按域名筛出 250 条，滚动到第 111 条，切换到「请求」后前后浏览，验证相邻记录遵循过滤顺序并保留页签。点预览外侧、点关闭按钮和系统返回键均可退出。关闭后核对筛选条件和列表位置。另覆盖目标选择立即持久化、停止后保存及「新抓包」返回首页。
- [证书测试](../app/src/androidTest/java/dev/axiomcap/CertificateTest.kt) 验证有效期与不同证书库匹配结果，检查面板只读检测、已移除的开关和全部应用模式透传。本轮未在真机安装证书，也未验证外部应用的 HTTPS 往返。
- [引擎测试](../engine/engine_test.go) 在满 500 条时修改一条、新增一条。增量快照只返回这两条摘要和保留记录的 ID 顺序。另验证淘汰、停止中断、会话删除。通过 `go vet ./...` 和 `go test -race -count=2 ./...`。
- 在 Pixel 6 模拟器用含三个应用的 500 条合成 HTTP 记录，对改动前后的调试包各做三轮滑动。每轮预热后连续上滑八次，`dumpsys gfxinfo` 报告的第 95 百分位帧耗时分别在 14–20 ms 和 14–19 ms 之间。结果有波动，仅覆盖静态会话，未测量真机持续抓包时的帧率。

## 按应用调试 HTTPS 与证书安装检测（旧版手动开关）

2026-12-16 在 macOS ARM64 主机上验证了[抓包证书配置](../README.md#安装抓包证书)。

- Pixel 6（Android 12）和 Pixel 10（Android 17）只读模拟器各通过 17 项仪器测试。[证书测试](../app/src/androidTest/java/dev/axiomcap/CertificateTest.kt) 覆盖无域名开关、调试和防护范围隔离、Keystore 证书复用、ZIP 内容与只读检测。利用内存证书库验证了系统、用户、两处均有、同名不同证书与哈希冲突。
- 在 Android 12 使用系统文件选择器导出 `axiomcap-ca.zip` 与 `axiomcap-ca.crt`，逐字节核对公开证书。OpenSSL 的 `subject_hash_old` 与 ZIP 内的 `2a0e98f0.0` 一致。手动运行启动脚本后，系统证书从 129 张增至 130 张，面板显示已安装。移除临时挂载后恢复为 129 张。
- 在同一台 Android 12 模拟器上，选择独立的临时测试应用并开启 HTTPS 调试。客户端向本地测试地址依次使用 `api.service.test`、`images.other.test` 和 `api.service.test` 发起 TLS 握手，系统校验均成功。两张连接证书的 SAN 分别只包含对应域名，第三次连接复用了第一张证书。
- [Go 测试](../engine/certificate_test.go) 在本地 TLS 连接中验证上述两个域名的 HTTP 请求都能命中同一路径规则并收到 403，还覆盖了过期、无效服务器名称、应用归属不符与仅支持 HTTP/2 时的透传判断。通过 `go vet ./...` 和 `go test -race -count=2 ./...`。
- 在临时 Android 14 AOSP 模拟器上用早期单域名样本验证了相同挂载脚本的 Conscrypt APEX 分支。已运行的应用未看到迟挂载的证书，在应用运行环境启动前挂载后可见。装入同名旧证书会提示不符，同时存在两张时能匹配正确证书。重复执行未重复添加。
- 尚未通过真机的 Magisk 或 KernelSU 管理器验证安装、冷启动和卸载全流程。未验证外部服务的完整 HTTPS 往返，也不保证目标应用接受系统 CA。

## 抓包工作区改版验证

2026-12-15 在 macOS ARM64 主机上使用两个只读 Android 模拟器。

- Pixel 6（Android 12）与 Pixel 10（Android 17）只读模拟器各通过 14 个 Android 仪器测试。覆盖停止后继续筛选及保存、新建抓包、防护二级页、两套规则和应用范围隔离，以及原有导入、回看、重放、断点编辑和导出遮盖测试。
- 在 Pixel 6 上另外使用独立 Probe 和本地服务端。仅本次抓包阻断 `/ads` 后，Probe 收到本地 403，`/feed` 返回 200。随后停止抓包，从记录创建副本，手动移除路径条件，保存为停用规则，随后在防护页启用测试应用的 IP 阻断。防护拦下连接，开始抓包后两个路径均返回 200。停止时保留 HTTP 列表的两条记录，防护恢复，下一次连接再次被阻断。两条防护命中与两次抓包会话分开显示。
- Go 测试向防护队列写入 620 条事件，验证队列只返回最近 500 条，原抓包记录未被移出，独立重放仍归抓包。Android Lint 无错误，有 5 条构建工具与依赖版本提示。
- 未在真机验证，未逐项模拟恢复时授权被撤销、应用被卸载或 VPN 建立失败。

## 复现外部客户端测试

在宿主机项目根目录运行 `python3 tools/origin.py`。服务仅监听 `127.0.0.1:8888`，可在终端核对实际到达的路径与次数。另开终端安装主应用与独立测试应用。

```sh
./gradlew :app:assembleDebug :probe:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r probe/build/outputs/apk/debug/probe-debug.apk
```

1. 使用 Android Emulator，在 AxiomCap 中将 VPN 目标设为 Axiom Probe。Android 17 环境中，给 Probe 和 AxiomCap 分别授予局域网权限。AxiomCap 的授权入口在采集设置中。
2. 开始抓包，在 Probe 里点 GET /items。检查服务端、Probe、抓包记录三处的页码与状态码。
3. 在记录详情添加请求断点。再触发一次请求。等待时检查服务端日志，修改为 `page=2` 后放行，再检查实际收到的结果。
4. 从 /ads 记录右上角的更多菜单创建本次拦截，分别触发 /ads 和 /feed。停止抓包后新建会话，再触发一次，确认临时规则已失效。
5. 停止抓包后打开第一页记录，选择独立重放并修改页码，确认发送。对照服务端新增的一条日志和工作区中的响应差异。
6. 测试结束后停止抓包。如果开启了日常防护，在防护页单独关闭。用 Ctrl+C 结束本地服务。Probe 只访问模拟器宿主机地址 `10.0.2.2:8888`。

## 改版前的实测结果

| 场景 | 环境与结果 |
| --- | --- |
| A01 普通手机抓包 | Pixel 6 Android 12、Pixel 10 Android 17 均能按包名选择 Probe，在本地 VPN 记录到 HTTP 方法、路径、应用归属与 200 响应。Android 17 采用 16 KiB 内存页。未在真机验证 |
| A04、A13 重放与停止 | Android 17 停止 VPN 后从原记录另发第二页。服务端日志新增一条 GET /items?page=2，工作区显示 200 和正文差异。原记录仍为第一页 |
| A05 请求断点 | Android 12 上等待时服务端无新增请求。修改放行后只收到一次第二页，Probe 实际收到 pine 和 fir。终止未发送由 Go 测试覆盖 |
| A06 响应断点 | Android 12 本机实验中将列表改为 []，客户端显示 200 和空数组。Go 测试另核对了服务端调用次数、原始响应与交付版本 |
| A08 失效 | Go 测试覆盖客户端取消、超时、切换模式和拒绝旧令牌，断点按请求和响应分别处置 |
| A09、A10、A11 规则范围 | Android 12 的 Probe 在调试时 /ads 返回 403，/feed 返回 200。切到日常防护后两条请求都返回 200。Go 测试覆盖域名规则跨模式、停用恢复、未知域名、优先级与防护不留正文 |
| A12 历史 | 两台模拟器均通过存档、内存删除、重开和重放测试。Go 测试检查超过 64 KiB 的正文仍完整转发，记录显式标为截断。系统文件选择器的外部导出未逐项实测 |
| A15 只读观察 | 两台模拟器已验证离线明文导入不产生等待项，完整请求可建立副本。未验证实时 eBPF |

## 改版前的自动化与剩余范围

- [引擎测试](../engine/engine_test.go) 包括 9 个顶层测试。已通过 `go mod verify`、`go vet ./...` 和 `go test -race -count=5 ./...`。并发验证使用独立 HTTP/1.1 请求。
- [Android 测试](../app/src/androidTest/java/dev/axiomcap/WorkflowTest.kt) 在两个模拟器上各执行 3 项。覆盖 Compose 实验入口、JNI 断点与存档重放、离线明文。两套构建及 Android Lint 均通过。
- 证书测试使用本地 TLS 客户端与服务端，验证 ClientHello 域名识别、握手、证书作用域及仅导出公开证书。未对外部应用的完整 HTTPS 调试链路、证书固定、IPv6、加密 DNS 或 UDP 压力进行设备验收。
- A02、A03、A07、A14 所需的 Root 旁路、eCapture 同条件对照、HTTP/2 多路断点和既有代理出口对照尚未覆盖。性能候选值没有作为验收结果。
