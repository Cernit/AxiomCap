# Building, Testing, and Releasing

[Home](../README.md) · [中文](build_CN.md) · [Docs Index](README.md) · [Android Build Config](../app/build.gradle.kts) · [CI](../.github/workflows/ci.yml) · [Release Workflow](../.github/workflows/release.yml)

If you only want to use AxiomCap on your phone, simply [download the APK](https://github.com/Cernit/AxiomCap/releases). All commands below run from the repository root. Building the APK requires macOS or Linux (native build scripts use Bash). To build only the desktop client, skip to [Desktop Binary](#desktop-binary).

## Prerequisites

Match the toolchain versions used in the release workflow, using the bundled Gradle Wrapper:

| Tool | Version / Setup |
| --- | --- |
| JDK | 21 (as used in CI); set `JAVA_HOME` |
| Go | `1.26.3` declared in [go.mod](../engine/go.mod); ensure `go` is on `PATH` |
| Android SDK | Point `ANDROID_HOME` to the SDK root with Command-line Tools installed (add Platform-Tools for ADB) |
| SDK Components | Platform `37`, Build Tools `36.1.0`, NDK `28.2.13676358`, CMake `3.31.6` |

Install missing SDK components via SDK Manager or in a terminal where `sdkmanager` is available:

```sh
sdkmanager --sdk_root="$ANDROID_HOME" --install \
  "platforms;android-37.0" "build-tools;36.1.0" \
  "ndk;28.2.13676358" "cmake;3.31.6" "platform-tools"
```

If `ANDROID_NDK_HOME` is also set, make sure it points to the same NDK. The first build downloads Gradle, Android, and Go dependencies.

## Build a Debug APK

```sh
./gradlew :app:assembleDebug -Paxiom.abis=arm64-v8a
```

Output is written to `app/build/outputs/apk/debug/app-debug.apk`. For `x86_64` emulators, pass `-Paxiom.abis=x86_64` (omitting the property builds both `arm64-v8a` and `x86_64`). Gradle compiles the native Go engine, Zygisk module, built-in plugins, offline practice samples, and desktop binaries for all supported platforms.

Before installing on a device, verify the target with `adb devices` (when multiple devices are connected, target one via `adb -s <serial> install -r …`):

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug and release APKs share the application ID `dev.axiomcap` and cannot overwrite each other when signed with different keys—use a dedicated emulator or [export sessions](sessions.md#import-and-export) before uninstalling (uninstalling deletes local app data).

Open **Analysis → Practice** to confirm the Store practice session loads with 6 sites, 20 endpoints, and 32 records. To test live requests, also build [NetLab](../netlab/README.md) alongside its local echo server.

## Desktop Binary

Building just the CLI, Web Workspace, and MCP server for your host OS requires only Go (no Android SDK needed). On macOS or Linux:

```sh
mkdir -p build
(cd tools/axiomcap-mcp && go build -o ../../build/axiomcap-mcp .)
./build/axiomcap-mcp --help
```

Run `./gradlew :app:bundleDesktop` to generate the [platform ZIPs](remote.md#downloading-the-desktop-binary-from-your-phone), Skill files, and manifest in `app/build/generated/desktopAssets/ai/`. Gradle builds the Linux executables with `CGO_ENABLED=0` so they run without glibc. Desktop versioning comes from [VERSION](../tools/axiomcap-mcp/VERSION), independent of the APK version. See [First-Time Pairing](remote.md#first-time-pairing) for usage.

## Local Checks

[CI](../.github/workflows/ci.yml) runs on PR creation, reopen, and updates; the release workflow runs the same checks.

**Android** lint and JVM unit tests require no connected device (the `-x` exclusions are for check speed only—use the full command above to build APKs). GitHub Actions retains `android-reports` for 7 days.

```sh
./gradlew --no-daemon --continue --max-workers=2 \
  :app:lintDebug :app:testDebugUnitTest \
  :netlab:lintDebug :netlab:testDebugUnitTest \
  -x :app:buildEngine -x :app:buildZygisk -x :app:bundleDesktop
```

**Go** checks dependency tidiness, `vet`, and race tests across all three modules (race detection requires a cgo-capable toolchain):

```sh
(
  for module in engine remote tools/axiomcap-mcp; do
    (cd "$module" && go mod tidy -diff && go vet ./... && go test -race -count=1 ./...) || exit 1
  done
)
```

**Web, echo server, and API contract** checks require Node.js (CI uses Node 24), Python 3, and `uv`:

```sh
node --test tools/tests/web/remote_web.test.mjs
python3 -m unittest discover -s tools/tests/device
uv run netlab/test_echo.py
uv run --with pyyaml --with jsonschema --with openapi-spec-validator python tools/tests/contract/check_contract.py
```

Whenever adding or updating dependencies, update [OpenSourceCatalog.kt](../app/src/main/java/dev/axiomcap/OpenSourceCatalog.kt) and the license texts in [notices/](../app/src/main/assets/notices/).

## Packet Recording Benchmarks

Run from the repository root (uses synthetic in-memory data and a virtual network stack; if `tcpdump` is installed on the host, exported PCAPNG files are independently verified too):

```sh
cd engine
go test ./...
go test -race ./internal/packets
go test -run '^$' -bench 'Benchmark(Payload)?Tap$' -benchmem ./internal/packets
go test -run '^$' -bench BenchmarkPayloadIndex -benchmem ./internal/packets
```

Tap micro-benchmarks measure buffer enqueueing only. `BenchmarkPayloadIndex` uses 100,000 synthetic flows to measure publishing an index and opening a single flow.

## Publishing to GitHub Releases

Maintainers only. **Pushing a matching version tag triggers the release workflow.**

1. Verify the target commit, version number, and repository. Ensure GitHub Environment `release` defines `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD` (never commit keystores or passwords).
2. Pick the tag: `vX.Y.Z` for stable releases, or `vX.Y.Z-alpha.N`, `vX.Y.Z-beta.N`, `vX.Y.Z-rc.N` for pre-releases. Use non-zero-padded integers: major `0–209`, minor/patch `0–99`, pre-release sequence `0–299`.
3. Create and push an annotated tag on the target commit (replace `v0.1.0` with the actual version):

```sh
git tag -a v0.1.0 -m "AxiomCap v0.1.0"
git push origin v0.1.0
```

The workflow re-runs CI on the tagged commit, checks tag target and signing secrets, and builds a signed `arm64-v8a` APK (bundling the 64-bit Zygisk module and desktop binaries). Gradle strips the leading `v` for `versionName` and computes a monotonic `versionCode` without modifying source files.

After signing, 16 KiB page-alignment, version, and contents verification pass, the workflow creates the GitHub Release with auto-generated notes. Verify the release type, `AxiomCap-<tag>-arm64-v8a.apk`, and `SHA256SUMS.txt` (desktop binaries ship inside the APK). Re-running the workflow preserves an existing Release.
