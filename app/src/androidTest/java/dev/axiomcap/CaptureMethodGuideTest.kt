package dev.axiomcap

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureMethodGuideTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun checkCell(description: String) {
        val cell = hasContentDescription(description)
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(cell)
        ui.onNode(cell).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun guideReturnsToPickerWithoutChangingTheCapture() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val session = app.session
        val manual = Setup("ecapture", target = "dev.netlab", observerPort = 23456, autoObserver = false)
        try {
            ui.runOnIdle {
                app.stop()
                app.session = ""
                app.book.followCapture()
                app.tab = WorkspaceTab.CAPTURE
                app.configure(manual)
            }
            ui.onNodeWithText("抓包方式").performClick()
            ui.onNodeWithText("无需Root，占用系统VPN，兼容性最好。").assertExists()
            ui.onNodeWithText("需要Root，不占用系统VPN，更加隐蔽。").assertExists()
            ui.onNodeWithText("设备信息").performScrollTo().performClick()
            ui.onNodeWithText("可用抓包方式").assertExists()
            ui.onNodeWithText("对比与建议").performScrollTo().performClick()
            ui.onNodeWithText("抓包方式对比").assertIsDisplayed()
            ui.onNodeWithText("已选 · eBPF 旁路").assertIsDisplayed()
            ui.onNodeWithText("底层方式").assertDoesNotExist()
            ui.onNodeWithText("开始抓包").assertDoesNotExist()
            checkCell("IPv6 TCP，Root 透明代理，视设备而定")
            checkCell("原始包和 PCAPNG，本地 VPN，指定单应用")
            checkCell("原始包和 PCAPNG，Root 透明代理，单应用 · 需 TUN")
            checkCell("TCP 字节流和 UDP 数据报，Root 透明代理，已转发连接")
            checkCell("抓包 CA，eBPF 旁路，无需")
            checkCell("证书固定，本地 VPN，配模块支持")
            checkCell("HTTP/3，eBPF 旁路，不支持")
            checkCell("断点与改包，eBPF 旁路，不支持")
            checkCell("独立重放，eBPF 旁路，支持")
            Espresso.pressBack()
            ui.onNode(hasText("eBPF 旁路") and isSelectable()).assertIsSelected()
            ui.onNodeWithText("可用抓包方式").assertExists()
            ui.onNodeWithContentDescription("eCapture 订阅端口").assertTextContains("23456")
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.runOnIdle {
                assertEquals(manual, app.setup)
                assertFalse(app.running)
                app.activated("guide_fixture", Backend.VPN.id)
            }
            ui.onNodeWithContentDescription("更多操作").performClick()
            ui.onNodeWithText("抓包方式").performClick()
            ui.onNodeWithText("对比与建议").performClick()
            ui.onNodeWithText("抓包中 · 本地 VPN").assertIsDisplayed()
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithText("底层方式").assertIsDisplayed()
            ui.onNode(hasText("Root 透明代理") and isSelectable()).assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithText("停止").assertIsDisplayed()
            ui.runOnIdle {
                assertTrue(app.debug)
                assertEquals("guide_fixture", app.session)
                assertEquals(manual, app.setup)
            }
        } finally {
            ui.runOnIdle {
                app.stop()
                app.session = session
                app.book.followCapture()
                app.configure(original)
            }
        }
    }

    @Test
    fun guideSeparatesLiveAndPreviewCoverage() {
        val coverage = mutableStateOf(RootCoverage(TcpPath.REDIRECT, TcpPath.DIRECT, UdpPath.DIRECT, UdpPath.TUN))
        val live = mutableStateOf(true)
        val preview = mutableStateOf<RootCoverage?>(null)
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = theme) {
                    CaptureMethodGuide(Backend.ROOT_PROXY, live.value, coverage.value, preview.value) {}
                }
            }
        }
        checkCell("IPv6 TCP，Root 透明代理，直连")
        checkCell("IPv4 UDP，Root 透明代理，直连")
        checkCell("IPv6 UDP，Root 透明代理，已转发")
        checkCell("HTTP/3，Root 透明代理，仅 IPv6")
        ui.runOnIdle { coverage.value = RootCoverage(TcpPath.REDIRECT, TcpPath.TUN, UdpPath.DIRECT, UdpPath.DIRECT) }
        checkCell("HTTP/3，Root 透明代理，不可用")
        checkCell("DNS · TCP，Root 透明代理，支持")
        checkCell("DNS · UDP，Root 透明代理，不可用")
        ui.runOnIdle { live.value = false }
        checkCell("HTTP/3，Root 透明代理，需 UDP")
        ui.runOnIdle { preview.value = RootCoverage(TcpPath.DIRECT, TcpPath.TUN, UdpPath.TUN, UdpPath.DIRECT) }
        checkCell("IPv4 TCP，Root 透明代理，直连")
        checkCell("IPv6 TCP，Root 透明代理，可转发")
        checkCell("HTTP/2，Root 透明代理，仅 IPv6")
        checkCell("HTTP/3，Root 透明代理，仅 IPv4")
    }

    @Test
    fun previewDistinguishesMissingPermissionsAndPartialForwarding() {
        val app = ui.activity.application as CapApp
        val check = mutableStateOf(RootCheck(CaptureApps.All, issue = "未获得 Root 权限"))
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = theme) {
                    Sheet("Root 转发检测", {}) { RootCheckDetails(app, check.value) }
                }
            }
        }
        ui.onNodeWithText("检测未完成 · 未获得 Root 权限").assertIsDisplayed()
        ui.onNodeWithText("IPv6 TCP").assertDoesNotExist()
        ui.runOnIdle {
            check.value = RootCheck(CaptureApps.All, RootCoverage(TcpPath.REDIRECT, TcpPath.TUN, UdpPath.DIRECT, UdpPath.DIRECT))
        }
        ui.onNodeWithText("UDP 直连，HTTP/3 不可用", substring = true).assertIsDisplayed()
        ui.onNodeWithText("TUN").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            check.value = RootCheck(CaptureApps.All, RootCoverage(TcpPath.REDIRECT, TcpPath.TPROXY, UdpPath.TUN, UdpPath.TUN))
        }
        ui.onNodeWithText("TPROXY").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("已有的 TCP 连接可能需要重连", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("HTTP/3").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            check.value = RootCheck(CaptureApps.All, RootCoverage(TcpPath.DIRECT, TcpPath.DIRECT, UdpPath.DIRECT, UdpPath.DIRECT))
        }
        ui.onNodeWithText("没有可用的转发路径", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun deviceProbeRunsAutomaticallyAndSurvivesNavigation() {
        val rootProbe = InstrumentationRegistry.getArguments().getString("rootProbe")
        assumeTrue(rootProbe == "yes" || rootProbe == "unavailable")
        val app = ui.activity.application as CapApp
        val original = app.setup
        val session = app.session
        val tab = app.tab
        try {
            ui.runOnIdle {
                check(!app.running)
                app.session = ""
                app.tab = WorkspaceTab.CAPTURE
                app.configure(Setup("vpn", target = "com.android.shell"))
            }
            ui.onNodeWithText("抓包方式").performClick()
            ui.onNode(hasText("Root 透明代理") and isSelectable()).performClick()
            ui.onNodeWithText("立即检测").assertDoesNotExist()
            ui.waitUntil(30_000) { app.rootCheck?.checking == false }
            val result = checkNotNull(app.rootCheck)
            if (rootProbe == "yes") {
                assertTrue(result.toString(), result.coverage?.usable == true)
                ui.onNodeWithText("IPv6 TCP").performScrollTo().assertIsDisplayed()
                ui.onNodeWithText("HTTP/3").performScrollTo().assertIsDisplayed()
                result.networkNote?.takeIf { it.isNotBlank() }?.let {
                    ui.onNode(hasText(it) and !hasClickAction()).performScrollTo().assertIsDisplayed()
                }
            } else {
                assertNull(result.coverage)
                assertTrue(result.issue.isNotBlank())
                ui.onNodeWithText("检测未完成", substring = true).performScrollTo().assertIsDisplayed()
                ui.onNodeWithText("重新检测").assertIsEnabled()
            }
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithContentDescription("切换会话").performClick()
            ui.onNodeWithContentDescription("返回").performClick()
            ui.activityRule.scenario.recreate()
            ui.onNodeWithText(result.summary).assertExists()
            ui.onNodeWithText("开始抓包").assertIsEnabled()
            ui.runOnIdle {
                assertSame(result, app.rootCheck)
                assertFalse(app.running)
                assertFalse(app.hasRootSession())
                assertNull(app.rootCoverage)
                assertEquals("", app.session)
                app.configure(Setup("tproxy", target = "dev.netlab"))
                assertNull(app.rootCheck)
            }
            ui.waitUntil(5_000) { app.rootCheck?.apps?.single == "dev.netlab" }
        } finally {
            ui.runOnIdle {
                app.session = session
                app.tab = tab
                app.configure(original)
            }
        }
    }

    @Test
    fun failedOrPendingProbeDoesNotInterceptCaptureStart() {
        val app = ui.activity.application as CapApp
        val reviewed = app.reviewedCapturePermissions
        val original = app.setup
        val session = app.session
        val tab = app.tab
        // A missing target produces a service error before any traffic can be intercepted.
        val missing = "dev.axiomcap.missing"
        try {
            ui.runOnIdle {
                check(!app.running)
                app.session = ""
                app.tab = WorkspaceTab.CAPTURE
                app.message = ""
                app.configure(Setup("tproxy", target = missing))
            }
            ui.waitUntil(30_000) { app.rootCheck?.issue?.isNotBlank() == true }
            val failed = app.rootCheck
            val review = app.needsCapturePermissionReview()
            ui.onNodeWithText("开始抓包").assertIsEnabled().performClick()
            if (review) {
                ui.waitUntil(5000) { ui.onAllNodesWithText("跳过并启动").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("本地 VPN 授权").assertDoesNotExist()
                ui.onNodeWithText("跳过并启动").performClick()
                assertTrue(app.reviewedCapturePermissions)
            }
            ui.onNodeWithText("抓包前检测").assertDoesNotExist()
            ui.waitUntil(8_000) { !app.busy && app.message.contains(missing) }
            ui.runOnIdle {
                assertSame(failed, app.rootCheck)
                app.message = ""
                app.configure(Setup("tproxy", target = "$missing.tile"))
                app.quickAction = "debug"
            }
            ui.waitUntil(8_000) { !app.busy && app.message.contains("$missing.tile") }
            ui.onNodeWithText("抓包权限").assertDoesNotExist()
            ui.onNodeWithText("抓包前检测").assertDoesNotExist()
            assertFalse(app.running)
        } finally {
            ui.runOnIdle {
                app.reviewedCapturePermissions = reviewed
                app.message = ""
                app.session = session
                app.tab = tab
                app.configure(original)
            }
        }
    }
}
