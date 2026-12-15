# 0.1 验收记录

2026-12-15 在 macOS ARM64 主机上使用两个只读 Android 模拟器。对应[设计验收场景](../.dev/03-acceptance.md)。以下结果限于所列样本。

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
4. 从 /ads 记录创建路径阻断规则，分别触发 /ads 和 /feed。切换到日常防护，再触发一次。
5. 停止抓包后打开第一页记录，选择独立重放并修改页码，确认发送。对照服务端新增的一条日志和工作区中的响应差异。
6. 测试结束后全部停止，用 Ctrl+C 结束本地服务。Probe 只访问模拟器宿主机地址 `10.0.2.2:8888`。

## 实测结果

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

## 自动化与剩余范围

- [引擎测试](../engine/engine_test.go) 包括 9 个顶层测试。已通过 `go mod verify`、`go vet ./...` 和 `go test -race -count=5 ./...`。并发验证使用独立 HTTP/1.1 请求。
- [Android 测试](../app/src/androidTest/java/dev/axiomcap/WorkflowTest.kt) 在两个模拟器上各执行 3 项。覆盖 Compose 实验入口、JNI 断点与存档重放、离线明文。两套构建及 Android Lint 均通过。
- 证书测试使用本地 TLS 客户端与服务端，验证 ClientHello 域名识别、握手、证书作用域及仅导出公开证书。未对外部应用的完整 HTTPS 调试链路、证书固定、IPv6、加密 DNS 或 UDP 压力进行设备验收。
- A02、A03、A07、A14 所需的 Root 旁路、eCapture 同条件对照、HTTP/2 多路断点和既有代理出口对照尚未覆盖。性能候选值没有作为验收结果。
