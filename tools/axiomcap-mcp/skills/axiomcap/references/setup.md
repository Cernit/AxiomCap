# Desktop Setup & Updates

## Install to a Fixed Path

When installing or updating from the phone, use a trusted LAN or an authorized ADB forward. If the agent runs on the same phone and shares its loopback network, open the phone's `127.0.0.1` URL and connect to the control port directly without ADB. Verify the size and SHA-256 of the ZIP, executable, and skill files against the manifest. Stop on any mismatch. Always preserve bundled licenses and user-modified files.

| Platform | Executable Path |
| --- | --- |
| macOS (Apple Silicon or Intel), Linux (x86_64 or ARM64) | `~/.local/bin/axiomcap-mcp` |
| Windows x86_64 | `%LOCALAPPDATA%\AxiomCap\bin\axiomcap-mcp.exe` |

- On ARM64 phones, choose `linux-arm64` (aarch64). This static binary needs no glibc. Use a private directory where the agent can execute native Linux programs. Verify with `axiomcap-mcp --version` before configuring MCP.
- Create a directory dedicated to the current user and expand the path to an absolute path. References to `axiomcap-mcp` below mean this binary. Grant execute permission to the current user on macOS and Linux. In Windows PowerShell, run the quoted path with the call operator `&`.
- Only update files confirmed to be managed by this installation. If an unfamiliar same-named binary or custom path exists, check its purpose before overwriting. Run CLI and MCP under the same OS user account, preserve the existing pairing directory, and keep `AXIOMCAP_MCP_HOME` consistent if set.
- When updating, place the new binary in a temporary file in the same directory, check `--version`, and keep the previous binary for rollback. Stop older `serve` and `web` processes you manage, replace the binary at the fixed path, update the skill files, and restart the services. If the file is in use, ask the user to close the running process and keep the existing install intact.
- If an older config points to a versioned directory, verify the binary at the fixed path and migrate the launch command once. Subsequent upgrades reuse that command without re-pairing.

## Verify Upgrades

- After updating, restart the MCP server managed by the current host and refresh its tool list. Each host may run its own `serve` process—do not kill processes belonging to other sessions. Replacing a file or symlink does not update an already-running process.
- Call MCP `server_info` in the current host (does not contact the phone). Compare the running `serverVersion` against the download manifest and `--version` from the fixed path. `installedVersion` is the version currently at the launch path (`null` if unreadable). If `restartRequired=true`, check the launch path, restart, and verify again. If the host hardcodes an older versioned directory, check the version number even when `restartRequired` is `false`.
- If `server_info` or `capabilities.serverVersion` is missing, or a tool rejects documented parameters, check for stale processes and host tool caches first. `axiomcap-mcp call server_info` only inspects a freshly started CLI process. If the host cannot be reloaded, state clearly that MCP has not been verified yet.
- On read errors, inspect `code` and `suggestion`. For `pair_required`, check device selection; for `unauthorized`, verify phone trust and re-pair if needed; for `device_unavailable`, check the phone's remote toggle and network; for `version_mismatch`, check phone API vs. desktop compatibility. On identity mismatch, stop and verify the phone with the user. Never delete pairing solely because a connection failed.

## Using ADB Forwarding

- When the phone uses ADB forwarding, run `adb devices` on the computer to confirm the target device is authorized. If multiple devices are attached, confirm the target with the user first and pass `adb -s <serial>` on every forward command for that same device. Never authorize ADB on the user's behalf.
- First forward the port from the URL in the phone's prompt to read the guide page, then read and forward the actual control port from the guide's control address. Use the same device for both forwards and keep desktop and phone ports identical. Check `adb forward --list` each time and reuse an existing forward only when the device and both ports match. Otherwise run `adb forward --no-rebind tcp:<port> tcp:<port>`. Stop on any conflict—do not connect to a conflicting address or overwrite existing forwards.
- After downloads and verification finish, remove the download forward created in this session with `adb forward --remove tcp:<downloadPort>`. Keep the control forward active while connected. If already installed and no update is needed, only the control forward is required. After an ADB disconnect, re-check forwards and reconnect with `axiomcap-mcp connect 127.0.0.1:<controlPort>` to reuse existing pairing.

## Selecting a Phone

- Run `axiomcap-mcp connect <IP>:<port>` using the control address shown by the phone. The guide page's HTTP port cannot be used for pairing. On an already-paired computer, run `axiomcap-mcp devices` to inspect the active selection and connection status.
- `devices` checks only saved addresses with fresh connections and a 2-second timeout. If CLI and MCP disagree, compare `axiomcap-mcp call capabilities` and MCP `capabilities` close together. Check `server_info` and the failure stage in `message`. A successful guide page load only tests the download port. Keep the pairing and avoid replaying writes or single-use cursors.
- For first-time pairing, stream command output in real time, show the 6-digit code immediately, and keep the process running. Ask the user to compare the code and confirm pairing on the phone within the 5-minute countdown (reject if the digits differ). If it expires, run the same `connect` command again. Never confirm on the user's behalf.
- After pairing succeeds, verify with `axiomcap-mcp call capabilities`. Reconnect with `connect` after network changes; if discovery fails, specify the new control address. On identity mismatch, verify the device with the user and preserve existing pairing.

## Configuring the Current AI Host

Configure MCP server name `axiomcap-mcp` with the expanded absolute fixed path above as the command, `["serve"]` as args, and stdio transport. Do not write literal `~` or unexpanded environment variables in config files. Inspect existing entries and preserve other tools and user settings.

- On desktop 2.8.0 or later, use `["serve", "--profile", "capture"]` for a smaller tool list covering capture and basic record analysis. Keep existing profile choices on upgrade. For advanced tools, use the full profile (`["serve"]`). Restart the server and refresh tools after changing profiles.
- For Codex, check with `codex mcp list`. If not configured, run `codex mcp add axiomcap-mcp -- "/absolute/path/to/axiomcap-mcp" serve`. Install the entire `skills/axiomcap` directory to `~/.agents/skills/axiomcap`, preserving relative paths. If user modifications exist, confirm how to merge first.
- For hosts supporting `mcpServers`, merge `"axiomcap-mcp": {"command": "/absolute/path/to/axiomcap-mcp", "args": ["serve"]}` (replacing the placeholder path) and install the skill in the host's supported location. If the host does not support skills, keep the local reference docs available to read directly.
- When available, call `capabilities` again over MCP to verify `serverVersion` and the phone's `apiVersion`. If the host must be reloaded, state that only the CLI is verified so far. You can run `axiomcap-mcp call <operation> '<JSON>'`, or supply JSON on stdin via `axiomcap-mcp call <operation> -`.
