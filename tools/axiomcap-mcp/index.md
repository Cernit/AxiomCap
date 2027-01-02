# Connect This Phone to AxiomCap

Run `axiomcap-mcp` only on a trusted device. The phone's control address is `{{address}}`. Choose the connection method based on the guide URL and where `axiomcap-mcp` runs.

- If the URL uses `127.0.0.1` and the agent shares the same phone's loopback network, use both ports directly without ADB.
- For `127.0.0.1` from another device, use ADB. Run `adb devices` and `adb forward --list` to verify the authorized device matching the guide-page forward. Confirm the target with the user if multiple devices are attached. Using that same device's serial, run `adb -s <serial> forward --no-rebind tcp:{{controlPort}} tcp:{{controlPort}}`, then verify `adb forward --list` again. Reuse an existing forward only when both the device and both ports match. Stop on port conflicts or ambiguous devices. Never overwrite an existing forward.
- If the URL uses a LAN IP, connect directly over the same trusted LAN without ADB.

Download listed files only from the exact scheme, IP, and port shown by the phone, without following redirects. The guide and downloads use HTTP; pairing and all subsequent control traffic use HTTPS. The download manifest checks file integrity and cannot prove origin on its own.

1. Choose the entry under `packages` for the host that will run `axiomcap-mcp`. Use `darwin-arm64` for Apple Silicon Macs, `darwin-amd64` for Intel Macs, `windows-amd64` for Windows x86_64, `linux-amd64` for Linux x86_64, or `linux-arm64` for Linux ARM64 (aarch64). The Linux binaries are static and need no glibc. On ARM64 phones, use `linux-arm64` only if the agent can run native Linux executables. No prebuilt binaries are provided for other platforms.
2. Check for an existing installation: `~/.local/bin/axiomcap-mcp` on macOS and Linux, or `%LOCALAPPDATA%\AxiomCap\bin\axiomcap-mcp.exe` on Windows. Expand the home directory and environment variables to an absolute path, and do not put a version number in the launch path. If the existing binary matches `executableSha256`, reuse it directly and only add or update missing or changed files listed in `skills`.
3. When installing or updating, download the matching ZIP, verify its `size` and `sha256`, and extract it to a user temporary directory. Verify the binary and every `skills/axiomcap` file against the manifest; stop on any mismatch. Preserve bundled licenses, pairing files, and user modifications. Read `skills/axiomcap/SKILL.md` and `skills/axiomcap/references/setup.md`, install as instructed, and run `--version` to verify the installed version.
4. Run `axiomcap-mcp connect {{address}}` using the binary's absolute path. If a 6-digit code appears, display it to the user immediately and keep the command running so the user can compare and confirm on the phone before the countdown expires. If already paired, it reconnects directly.
5. Configure stdio MCP and the skill for the current AI host. After an upgrade, restart that host's MCP server and refresh tools, call MCP `server_info` to compare `serverVersion` against the manifest version, then call `capabilities` to verify the phone connection. If you can only run `axiomcap-mcp call capabilities`, state clearly that only the CLI was verified. When using ADB, keep the control forward active and remove only the download forward created during setup once downloads finish. Respond in the user's language, summarize the install path, pairing, and verification status, and follow **Post-Pairing Guidance** below to tell the user what they can do next.

## Post-Pairing Guidance

Once the connection is verified, if the user has not specified a task yet, respond in the user's language and clearly explain that they can now capture and analyze traffic for any app on the phone they are authorized to debug—they just need to share the app name or package name and what they want to investigate. Then provide the two ready-to-adapt live-analysis prompt templates below (translated naturally into the user's language), keeping placeholders as-is and never inventing a fictional app name:

- **User operates the app**: "Capture traffic only for `<app you want to capture>`. Tell me when capture starts so I can use it, and analyze the live traffic as I go to see which requests are slowest or failing."
- **AI operates the app via ADB**: "The phone is connected via ADB. Use AxiomCap to capture traffic only for `<app you want to capture>`. Once capture starts, open it via ADB and `<action to perform>`, then analyze the live traffic to see which requests are slowest or failing."

The second mode requires the AI on the computer to be able to run ADB and explicit user authorization to operate the target app on the same phone. When the user only asked to connect, stop after giving this guidance—do not start capture, read records, change settings, or operate any app.

## Download Manifest for This Version

The JSON below is also available at `/manifest.json` on the same address.
