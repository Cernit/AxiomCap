# 测试脚本

从仓库根目录运行[本地检查](../../docs/build_CN.md#本地检查)，可以复现 [CI](../../.github/workflows/ci.yml) 中的网页回归、设备结果校验器单元测试和接口契约校验，无需连接手机。

| 目录 | 测试内容 |
| --- | --- |
| [web](web/remote_web.test.mjs) | 用 Node.js 加载实际网页脚本，检查会话切换、文件传输和断线处理。 |
| [contract](contract/check_contract.py) | 核对 Android 功能、Go 分析工具、OpenAPI 定义和请求响应样例。 |
| [device](device/README.md) | 用隔离的 AxiomCap 和 NetLab 测试抓包、待命与重连，也可离线复核已保存的结果。 |
| [integration](integration/README.md) | 用同一组样本核对 Android、网页和 MCP 的结果，含 [Codex 联测](integration/desktop.py)。 |

设备测试和跨端集成测试各用一份 `isolated.gradle`。按对应说明构建和安装隔离包，测试结果分别写入 `build/tests/device/` 和 `build/tests/integration/`。

如果之前装过按阶段编号命名的隔离包，请重新构建并安装对应的新包。旧包里的会话不会自动迁移。用 `python3 tools/tests/device/verify.py <报告文件>` 仍可离线校验改名前保存的 JSON 报告。
