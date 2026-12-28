# 配置与采集

先看 `capture_status`。已有采集时核对会话和范围，避免中断用户的工作。用 `config_get` 读取保存的应用范围、分组和配额，按需用 `{"domain":"backend"}` 查看后端。可通过 `capture_apps` 按名称查找用户指定的测试应用，核对包名。

仅在用户要求修改时操作。每次改一个域，用 `config_get` 返回的 `savedRevision` 作为 `config_preview.expectedRevision`，提交所需的 `patch`。数组会整体替换。核对返回的 `change.patch` 后，用 `change.expectedRevision` 和 `change.confirmationId` 调用 `config_apply`。重新读该域，核对同一确认 ID 的状态为 `saved`。版本冲突时重新读取和预览。

仅在用户要求采集且全部目标已获授权时，调用 `capture_preflight` 检查已保存的后端、目标和设备条件。只有 `ready=true` 且范围匹配才可 `capture_start`。若指定了本次录制选项，预检与启动的选项要相同。遇到 `needs_device_action`，让用户在手机上完成对应的系统授权。

控制操作返回 `pending` 或中途断线时，用原 `operationId` 调用 `operations_get` 查结果。找不到回执时核对当前状态，避免重复提交。要结束指定采集时，将本次 `sessionId` 传给 `capture_stop`。
