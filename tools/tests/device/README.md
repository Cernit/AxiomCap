# Android 抓包与远程连接设备测试

[NetLab](../../../netlab/README.md) · [远程连接](../../../docs/remote_CN.md)

使用专用测试设备和可信 Wi-Fi。电脑准备 JDK 21、Android SDK、Go、uv 和 Python 3.9 以上版本。网页回归测试另用 Node.js 22 以上版本。在仓库根目录执行。只对测试设备操作，先确认没有活动 VPN 或其他测试任务。推荐用 USB 做 ADB 控制，业务请求始终走 Wi-Fi。测放电时需另记供电和无线调试状态。

## 隔离构建

仅以下 Gradle 命令加载 [isolated.gradle](isolated.gradle)。它将两个应用的包名改为 `dev.axiomcap.devicetest` 和 `dev.netlab.devicetest`，把本目录的 Kotlin 用例加入测试 APK，并为隔离 NetLab 的 Debug 包加入[发送服务](sender/TrafficService.kt)。常规构建不加载这些用例或服务。不要覆盖同名的既有安装。检查输出，若已有 `.devicetest` 包，先确认它们属于自己的本轮实验。下面的示例适用于 arm64。

```sh
export ANDROID_SERIAL='测试设备序列号'
adb shell pm list packages devicetest
adb shell dumpsys vpn_management
mkdir -p build/tests/device
(cd tools/axiomcap-mcp && go build -o ../../build/tests/device/axiomcap-mcp .)
./gradlew -I tools/tests/device/isolated.gradle -Paxiom.abis=arm64-v8a \
  :app:assembleDebug :app:assembleDebugAndroidTest :netlab:assembleDebug :netlab:assembleDebugAndroidTest \
  -x :app:buildZygisk -x :netlab:buildAndroidTestNative
for module in app netlab; do
  adb install -t "$module/build/outputs/apk/debug/$module-debug.apk"
  adb install -t "$module/build/outputs/apk/androidTest/debug/$module-debug-androidTest.apk"
done
```

给隔离包开启通知和 VPN 授权。Android 17 及以上还需给两应用开放局域网权限。下列命令仅用于一次性测试包，按设备版本执行。未覆盖手工授权对话框。

```sh
adb shell cmd appops set dev.axiomcap.devicetest ACTIVATE_VPN allow
if [ "$(adb shell getprop ro.build.version.sdk)" -ge 33 ]; then
  adb shell pm grant dev.axiomcap.devicetest android.permission.POST_NOTIFICATIONS
  adb shell pm grant dev.netlab.devicetest android.permission.POST_NOTIFICATIONS
fi
if [ "$(adb shell getprop ro.build.version.sdk)" -ge 37 ]; then
  adb shell pm grant dev.axiomcap.devicetest android.permission.ACCESS_LOCAL_NETWORK
  adb shell pm grant dev.netlab.devicetest android.permission.ACCESS_LOCAL_NETWORK
fi
```

## 负载与变更

另开终端运行回显服务，将 `192.168.1.8` 换为电脑在同一可信网络上的私有 IPv4。单台模拟器可在默认数据网络下使用 `uv run netlab/echo.py --local-only` 和 `--host 10.0.2.2`。部分虚拟 Wi-Fi 无法访问这个宿主机别名，请按[双模拟器局域网复验](#可选的双模拟器局域网复验)转发回显。

```sh
uv run netlab/echo.py --lan 192.168.1.8 > build/tests/device/echo.log
```

每轮前先唤醒并解锁设备。脚本通过系统启动隔离应用，指定 VPN 只抓隔离 NetLab。退出工作区后，脚本核对电脑连接程序与手机上的六位码，配对一次供网页和 MCP 共用。指令经 ADB 写入隔离包的私有缓存。实际监听器未增加测试接口，配对码与私钥不写入结果。每轮结束后等待停采和录制收尾。各轮独立启动进程，保留本轮的关闭存档供后续历史查询。

```sh
run_device_test() {
  python3 tools/tests/device/run.py --serial "$ANDROID_SERIAL" --host 192.168.1.8 --log build/tests/device/echo.log "$@"
}
run_device_test --mode off --sleep
run_device_test --mode standby --sleep
run_device_test --mode headless --sleep --count 25 --interval 140
run_device_test --mode headless --packets --count 25 --interval 140
run_device_test --mode live --sleep
run_device_test --mode history --history '首轮输出的24位session' --sleep
run_device_test --mode slow --sleep
run_device_test --mode mutate --count 1
run_device_test --mode live --lan --count 60
run_device_test --mode off --sleep --count 1200
run_device_test --mode live --sleep --count 1200
```

`--packets` 只配合 `--mode headless` 使用，可以加 `--sleep` 复验熄屏启动。脚本先核对手机保存的目标为隔离 NetLab，再通过 MCP 预检并开启本次原始包录制。它检查暂停、打点、继续、停采和下次预检，用手机归档核对实时包数、连接数和本机漏记数，并验证 `sessions_list` 最终计数完全一致。实时计数来自最近一次写入，可能小于最终归档计数。

PME110 会冻结后台发送进程。使用 `--foreground-sender` 时，隔离 NetLab 在亮屏时启动前台传输，系统确认服务已在前台后才熄屏、开始采样和发请求，结束时停止服务。仅对本轮新装的隔离 NetLab 检查 `adb shell cmd appops get dev.netlab.devicetest RUN_ANY_IN_BACKGROUND`。若为 `ignore`，记录原值，用 `adb shell cmd appops set dev.netlab.devicetest RUN_ANY_IN_BACKGROUND allow` 允许测试发送，结束时恢复 `ignore`。不改采集端设置。常规后台发送仍可用来复现冻结。

真机长测每轮开始前重新唤醒并解锁。下面的历史组使用同一台手机上前一轮已通过核验的存档，替换为对应的结果文件。两端分别用三组筛选逐页比对原存档的记录 ID 和顺序，每组至少完整翻到末尾一次。后续新一轮翻页也从头核对。计时不足、版本变化、缺页或顺序不同均不能通过。

```sh
run_usb_device_test() {
  run_device_test --sleep --power usb --foreground-sender --lan "$@"
}
run_usb_device_test --mode off
run_usb_device_test --mode live
run_usb_device_test --mode standby
run_usb_device_test --mode off --count 5000 --interval 100
run_usb_device_test --mode history --history-file build/tests/device/替换为批次号.json
run_usb_device_test --mode slow
run_usb_device_test --mode off --count 1200
run_usb_device_test --mode live --count 1200
```

`--sleep` 要求每个采样点都熄屏。通过 `lockedSamples`、`idleSamples`、`uptime`、`maxSampleGap` 及系统最后一次唤醒和熄屏时间复核实际环境。锁屏、深度 Doze 和 CPU 暂停调度分开判断。供电类型按电池广播的 `EXTRA_PLUGGED` 核对，USB 为 2，断电为 0。`--power unplugged` 同时要求没有充电样本。仅在实际拔线且未使用无线供电时测放电，不能用 `dumpsys battery unplug` 或 USB 充电时的读数推算耗电。

- 默认 600 次，每秒一条。用 `--count` 和 `--interval`（毫秒）固定流量，单轮最多 25 分钟，给配对和收尾留时间。每轮按序号发起，若前一条延迟，后续按原定时刻追赶。`maxLag` 显示最迟偏离计划的毫秒数。每轮开始前重新唤醒手机。省略 `--sleep` 就不主动熄屏。
- `off` 关闭远程，`standby` 仅开待命。`live` 用 Web 同源 HTTP 请求和实际 MCP stdio 同时查工作集。默认由 ADB 把同号端口转发到电脑，`--lan` 使用双向 TLS 和电脑连接程序。不会将记录发给模型。
- `headless` 在手机工作区退出后，用实际 MCP stdio 搜索 NetLab、预检、启动、暂停、打点、继续、读取和停止。手机事先把测试包保存为唯一目标。MCP 核对配置、预检和实际范围一致，再核对配置版本、网页回执、发送记录和存档。使用 `--sleep` 且未指定 `--foreground-sender` 时，在远程启动前先熄屏。`stop` 是电脑从发出停止命令到收到终态的毫秒数，`seal` 留空。和其他模式一样，下一轮前要先唤醒并解锁测试机。
- `history` 交替查询已关闭的同一份存档，每端独立轮换上游 200、交付 200 和无异常，分别续页。使用较大的完整成功样本。至少要运行到三组都翻过页。`slow` 额外每两秒断开一次未传完的连接，直到停采。两种模式都在 TLS 握手前等待。
- `mutate` 仅用 ADB 回环，网页和 MCP 使用同一个操作 ID 并发放行同一请求，验证只执行一次且两端回执相同。随后网页重放一次，只收响应头就断开。用相同操作 ID 从 MCP 和网页取回同一条子记录。只对无副作用的回显 GET 使用。
- 结果保存在 `build/tests/device/<run>.json`。用 `python3 tools/tests/device/verify.py build/tests/device/<run>.json` 离线重新核对。任一发送失败、漏记、同数替换、重复 ID、重复发送、额外行、录制未关闭、队列拒收、错误淘汰或回执不一致均视为失败。列表查询遇到明确的 `device_unavailable` 时继续按原间隔读取同一页，以维持后续负载，记录 `interruptions`，该轮仍判失败。变更不会自动重交。其他查询失败时只要设备仍可读，先保存发送、收件及录制结果，并标记 `clientFailure`。用 `python3 -m unittest discover -s tools/tests/device` 验证检查器。

## 待命与链路失效

先检查电脑与真机的 HTTPS 通路。手机亮屏解锁时执行下列命令。用例在手机界面开启局域网，通过电脑连接程序发起配对，核对两端的六位码后点击「拒绝」。电脑应收到拒绝结果，手机不会信任这台电脑。离线网页测试另检查身份变化清理、过时响应和断线后只查原操作 ID。

```sh
python3 tools/tests/device/reject.py --serial "$ANDROID_SERIAL"
node --test tools/tests/web/remote_web.test.mjs
```

单独执行完整待命测试。

```sh
RUNNER=dev.axiomcap.devicetest.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e lifetime true -e class dev.axiomcap.LifetimeTest#realDeadline "$RUNNER"
adb shell run-as dev.axiomcap.devicetest cat cache/lifetime
```

连接 Wi-Fi 后运行。用例退出工作区并熄屏，按实际时间验证十分钟后启动、停止并等待十分钟、再次启动。超过半小时后确认原监听与抓包仍在运行。手动关闭远程不会中断采集。重新开启后原电脑依然可用，旧游标失效。若无线 ADB 中断，重连后检查手机日志和通知。结合系统休眠记录判断是否连续熄屏。插桩可能影响进程优先级，不能外推厂商的后台回收行为。

强制 Doze 会影响整台设备。只在专用测试机上、确定没有其他测试占用且 `adb shell cmd deviceidle get force` 原值为 `false` 时，等日志出现 `closed running=off` 后在另一终端执行 `adb shell cmd deviceidle force-idle deep`。不论成败，结束后都要执行 `adb shell cmd deviceidle unforce` 并确认 `get force` 回到 `false`。在重新亮屏前检查 `adb shell dumpsys power` 的最近唤醒和熄屏时间。强制进入系统空闲状态与真实断电休眠分开记录。

电池豁免归属单独使用 `adb shell am instrument -w -e isolatedDevice true -e standbyPower isolated -e class dev.axiomcap.StandbyPowerTest "$RUNNER"`。先确认 `adb shell cmd deviceidle whitelist` 没有本轮隔离包的豁免，结束后再次核对。用例通过测试 shell 执行与 Root 开关相同的系统命令，验证新增和撤销、已有豁免不被接管。它不调用 `su`，不能验证真实 Root 授权或保活效果。

复验有电池豁免的待命行为时，先确认隔离包原本没有豁免。在第二轮开始前执行 `adb shell cmd deviceidle whitelist +dev.axiomcap.devicetest`，重复相同的 30 分钟用例，核对各检查点的 `exempt=true`。结束或中断后执行 `adb shell cmd deviceidle whitelist -dev.axiomcap.devicetest`，只清理本轮添加的豁免。

仅有无线 ADB 时，可以改用下列方式在手机本地运行一次，避免熄屏时电脑侧的连接中断影响结果。先确认没有另一轮插桩。重连后读取同一份日志。系统休眠可能推迟插桩的执行，启动第二次采集后还需等满 10 分钟。看到 `cleaned` 表示用例已结束清理，还要核对插桩结果和每个检查点。

```sh
adb shell 'nohup am instrument -w -e lifetime true -e class dev.axiomcap.LifetimeTest#realDeadline dev.axiomcap.devicetest.test/androidx.test.runner.AndroidJUnitRunner >/data/local/tmp/axiomcap-device-test-life.log 2>&1 </dev/null &'
# 重连后
adb shell run-as dev.axiomcap.devicetest cat cache/lifetime
adb shell cat /data/local/tmp/axiomcap-device-test-life.log
# 取回结果后删除本轮临时文件
adb shell rm -f /data/local/tmp/axiomcap-device-test-life.log
```

仅在可丢弃的模拟器上，另行运行断网用例。它会禁用并重新启用虚拟 Wi-Fi，核对旧监听关闭、待命通知保留、网络恢复后原电脑自动重连。另一项保持原地址可达，给监听器注入不同的旧地址，触发同一物理网络上的地址变化回调。

```sh
adb shell am instrument -w -e isolatedWifi true -e class dev.axiomcap.NetworkLossTest "$RUNNER"
```

专用真机通过 USB 控制时可以观察真实网络变化。第二条命令等候外部操作，用例本身不改网络。用另一终端查看 `cache/link-loss`，本轮出现 `ready observe` 后在两分钟内切换到另一个可信 Wi-Fi，或断开后等 `old listener closed` 再接回。用例要求新网络句柄、旧监听关闭、通知保留、新地址自动监听和原电脑公钥有效。相同 Wi-Fi 重连也会换句柄，要另记是否真的切了接入点。可控 DHCP 环境中把 `reconnect` 换为 `dhcp`，在原网络更新租约，要求网络句柄不变、IPv4 改变且系统报告 DHCP 服务器。第一条命令只注入地址变化回调，不算实际换址。

```sh
adb shell am instrument -w -e isolatedDevice true -e class dev.axiomcap.NetworkLossTest#addressCallback "$RUNNER"
adb shell am instrument -w -e isolatedDevice true -e linkChange reconnect -e class dev.axiomcap.NetworkLossTest#observeLinkChange "$RUNNER"
adb shell run-as dev.axiomcap.devicetest cat cache/link-loss
```

进程重启测试可在一次性模拟器或专用真机的隔离包上运行。先授权局域网、连接可信 Wi-Fi，确认没有活动 VPN。第一步故意终止隔离进程，预期插桩中断。须核对已写好测试凭据、旧进程及待命服务已退出。第二步在新进程中验证无监听和待命，重新开启后仍保存手机身份和配对记录，拒绝同名不同密钥的电脑和旧游标。用例在隔离包私有缓存短暂保存测试公钥、配对 ID 和游标，读取即删除。若中途失败，先清理本轮隔离包再重试。主动结束进程不能模拟低内存回收。

```sh
restart_case=dev.axiomcap.LifetimeTest#processRestart
adb shell am instrument -w -e isolatedDevice true -e restart kill -e class "$restart_case" "$RUNNER"
adb shell run-as dev.axiomcap.devicetest test -f cache/restart
adb shell dumpsys activity services dev.axiomcap.devicetest
adb shell am instrument -w -e isolatedDevice true -e restart verify -e class "$restart_case" "$RUNNER"

# 仅限一次性 Android 17 模拟器，在有效授权期间撤回局域网权限
adb shell am instrument -w -e restart revoke -e class "$restart_case" "$RUNNER"
adb shell dumpsys activity exit-info dev.axiomcap.devicetest
adb shell am instrument -w -e class dev.axiomcap.RemoteLanTest#deniedPermissionKeepsBothListenersClosed "$RUNNER"
adb shell pm grant dev.axiomcap.devicetest android.permission.ACCESS_LOCAL_NETWORK
adb shell am instrument -w -e restart verify -e class "$restart_case" "$RUNNER"
```

## 配对与重连的定向测试

```sh
(cd remote && go test -race ./...)
(cd engine && go test -race -run 'TestRemote|TestReadHistoryFromTwoClientsOnOneComputer' .)
(cd tools/axiomcap-mcp && go test -race ./...)
```

## 可选的双模拟器局域网复验

只在两个可丢弃的 arm64 模拟器上使用。先确认两台都连接同一虚拟 Wi-Fi 且能互相访问。下例中 `ANDROID_SERIAL` 指向运行 AxiomCap 和 NetLab 的设备，第二台运行电脑连接程序和回显转发。替换第二台的序列号和 Wi-Fi 地址。主机先启动 `uv run netlab/echo.py --local-only > build/tests/device/echoemu.log`。另开终端运行以下命令。

```sh
peer=emulator-5588
peer_ip=10.0.2.17
(cd tools/axiomcap-mcp && GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -o ../../build/tests/device/emu-mcp .)
adb -s "$peer" push build/tests/device/emu-mcp /data/local/tmp/axiomcap-device-test-mcp
adb -s "$peer" reverse --no-rebind tcp:18765 tcp:8765
adb -s "$peer" shell "exec nc -4 -s $peer_ip -L -p 8765 nc 127.0.0.1 18765"
```

再开一个终端设置相同的 `peer` 和 `peer_ip`。两台之间的业务请求和双向 TLS 都走虚拟 Wi-Fi。ADB 连接电脑与第二台的回环网页入口、stdio 和回显服务。可把 `live` 换为 `headless` 复验 MCP 启停，或换为 `history --history 关闭存档ID`。

```sh
python3 tools/tests/device/run.py --serial "$ANDROID_SERIAL" --host "$peer_ip" --log build/tests/device/echoemu.log \
  --mode live --lan --emulator-peer "$peer" --count 120 --interval 150 --sleep
```

可用 `python3 tools/tests/device/reject.py --serial "$ANDROID_SERIAL" --emulator-peer "$peer"` 核对拒绝配对的界面及电脑端结果。

结束后停止第二台的 `nc`，用 `adb -s "$peer" reverse --remove tcp:18765` 移除本轮反向转发，关闭一次性模拟器。

## 清理

停止回显服务。中断时先核对服务和本轮 ADB 转发，清理残留的测试端口。只卸载本轮新装的隔离包，卸载将移除测试授权和测试存档。

```sh
for p in dev.axiomcap.devicetest.test dev.netlab.devicetest.test dev.axiomcap.devicetest dev.netlab.devicetest; do
  adb uninstall "$p"
done
```
