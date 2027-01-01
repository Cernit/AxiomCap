package dev.axiomcap

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UnpinUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun rendersAllFiveModuleStatesAndBreakerAndRestartControls() {
        val statusState = mutableStateOf(UnpinStatus(state = UnpinModuleState.NO_ROOT))
        val configState = mutableStateOf(UnpinConfig(enabled = false))
        val captureAppsState = mutableStateOf(CaptureApps(AppMode.INCLUDE, setOf("dev.netlab")))
        var restarted = ""
        var resetTarget = ""
        var javaToggled: Boolean? = null

        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = theme) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        UnpinModuleSection(
                            status = statusState.value,
                            config = configState.value,
                            captureApps = captureAppsState.value,
                            checking = false,
                            saving = false,
                            syncIssue = "",
                            onExportModule = {},
                            onRecheck = {},
                            onToggleEnabled = { configState.value = configState.value.copy(enabled = it) },
                            onToggleFollowCapture = {},
                            onPickCustomScope = {},
                            onSelectMode = { configState.value = configState.value.copy(mode = it) },
                            onToggleNative = {},
                            onToggleJava = {
                                javaToggled = it
                                configState.value = configState.value.copy(enableJava = it)
                            },
                            onToggleFlutter = {},
                            onRestartPackage = { restarted = it },
                            onResetBreaker = { resetTarget = it },
                        )
                    }
                }
            }
        }

        // 1. NO_ROOT: clean, non-intrusive export state (still keeps recheck link)
        ui.onNodeWithText("Zygisk 模块").assertExists()
        ui.onNodeWithText("重新检测").assertExists()
        ui.onNodeWithText("导出证书固定绕过模块").assertIsEnabled()
        ui.onNodeWithContentDescription("绕过证书固定").assertDoesNotExist()

        // 1b. PROBE_FAILED: surfaces timeout / root denial error explicitly
        ui.runOnIdle {
            statusState.value = UnpinStatus(
                state = UnpinModuleState.PROBE_FAILED,
                error = "Root 控制命令超时",
            )
        }
        ui.onNodeWithText("绕过模块状态检测失败 · Root 控制命令超时", substring = true).assertExists()
        ui.onNodeWithText("重新检测").assertExists()

        // 2. NOT_INSTALLED
        ui.runOnIdle { statusState.value = UnpinStatus(state = UnpinModuleState.NOT_INSTALLED) }
        ui.onNodeWithText("未检测到绕过模块", substring = true).assertExists()

        // 3. ZYGISK_MISSING
        ui.runOnIdle {
            statusState.value = UnpinStatus(
                state = UnpinModuleState.ZYGISK_MISSING,
                installedVersion = "3.0.5",
                installedVersionCode = 305,
                unpinInstalled = true,
            )
        }
        ui.onNodeWithText("已安装绕过模块，但未检测到 Zygisk", substring = true).assertExists()

        // 4. OUTDATED (v3.0.4 -> v3.0.5)
        ui.runOnIdle {
            statusState.value = UnpinStatus(
                state = UnpinModuleState.OUTDATED,
                installedVersion = "3.0.4",
                installedVersionCode = 304,
                unpinInstalled = true,
            )
        }
        ui.onNodeWithText("绕过模块版本较旧", substring = true).assertExists()

        // 5. READY + enabled + stale running PID + tripped breaker + JAVA_DEGRADED banner
        ui.runOnIdle {
            configState.value = UnpinConfig(enabled = true, enableJava = true, generation = 5)
            statusState.value = UnpinStatus(
                state = UnpinModuleState.READY,
                installedVersion = "3.0.5",
                installedVersionCode = 305,
                unpinInstalled = true,
                zygiskAlive = true,
                configGeneration = 5,
                procs = listOf(
                    ProcUnpinStatus("com.degraded.app", 4567, 5, 1, 3, 0, 2005, 1, 0, 0, 0, 0, 1797676800L)
                ),
                runningPids = mapOf("dev.netlab" to listOf(9123)),
                breakers = listOf(
                    BreakerRecord("com.broken.app", 2, 1797676800L, true, "init_crash")
                ),
            )
        }
        ui.onNodeWithText("绕过模块已就绪 · 3.0.5", substring = true).assertExists()
        ui.onNodeWithContentDescription("绕过证书固定").assertExists()
        ui.onNodeWithText("当前系统仅启用底层绕过，应用层暂不可用", substring = true).assertExists()
        ui.onNodeWithText("目标应用需要重启后生效", substring = true).assertExists()
        ui.onNodeWithText("重启目标应用（dev.netlab）").performScrollTo().performClick()
        assertEquals("dev.netlab", restarted)

        // 5b. Deduplicate when the same package is BOTH outdated-gen stale AND IPC-disconnected
        ui.runOnIdle {
            statusState.value = statusState.value.copy(
                procs = listOf(
                    ProcUnpinStatus("dev.netlab", 9123, 3, 1, 1, 3, UnpinStatus.ERROR_IPC_DISCONNECTED, 0, 0, 0, 0, 0, 1797676800L)
                ),
                runningPids = mapOf("dev.netlab" to listOf(9123)),
            )
        }
        ui.onNodeWithText("绕过层配置已变更，需重启目标应用后生效（dev.netlab）。").assertExists()
        ui.onNodeWithText("重启目标应用（dev.netlab）").assertExists()
        ui.onNodeWithText("后台通信连接已断开", substring = true).assertDoesNotExist()
        ui.onNodeWithText("重启以恢复连接", substring = true).assertDoesNotExist()

        // 5c. Show IPC-degraded banner alone when hooked at current generation, then clear on force-stop
        ui.runOnIdle {
            statusState.value = statusState.value.copy(
                procs = listOf(
                    ProcUnpinStatus("dev.netlab", 9123, 5, 1, 1, 3, UnpinStatus.ERROR_IPC_DISCONNECTED, 0, 0, 0, 0, 0, 1797676800L)
                ),
                runningPids = mapOf("dev.netlab" to listOf(9123)),
            )
        }
        ui.onNodeWithText("后台通信连接已断开（dev.netlab）", substring = true).assertExists()
        ui.onNodeWithText("重启以恢复连接（dev.netlab）").assertExists()
        ui.onNodeWithText("重启目标应用（dev.netlab）").assertDoesNotExist()
        ui.runOnIdle {
            statusState.value = statusState.value.copy(runningPids = emptyMap())
        }
        ui.onNodeWithText("后台通信连接已断开", substring = true).assertDoesNotExist()

        // Restore breaker check context
        ui.runOnIdle {
            statusState.value = statusState.value.copy(
                procs = listOf(
                    ProcUnpinStatus("com.degraded.app", 4567, 5, 1, 3, 0, 2005, 1, 0, 0, 0, 0, 1797676800L)
                ),
                runningPids = mapOf("dev.netlab" to listOf(9123)),
            )
        }

        ui.onNodeWithText("已自动熔断跳过 com.broken.app", substring = true).assertExists()
        ui.onNodeWithText("重置熔断 · com.broken.app").performScrollTo().performClick()
        assertEquals("com.broken.app", resetTarget)

        // Expand advanced options and check V3 layer toggles
        ui.onNodeWithText("高级选项").performScrollTo().performClick()
        ui.onNodeWithText("仅放行本机证书").performScrollTo().assertExists()
        ui.onNodeWithText("宽容模式").performScrollTo().performClick()
        ui.onNodeWithText("启用宽容模式？").assertDoesNotExist()
        ui.onNodeWithText("更容易被目标应用检测到", substring = true).performScrollTo().assertExists()
        ui.onNodeWithText("底层绕过（BoringSSL / OpenSSL / MbedTLS / WolfSSL）").performScrollTo().assertExists()
        ui.onNodeWithText("Flutter 及静态 TLS 绕过").performScrollTo().assertExists()
        ui.onNodeWithText("应用层绕过（Conscrypt 回放 / Provider / Cronet / WebView）").performScrollTo().assertExists()
        ui.onNodeWithContentDescription("应用层绕过").performScrollTo().performClick()
        assertEquals(false, javaToggled)

        // 6. All apps and > 3 apps trigger the 3-app limit banner and suppress stale restart CTA
        ui.runOnIdle {
            captureAppsState.value = CaptureApps.All
        }
        ui.onNodeWithText("当前范围为全部应用，绕过不会生效", substring = true).performScrollTo().assertExists()
        ui.onNodeWithText("重启目标应用", substring = true).assertDoesNotExist()

        ui.runOnIdle {
            captureAppsState.value = CaptureApps(
                AppMode.INCLUDE,
                setOf("com.a.one", "com.b.two", "com.c.three", "com.d.four"),
            )
        }
        ui.onNodeWithText("当前已选 4 个应用（超出上限），绕过不会生效", substring = true).performScrollTo().assertExists()
    }

    @Test
    fun diagnosisPageAttributesJavaDegradedAndOkHttpPinning() {
        val app = ui.activity.application as CapApp
        val prevRows = app.rows
        val prevSession = app.session
        val prevMode = app.mode
        val prevSetup = app.captureSetup
        val prevFilterSession = app.personalSession
        try {
            ui.runOnUiThread {
                app.session = "pin-diag-session"
                app.book.followCapture()
                app.mode = "debug"
                app.captureSetup = Setup(backend = "vpn", target = "dev.netlab", https = true)
                app.rows = listOf(
                    json(
                        "ID" to "r1",
                        "Session" to "pin-diag-session",
                        "Host" to "httpbin.org",
                        "TLSReason" to "handshake",
                        "App" to "dev.netlab",
                    )
                )
                app.unpin.setPreviewState(
                    previewStatus = UnpinStatus(
                        state = UnpinModuleState.READY,
                        installedVersion = "3.0.5",
                        installedVersionCode = 305,
                        zygiskAlive = true,
                        configGeneration = 3,
                        totalNativeBypass = 2,
                        totalFlutterBypass = 0,
                        totalJavaBypass = 0,
                        procs = listOf(
                            ProcUnpinStatus("dev.netlab", 1234, 3, 1, 3, 0, 2005, 2, 0, 0, 0, 0, 1797676800L)
                        ),
                    ),
                    previewConfig = UnpinConfig(enabled = true, enableJava = true, generation = 3),
                )
                ui.activity.setContent {
                    MaterialTheme(colorScheme = theme) {
                        val nav = rememberWorkspaceNavigator(app)
                        DiagnosisPage(nav)
                        WorkspaceSheets(nav)
                    }
                }
            }
            ui.onNodeWithText("证书固定绕过诊断").assertExists()
            ui.onNodeWithText("当前系统仅启用底层绕过，应用层暂不可用", substring = true).performClick()
            ui.onNodeWithText("Zygisk 模块").assertIsDisplayed()
            ui.onNodeWithText("HTTPS 解析范围").assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithText("当前 HTTPS 范围").performClick()
            ui.onNodeWithText("HTTPS 解析范围").assertIsDisplayed()
            ui.onNodeWithText("Zygisk 模块").assertDoesNotExist()
        } finally {
            ui.runOnIdle {
                app.unpin.clearPreviewState()
                app.rows = prevRows
                app.session = prevSession
                app.mode = prevMode
                app.captureSetup = prevSetup
                app.book.select(prevFilterSession)
            }
        }
    }
}
