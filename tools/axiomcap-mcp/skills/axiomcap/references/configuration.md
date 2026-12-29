# 配置与采集

先看 `capture_status`。已有采集时核对会话和范围，避免中断用户的工作。用 `config_get` 读取保存的应用范围、分组和配额，按需用 `{"domain":"backend"}` 查看后端。

## 核对应用

用 `capture_apps` 搜索完整包名或片段。默认先查包名，无结果时查显示名。要按手机显示的本地化名称搜索，可加 `byLabel: true`。结果最多 20 条，`truncated=true` 时缩小查询范围。

- `configured` 表示包名明确列在保存的范围中。结合 `targetMode` 解读，`exclude` 列出的应用会被排除，`all` 没有显式包名。
- `launchable` 表示当前用户能否在启动器列表看到应用。`installed: null` 或旧设备缺少此字段时，安装状态未知。搜索为空也不能证明应用已卸载。已知包名可直接核对 `config_get` 和 `capture_preflight`，不要因此扩大采集范围。

## 修改与启动

仅在用户要求修改时操作。每次改一个域，用 `config_get` 返回的 `savedRevision` 作为 `config_preview.expectedRevision`，提交所需的 `patch`。数组会整体替换。核对返回的 `change.patch` 后，用 `change.expectedRevision` 和 `change.confirmationId` 调用 `config_apply`。重新读该域，核对同一确认 ID 的状态为 `saved`。版本冲突时重新读取和预览。

仅在用户要求采集且全部目标已获授权时，调用 `capture_preflight` 检查已保存的后端、目标和设备条件。只有 `ready=true` 且范围匹配才可 `capture_start`。若指定了本次录制选项，预检与启动的选项要相同。遇到 `needs_device_action`，让用户在手机上完成对应的系统授权。

控制操作返回 `pending` 或中途断线时，用原 `operationId` 调用 `operations_get` 查结果。找不到回执时核对当前状态，避免重复提交。要结束指定采集时，将本次 `sessionId` 传给 `capture_stop`。

## 原始包与请求记录

`debug` 表示调试模式，`tproxy` 表示 Root 透明代理。HTTP 请求记录、连接内容和原始 IP 包分别统计。即使 `packets=false`、`packetCount=0`，会话也可能有请求和连接内容。

仅当用户要求原始包或 PCAPNG 时，确认 `capabilities.packetRecording=true`，使用本地 VPN 或 Root 透明代理并核对单个独占 UID 的授权应用。Root 还需双栈 TCP、UDP 均可通过 TUN。给预检和启动都传 `{"packets":true}`，核对预检的 `packets` 和启动后的 `capture_status`。省略参数沿用手机下次录制选择，显式 `false` 仅关闭本次原始包录制。历史会话写盘结束后再报告最终包数。
