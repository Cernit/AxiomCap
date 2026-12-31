package dev.axiomcap

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureAppsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private val prefs get() = app.getSharedPreferences("workspace", 0)
    private lateinit var original: Setup
    private lateinit var groups: List<AppGroup>
    private val installed by lazy {
        app.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }.distinct().filter { it != app.packageName }.take(2).toSet()
    }

    @Before fun start() {
        ui.runOnIdle {
            original = app.setup
            groups = app.appGroups
            app.stop()
            app.newCapture()
            app.saveAppGroups(emptyList())
            app.configure(Setup())
        }
    }

    @After fun restore() {
        ui.runOnIdle {
            app.stop()
            app.newCapture()
            app.configure(original)
            app.saveAppGroups(groups)
        }
    }

    private fun tap(text: String) {
        ui.onNode(hasText(text) and hasClickAction()).performClick()
        // Explicit saves now wait for the preference commit on the IO dispatcher.
        val workspace = app.workspace
        ui.waitUntil(5000) { !workspace.saving }
    }
    private fun search(id: String) {
        ui.onNodeWithContentDescription("搜索应用名称、包名或 UID").performTextReplacement(id)
        ui.waitUntil(5000) { ui.onAllNodes(hasText(id) and isToggleable()).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun flingingPastLastAppKeepsPickerStill() {
        tap(uiText(R.string.change))
        tap(AppMode.INCLUDE.label)
        val rows = ui.onAllNodes(isToggleable() and hasAnyAncestor(hasScrollToIndexAction()))
        ui.waitUntil(5000) { rows.fetchSemanticsNodes().isNotEmpty() }
        val list = ui.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(app.launcherApps().count() - 1)
        val last = rows.onLast()
        val top = last.getUnclippedBoundsInRoot().top

        // Waiting for idle would miss a sheet that bounces back into place.
        ui.mainClock.autoAdvance = false
        try {
            list.performTouchInput { swipeUp(durationMillis = 100) }
            repeat(10) {
                ui.mainClock.advanceTimeByFrame()
                assertEquals(top, last.getUnclippedBoundsInRoot().top)
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun pickerCombinesSearchesAndReusesAGroupForExclusion() {
        assertEquals(2, installed.size)
        tap("更换")
        tap("指定应用")
        ui.onNodeWithText("确认选择").assertIsNotEnabled()
        for (id in installed) {
            search(id)
            ui.onNode(hasText(id) and isToggleable()).assertIsOff().performClick().assertIsOn()
        }
        // The action bar returns after the search keyboard finishes hiding.
        ui.waitUntil(5000) { ui.onNodeWithText("已选 2 个").isDisplayed() }
        ui.onNodeWithText("已选 2 个").assertIsDisplayed()
        ui.onNodeWithContentDescription("只看已选应用").performClick()
        for (id in installed) ui.onNode(hasText(id) and isToggleable()).assertIsOn()
        assertEquals(CaptureApps.All, app.setup.apps)
        tap("常用分组")
        ui.onNodeWithContentDescription("分组名称").performTextReplacement("  联调  ")
        tap("保存为分组")
        assertEquals(listOf(AppGroup("联调", installed)), AppGroup.read(prefs))
        tap("联调")
        tap("确认选择")
        val include = CaptureApps(AppMode.INCLUDE, installed)
        ui.onNodeWithText(include.summary).assertIsDisplayed()
        assertEquals(include, app.setup.apps)
        assertEquals(include, CaptureApps.read(prefs))
        assertEquals(include, CaptureApps.from(app.config("debug")))

        tap("更换")
        tap("排除应用")
        ui.onNodeWithText("已排除 2 个").assertIsDisplayed()
        tap("取消")
        assertEquals(include, CaptureApps.read(prefs))
        tap("更换")
        tap("清空")
        tap("排除应用")
        ui.onNodeWithText("确认选择").assertIsNotEnabled()
        tap("常用分组")
        tap("联调")
        for (id in installed) ui.onNode(hasText(id) and isToggleable()).assertIsOn()
        tap("确认选择")
        val exclude = CaptureApps(AppMode.EXCLUDE, installed)
        ui.onNodeWithText(exclude.summary).assertIsDisplayed()
        assertEquals(exclude, CaptureApps.read(prefs))
        assertEquals(exclude, CaptureApps.from(app.config("debug")))
        tap("更换")
        tap("全部应用")
        tap("确认选择")
        assertEquals(CaptureApps.All, CaptureApps.read(prefs))
        assertFalse(app.config("debug").has("Apps"))
    }

    @Test fun groupEditsDoNotChangeConfirmedScope() {
        val originalApps = CaptureApps(AppMode.INCLUDE, installed)
        ui.runOnIdle {
            app.configure(Setup(apps = originalApps))
            app.saveAppGroups(listOf(AppGroup("旧分组", setOf(installed.first()))))
        }
        tap("更换")
        tap("常用分组")
        ui.onNodeWithContentDescription("编辑分组 旧分组").performScrollTo().performClick()
        tap("更新成员")
        ui.onNode(hasText("取消") and hasAnySibling(hasText("更新"))).performClick()
        assertEquals(setOf(installed.first()), app.appGroups.single().packages)
        ui.onNodeWithContentDescription("分组名称").performTextReplacement("测试")
        tap("确认改名")
        assertEquals("测试", app.appGroups.single().name)
        ui.onNodeWithContentDescription("分组名称").performTextReplacement("测试")
        tap("更新分组")
        tap("更新")
        assertEquals(listOf(AppGroup("测试", installed)), AppGroup.read(prefs))
        ui.onNodeWithContentDescription("删除分组 测试").performScrollTo().performClick()
        tap("删除")
        assertTrue(AppGroup.read(prefs).isEmpty())
        assertEquals(originalApps, app.setup.apps)
        assertEquals(originalApps, CaptureApps.read(prefs))
    }

    @Test fun unavailableMembersCannotSilentlyWidenCapture() {
        val missing = "dev.test.uninstalled"
        val initial = CaptureApps(AppMode.EXCLUDE, setOf(missing, installed.first()))
        ui.runOnIdle { app.configure(Setup(apps = initial)) }
        tap("更换")
        ui.waitUntil(5000) { ui.onAllNodesWithText("移除").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("确认选择").assertIsNotEnabled()
        tap("移除")
        ui.onNodeWithText("确认选择").assertIsEnabled()
        tap("确认选择")
        assertEquals(CaptureApps(AppMode.EXCLUDE, setOf(installed.first())), app.setup.apps)
        val previous = app.session
        ui.runOnIdle {
            // The service must reject the entire selection before touching a backend.
            app.configure(Setup("tproxy", initial))
            app.capture.start()
        }
        ui.waitUntil(8000) { !app.busy }
        assertFalse(app.running)
        assertEquals(previous, app.session)
        assertFalse(app.hasRootSession())
        assertTrue(app.message.contains(missing))
    }

    @Test fun legacySettingsAndInvalidScopes() {
        val local = app.getSharedPreferences("appScopeTest", 0)
        try {
            local.edit { clear(); putString("target", "dev.old") }
            assertEquals(CaptureApps.forTarget("dev.old"), CaptureApps.read(local))
            local.edit { putString("target", "") }
            assertEquals(CaptureApps.All, CaptureApps.read(local))
            for (malformed in listOf("bad json", "{}", """{"Mode":"exclude","Packages":[]}""",
                """{"Mode":"exclude","Packages":[null]}""",
                """{"Mode":"exclude","Packages":["dev.a","dev.a"]}""",
                """{"Mode":"include","Packages":["com.sample:worker"]}""",
                """{"Mode":"include","Packages":["dev.axiomcap"]}""")) {
                local.edit { putString("captureApps", malformed) }
                assertFalse(CaptureApps.read(local).ready)
            }
            local.edit { putString("appGroups", """[{},{"Name":"保留","Packages":["dev.b"]}]""") }
            assertEquals(listOf(AppGroup("保留", setOf("dev.b"))), AppGroup.read(local))
        } finally {
            local.edit { clear() }
        }
    }

    @Test fun rulesAndSessionScopeStayIndependentFromGroupEdits() {
        val set = setOf("dev.a", "dev.b")
        val apps = CaptureApps(AppMode.INCLUDE, set)
        val breakpoint = json("Action" to "request", "Enabled" to true)
        ui.runOnIdle {
            app.configure(Setup("tproxy", apps))
            assertEquals("等待抓包", app.applicability(breakpoint.put("App", "dev.a")))
            assertEquals("不在应用范围", app.applicability(breakpoint.put("App", "dev.c")))
            val exclude = CaptureApps(AppMode.EXCLUDE, set)
            app.configure(Setup("tproxy", exclude))
            assertEquals("不在应用范围", app.applicability(breakpoint.put("App", "dev.b")))
            assertEquals("等待抓包", app.applicability(breakpoint.put("App", "dev.c")))
            assertEquals("等待抓包", app.applicability(breakpoint.put("App", "")))
            app.activated("scope_fixture")
            app.saveAppGroups(listOf(AppGroup("改动", setOf("dev.c"))))
            val limits = app.recordingOptions
            val next = if (limits == RecordingOptions()) RecordingOptions(32, 64) else RecordingOptions()
            try {
                app.workspace.save(json("target" to apps.selection(), "recording" to next.limits()))
                assertEquals(apps, app.setup.apps)
                assertEquals(next, app.recordingOptions)
                val active = app.config("debug").getJSONObject("Recording")
                assertEquals(limits.budgetMiB, active.getInt("BudgetMiB"))
                assertEquals(limits.bodyKiB, active.getInt("BodyKiB"))
            } finally {
                app.setRecordingLimits(limits)
            }
            assertEquals(exclude, app.captureSetup.apps)
            assertEquals(exclude, CaptureApps.from(app.config("debug")))
        }
    }
}
