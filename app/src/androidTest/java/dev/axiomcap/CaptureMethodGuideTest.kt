package dev.axiomcap

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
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
                app.tab = WorkspaceTab.CAPTURE
                app.configure(manual)
            }
            ui.onNodeWithText("抓包方式").performClick()
            ui.onNodeWithText("设备信息").performScrollTo().performClick()
            ui.onNodeWithText("可用抓包方式").assertExists()
            ui.onNodeWithText("对比与建议").performScrollTo().performClick()
            ui.onNodeWithText("抓包方式对比").assertIsDisplayed()
            ui.onNodeWithText("已选 · eBPF 旁路").assertIsDisplayed()
            ui.onNodeWithText("底层方式").assertDoesNotExist()
            ui.onNodeWithText("开始抓包").assertDoesNotExist()
            checkCell("IPv6 TCP，Root 透明代理，启动检测")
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
                app.activated("debug", "guide_fixture", Backend.VPN.id)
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
                app.configure(original)
            }
        }
    }

    @Test
    fun onlyActiveRootCaptureShowsItsDetectedAddressFamilies() {
        val coverage = mutableStateOf(RootCoverage(tcp6 = false, udp4 = false, udp6 = true))
        val live = mutableStateOf(true)
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = theme) {
                    CaptureMethodGuide(Backend.ROOT_PROXY, live.value, coverage.value) {}
                }
            }
        }
        checkCell("IPv6 TCP，Root 透明代理，直连")
        checkCell("IPv4 UDP，Root 透明代理，直连")
        checkCell("IPv6 UDP，Root 透明代理，已转发")
        checkCell("HTTP/3，Root 透明代理，仅 IPv6")
        ui.runOnIdle { coverage.value = RootCoverage(true, false, false) }
        checkCell("HTTP/3，Root 透明代理，不可用")
        checkCell("DNS · TCP，Root 透明代理，支持")
        checkCell("DNS · UDP，Root 透明代理，不可用")
        ui.runOnIdle { live.value = false }
        checkCell("HTTP/3，Root 透明代理，需 UDP")
    }
}
