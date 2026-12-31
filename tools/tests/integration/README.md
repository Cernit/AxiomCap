# Android、Web 与 MCP 集成测试

[同样本输入](../../fixtures/core/analysis-tools.json) · [公开样例](../../../docs/design/remote-v1-tools.json) · [OpenAPI 3.1](../../../docs/design/remote-v1.yaml)

在仓库根目录执行。需要 Go、JDK 21、Android SDK、Node.js 22 以上、uv 和本机 Chromium 内核浏览器。仅第一节可不接手机。

## 核心、网页及契约

```sh
(cd remote && go vet ./... && go test -race -count=1 ./...)
(cd engine && go vet ./... && go test -race -count=1 ./...)
(cd tools/axiomcap-mcp && go vet ./... && go test -race -count=1 ./...)
node --test tools/tests/web/remote_web.test.mjs
uv run --with pyyaml --with jsonschema --with openapi-spec-validator python tools/tests/contract/check_contract.py
```

[检查器](../contract/check_contract.py)从 Android 和 Go 源码提取功能入口、插件扩展点与分析接口，和[手机、网页与 MCP 功能对照](../../../docs/features_CN.md)、[OpenAPI 3.1](../../../docs/design/remote-v1.yaml)及示例核对。还会检查双向 TLS 与配对接口的声明。

新增手机功能时，在功能对照表第一列的名称后加上对应的枚举标识，例如 `<!-- feature REMOTE -->`。每个标识只出现一次。接口名和插件扩展点用行内代码标注。

## 构建隔离包

选一台可用的 arm64 测试机，多个设备连接时先设置 `ANDROID_SERIAL`。下列命令只应用于新建的 `dev.axiomcap.integrationtest`、`dev.axiomcap.integrationtest.test`。如果已有同名包，应先确认其用途，避免覆盖或清理别人的数据。

```sh
adb devices -l
adb shell pm list packages integrationtest
mkdir -p build/tests/integration
(cd tools/axiomcap-mcp && go build -o ../../build/tests/integration/axiomcap-mcp .)
./gradlew -I tools/tests/integration/isolated.gradle -Paxiom.abis=arm64-v8a \
  :app:assembleDebug :app:assembleDebugAndroidTest
```

[构建脚本](isolated.gradle)仅为本次 Gradle 命令修改应用 ID。额外的[控制器](app/AnalysisDeviceTest.kt)、NetLab 描述和 gRPC-Web 样本仅进入隔离测试 APK。安装前用 SDK Build Tools 的 `aapt` 核实包名。下面假设 `aapt` 已在 PATH 中。

```sh
(
  set -e
  app=app/build/outputs/apk/debug/app-debug.apk
  tests=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
  aapt dump badging "$app" | grep "^package: name='dev\.axiomcap\.integrationtest' "
  aapt dump badging "$tests" | grep "^package: name='dev\.axiomcap\.integrationtest\.test' "
  adb install -t "$app"
  adb install -t "$tests"
)
```

## 手机、网页、MCP 联测

指定本机 Chromium 或 Edge 可执行文件。已为 Playwright 安装 Chromium 时可省略 `--browser`。多台设备也可向 Python 传 `--serial`。不使用用户浏览器配置。

```sh
uv run --with playwright python tools/tests/integration/verify_tools.py \
  --browser '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
uv run --with pyyaml --with jsonschema --with openapi-spec-validator \
  python tools/tests/contract/check_contract.py --live build/tests/integration/examples.json
```

[桌面脚本](verify_tools.py)经 ADB 启动测试进程。控制器只接受本次运行标识和递增序号，用 `run-as` 向测试包的私有缓存传递配对码，核对一次后供 Web 和 MCP 共用。手机仅对本机回环开启正常的 v1 接口。脚本使用 `adb forward --no-rebind`，结束时移除自己的转发，关闭共享并删除本次导入的会话和插件。不会打开 VPN、变更系统授权或调用普通包。

- 核对字节转换、脚本、规则、gRPC-Web、内置的「JSON 工具箱」「业务状态码」及测试包中的[会话报告示例](../../../examples/plugins/session-report)。用内置业务插件的内存副本更新版本和动作标题，随后回滚。每次重新启用都检查标签版本和动作引用。在手机解除配对后，检查 MCP 拒绝请求且网页心跳清空内容。检查 1280 和 390 像素宽的工具区。
- `build/tests/integration/instrument.log` 应为 `OK (1 test)`。`build/tests/integration/` 另含工具区截图和使用测试数据的 `examples.json`，不收录配对码或令牌。公开样例替换了动态 ID。`--live` 校验结构、具体内容及前后引用关系，允许标识值、脚本耗时及 Protobuf JSON 排版不同。

## 用 Codex 验证抓包中快照

在上面的隔离包和电脑程序准备好之后，安装 Codex CLI，通过临时配置启动 `axiomcap-mcp serve`。测试使用本机回环样本，并在同一个活动会话内读取分段响应、查询字段、执行分析、切换和恢复列表密度。可加 `--serial` 指定测试模拟器。

```sh
uv run --with playwright python tools/tests/integration/desktop.py --live-only
uv run --with pyyaml --with jsonschema --with openapi-spec-validator \
  python tools/tests/contract/check_contract.py --live-snapshot build/tests/integration/live-snapshot.json
```

`--live-snapshot` 检查该次运行的请求和返回值。去掉 `--live-only` 可以继续检查 Chromium 与 Codex 是否看到相同的归档记录、断开连接与撤销授权。独立的 Go 测试还覆盖了持续写入、内存淘汰、二进制大正文、正在传输的 SSE、失效游标和文件替换。

## Android 本机回归

保持测试机解锁。以下第一组走本机接口，后面几组操作实际界面。部分系统会阻止测试进程在后台重新打开 Activity。遇到此情况可在另一个终端运行相同的 `adb shell am start` 命令把隔离包带回前台，或拆开用例逐个运行。仅在核对包名后允许本次测试进程切换。

```sh
run_integration_test() {
  adb shell am instrument -w -e class "$1" \
    dev.axiomcap.integrationtest.test/androidx.test.runner.AndroidJUnitRunner
}
run_integration_test dev.axiomcap.CoreReadTest,dev.axiomcap.AnalysisToolsTest
adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER \
  -n dev.axiomcap.integrationtest/dev.axiomcap.MainActivity
run_integration_test 'dev.axiomcap.RemoteReadTest#sameNameCannotInheritAccessAfterRestart'
run_integration_test 'dev.axiomcap.RemoteReadTest#approveOnPhoneThenReadAfterClosingWorkspace,dev.axiomcap.RemoteReadTest#pairOnceForAnnotationsAndAutomaticDelete'
run_integration_test 'dev.axiomcap.ProtobufTest#importAndInspectBothSidesOfStream,dev.axiomcap.PluginTest#independentToolsAndDecoderSteps,dev.axiomcap.PluginTest#twoAnnotationsIndependentPanelsAndReport,dev.axiomcap.ScriptTest#nativeVmIsBoundedAndIsolated'
```

检查每组 instrumentation 末尾的 `OK` 和例数，依次为 11、1、2、4。最后卸载本轮创建的两个包，按需重建普通 Debug 产物。

```sh
adb uninstall dev.axiomcap.integrationtest.test
adb uninstall dev.axiomcap.integrationtest
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest
```
