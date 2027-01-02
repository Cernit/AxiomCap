# 构建、测试与发布

[首页](../README_CN.md) · [English](build.md) · [文档目录](README_CN.md) · [Android 构建配置](../app/build.gradle.kts) · [CI](../.github/workflows/ci.yml) · [Release](../.github/workflows/release.yml)

只在手机上使用时，直接[下载 APK](https://github.com/Cernit/AxiomCap/releases)。以下命令从仓库根目录运行。构建 APK 需要 macOS 或 Linux，原生构建脚本使用 Bash。仅构建电脑端可跳到[电脑程序](#电脑程序)。

## 准备环境

按发布工作流的版本准备工具，使用仓库自带的 Gradle Wrapper。

| 工具 | 版本或位置 |
| --- | --- |
| JDK | CI 使用 21，设置 `JAVA_HOME` |
| Go | [go.mod](../engine/go.mod) 声明 1.26.3，确保 `go` 在 `PATH` 中 |
| Android SDK | 设置 `ANDROID_HOME` 指向 SDK 根目录，安装 Command-line Tools。使用 ADB 时还需要 Platform-Tools |
| SDK 组件 | Platform 37、Build Tools 36.1.0、NDK 28.2.13676358、CMake 3.31.6 |

如果组件尚未安装，使用 SDK Manager，或在 `sdkmanager` 可用的终端执行以下命令。

```sh
sdkmanager --sdk_root="$ANDROID_HOME" --install \
  "platforms;android-37.0" "build-tools;36.1.0" \
  "ndk;28.2.13676358" "cmake;3.31.6" "platform-tools"
```

若另设了 `ANDROID_NDK_HOME`，请确认它指向同一个 NDK。首次构建需要下载 Gradle、Android 和 Go 依赖。

## 构建调试包

```sh
./gradlew :app:assembleDebug -Paxiom.abis=arm64-v8a
```

输出为 `app/build/outputs/apk/debug/app-debug.apk`。x86_64 模拟器改用 `-Paxiom.abis=x86_64`。省略该参数时同时构建 arm64-v8a 与 x86_64。Gradle 会构建原生引擎、Zygisk 模块、插件、离线样例及各平台的电脑程序。

在测试设备上安装前，用 `adb devices` 确认目标。多台设备同时连接时，使用 `adb -s 设备序列号 install -r …` 指定目标。

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

调试包和正式包共用应用 ID `dev.axiomcap`。签名不一致时无法覆盖安装，建议使用独立模拟器。卸载会清除本机数据，如需保留会话，请提前[导出](sessions_CN.md#导入与导出)。

打开「分析 → 练习」，确认能看到商城的 6 个站点、20 个接口和 32 条记录。要验证真实网络请求，再构建 [NetLab](../netlab/README.md)，配合本地回显服务测试。

## 电脑程序

只构建当前平台的 CLI、网页和 MCP 服务时，使用 Go 即可，无需 Android SDK。以下以 macOS 或 Linux 为例。

```sh
mkdir -p build
(cd tools/axiomcap-mcp && go build -o ../../build/axiomcap-mcp .)
./build/axiomcap-mcp --help
```

运行 `./gradlew :app:bundleDesktop`，在 `app/build/generated/desktopAssets/ai/` 生成 APK 使用的[各平台 ZIP](remote_CN.md#从手机下载电脑程序)、Skill 和校验清单。Gradle 使用 `CGO_ENABLED=0` 构建 Linux 程序，运行时无需 glibc。电脑程序的版本来自 [VERSION](../tools/axiomcap-mcp/VERSION)，与 APK 版本独立。使用步骤见[首次配对](remote_CN.md#首次配对)。

## 本地检查

[CI](../.github/workflows/ci.yml) 在 PR 新建、重新打开或更新时运行。发布工作流也会调用同一套检查。

**Android** 的 Lint 与 JVM 测试无需连接设备。以下跳过项仅适用于检查，生成 APK 时请使用上方完整构建命令。Actions 的 `android-reports` 保存报告 7 天。

```sh
./gradlew --no-daemon --continue --max-workers=2 \
  :app:lintDebug :app:testDebugUnitTest \
  :netlab:lintDebug :netlab:testDebugUnitTest \
  -x :app:buildEngine -x :app:buildZygisk -x :app:bundleDesktop
```

**Go** 的三个模块分别检查依赖、静态分析和竞态。竞态检测需要支持 cgo 的编译环境。

```sh
(
  for module in engine remote tools/axiomcap-mcp; do
    (cd "$module" && go mod tidy -diff && go vet ./... && go test -race -count=1 ./...) || exit 1
  done
)
```

**网页、回显服务与接口契约**使用 Node.js、Python 3 和 uv。CI 使用 Node.js 24。

```sh
node --test tools/tests/web/remote_web.test.mjs
python3 -m unittest discover -s tools/tests/device
uv run netlab/test_echo.py
uv run --with pyyaml --with jsonschema --with openapi-spec-validator python tools/tests/contract/check_contract.py
```

新增或更新依赖时，请同步核对[项目署名和用途](../app/src/main/java/dev/axiomcap/OpenSourceCatalog.kt)与[许可原文](../app/src/main/assets/notices/)。

## 数据包录制基准测试

在仓库根目录运行以下命令。测试采用本机合成数据和虚拟网络栈，主机安装了 tcpdump 时还会独立读取导出文件。

```sh
cd engine
go test ./...
go test -race ./internal/packets
go test -run '^$' -bench 'Benchmark(Payload)?Tap$' -benchmem ./internal/packets
go test -run '^$' -bench BenchmarkPayloadIndex -benchmem ./internal/packets
```

Tap 微基准只测缓冲入队。PayloadIndex 使用 10 万条合成连接，分别测量发布索引和打开单个连接的成本。

## 发布到 GitHub Releases

仅维护者发布新版本时需要以下步骤。**推送匹配的版本标签会启动发布工作流。**

1. 核对待发布提交、版本号和目标仓库。确认 GitHub Environment `release` 已配置 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 和 `ANDROID_KEY_PASSWORD`。密钥库和密码不要提交到仓库。
2. 选择新的版本标签。正式版用 `vX.Y.Z`，预发布版可用 `vX.Y.Z-alpha.N`、`vX.Y.Z-beta.N` 或 `vX.Y.Z-rc.N`。各段用无前导零的整数。主版本为 0–209，次版本和补丁版本为 0–99，预发布序号为 0–299。
3. 在待发布提交上创建并推送标签。以下以 `v0.1.0` 为例，执行前替换为实际版本。

```sh
git tag -a v0.1.0 -m "AxiomCap v0.1.0"
git push origin v0.1.0
```

工作流对标签对应的提交重跑 CI，核对标签指向和签名配置，构建只含 arm64-v8a 的签名 APK（含 64 位 Zygisk 模块与内置桌面端）。Gradle 去掉标签的 `v` 前缀作为 `versionName`，并按版本和预发布阶段推导 `versionCode`，无需修改源码。

签名、16 KiB 对齐、版本和包内容检查通过后，工作流创建 Release 并自动生成更新说明。请核对发布类型、`AxiomCap-<tag>-arm64-v8a.apk` 和 `SHA256SUMS.txt`。电脑程序随 APK 分发。工作流重跑时会保留已有 Release。
