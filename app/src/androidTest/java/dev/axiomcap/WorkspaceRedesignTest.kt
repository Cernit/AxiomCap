package dev.axiomcap

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import org.json.JSONArray
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class WorkspaceRedesignTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>(effectContext = StandardTestDispatcher())
    private lateinit var app: CapApp
    private lateinit var restore: () -> Unit
    private val imported = mutableSetOf<String>()
    private val documents = mutableListOf<File>()

    @Before fun prepare() {
        app = ui.activity.application as CapApp
        ui.runOnIdle {
            val theme = app.appearance
            val tab = app.tab
            val analysis = app.analysisTab
            val timeline = app.timelineMode
            val tools = app.toolsTab
            val rules = app.ruleTab
            val recent = app.recentFeatures
            val history = app.personalSession
            restore = {
                app.selected = ""
                app.book.select(history)
                app.analysisTab = analysis
                app.timelineMode = timeline
                app.toolsTab = tools
                app.ruleTab = rules
                app.recentFeatures = recent
                app.tab = tab
                app.setAppearance(theme)
            }
            app.tab = WorkspaceTab.CAPTURE
            app.toolsTab = ToolsTab.BOX
            app.analysisTab = AnalysisTab.SITES
            app.timelineMode = false
            app.book.followCapture()
            app.selected = ""
        }
    }

    @After fun clean() {
        documents.forEach { it.delete() }
        ui.runOnIdle {
            restore()
            imported.forEach(app::remove)
        }
        ui.waitUntil(5000) { app.rows.none { it.str("Session") in imported } }
    }

    private fun waitFor(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        try {
            ui.waitUntil(8000) { ui.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Missing ${matcher.description}", timeout)
        }
        return ui.onNode(matcher)
    }

    private fun label(text: String) = waitFor(hasText(text))
    private fun tap(text: String) { label(text).performClick() }
    private fun icon(text: String) = waitFor(hasContentDescription(text))
    private fun tab(text: String) = waitFor(hasText(text) and isSelectable())

    private fun pickDocument(action: String, file: File?) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val filter = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("*/*")
        }
        val result = if (file == null) Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            else Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
        val picker = instrumentation.addMonitor(filter, result, true)
        try {
            tap(action)
            ui.waitUntil(5000) { picker.hits == 1 }
        } finally {
            instrumentation.removeMonitor(picker)
        }
    }

    private fun pickSample(sample: SessionSample): File {
        val file = File.createTempFile("picked", "." + sample.asset.substringAfterLast('.'), app.cacheDir)
        documents += file
        file.writeBytes(app.assets.open("samples/${sample.asset}").use { it.readBytes() })
        pickDocument("选择 ${sample.format.name} 文件", file)
        label("导入预览")
        return file
    }

    private fun sample() {
        val id = app.importShopFixture()
        imported.add(id)
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.imported(id)
        }
        label("分析此会话")
    }

    @Test fun homeSeparatesHttpsAndPinningFromOtherSettings() {
        val setup = app.setup
        try {
            ui.runOnIdle {
                app.configure(Setup("vpn"))
                app.unpin.setPreviewState(UnpinStatus(state = UnpinModuleState.NOT_INSTALLED))
            }
            label("HTTPS 解析").performScrollTo().performClick()
            label("HTTPS 解析范围").assertIsDisplayed()
            label("导出抓包证书")
            ui.onNodeWithText("导出证书固定绕过模块").assertDoesNotExist()
            icon("关闭").performClick()

            label("证书固定绕过").performScrollTo().performClick()
            label("Zygisk 模块").assertIsDisplayed()
            label("导出证书固定绕过模块").assertIsEnabled()
            ui.onNodeWithText("HTTPS 解析范围").assertDoesNotExist()
            ui.onNodeWithText("导出抓包证书").assertDoesNotExist()
            icon("关闭").performClick()

            label("其他设置").performScrollTo().performClick()
            label("记录存储").assertIsDisplayed()
            icon("关闭").performClick()
            ui.runOnIdle { app.configure(Setup("ecapture")) }
            label("eCapture")
            ui.onNodeWithText("HTTPS 解析").assertDoesNotExist()
            ui.onNodeWithText("证书固定绕过").assertDoesNotExist()
        } finally {
            ui.runOnIdle {
                app.unpin.clearPreviewState()
                app.configure(setup)
            }
        }
    }

    @Test fun captureHeaderShowsReadOnlySessionAndTargetDetails() {
        val previous = app.session
        val mode = app.mode
        val setup = app.captureSetup
        val started = app.started
        val dropped = app.dropped
        val targets = CaptureApps(AppMode.INCLUDE, setOf("dev.netlab", "dev.example"))
        try {
            ui.runOnIdle {
                app.session = "preview-session"
                app.captureSetup = Setup(apps = targets)
                app.started = System.currentTimeMillis()
                app.dropped = 17
                app.mode = "debug"
            }
            ui.onAllNodesWithText(targets.summary).onLast().performClick()
            label("本次抓包")
            listOf("抓包方式", "HTTPS", "抓包时长", "记录总数").forEach { label(it).assertHasNoClickAction() }
            label("17 条").assertIsDisplayed()
            for (action in listOf("导入记录", "导出当前列表", "时间标记", "抓包诊断", "打开目标", "其他设置", "停止并新建抓包")) {
                ui.onNodeWithText(action).assertDoesNotExist()
            }
            ui.onAllNodesWithText(targets.summary).onLast().performClick()
            targets.packages.forEach { ui.onAllNodesWithText(it).onFirst().assertHasNoClickAction() }
            ui.onNode(hasText("打开目标应用") and hasAnyAncestor(isDialog())).assertDoesNotExist()
            Espresso.pressBack()
            label("本次抓包")
            icon("关闭").performClick()
            label("打标记").assertHasClickAction()
            icon("更多操作").performClick()
            ui.onNode(hasText("打开目标应用") and hasAnyAncestor(isDialog())).performClick()
            targets.packages.forEach { ui.onAllNodesWithText(it).onFirst().assertHasClickAction() }
            icon("关闭").performClick()
            icon("其他设置").performClick()
            label("HTTPS 解析").assertHasClickAction()
            label("证书固定绕过").assertHasClickAction()
        } finally {
            ui.runOnIdle {
                app.mode = mode
                app.session = previous
                app.captureSetup = setup
                app.started = started
                app.dropped = dropped
            }
        }
    }

    @Test fun quickLoadsSkipProgressAndEachNewLoadGetsItsOwnDelay() {
        val loading = mutableStateOf(false)
        ui.runOnUiThread {
            ui.activity.setContent {
                WorkspaceTheme(Appearance.LIGHT) {
                    Column { if (loading.value) LoadingProgress { Label("正在加载") } }
                }
            }
        }
        ui.waitForIdle()
        val bar = ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
        val label = ui.onNodeWithText("正在加载")
        fun setLoading(value: Boolean) {
            ui.runOnUiThread { loading.value = value }
            ui.mainClock.advanceTimeByFrame()
        }
        ui.mainClock.autoAdvance = false
        try {
            setLoading(true)
            ui.mainClock.advanceTimeBy(100)
            bar.assertDoesNotExist()
            label.assertDoesNotExist()
            setLoading(false)
            setLoading(true)
            ui.mainClock.advanceTimeBy(100)
            bar.assertDoesNotExist()
            ui.mainClock.advanceTimeBy(150)
            bar.assertIsDisplayed()
            label.assertIsDisplayed()
            setLoading(false)
            bar.assertDoesNotExist()
            label.assertDoesNotExist()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun relaunchFromIconDismissesRulesAndReturnsToTheCurrentRecords() {
        sample()
        val session = app.personalSession
        tab("规则").performClick()
        tap("改写")
        icon("更多操作").performClick()
        label("主题").assertIsDisplayed()
        ui.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(
                activity, Intent.makeMainActivity(activity.componentName),
            )
        }
        label("分析此会话").assertIsDisplayed()
        tab("抓包").assertIsSelected()
        ui.onNodeWithText("主题").assertDoesNotExist()
        ui.runOnIdle { assertEquals(session, app.personalSession) }
    }

    @Test fun everyWorkspaceHasThemeAndKeepsSelectedTabAcrossRecreation() {
        for (name in listOf("抓包", "分析", "重发", "规则", "工具")) {
            tab(name).performClick().assertIsSelected()
            icon("更多操作").performClick()
            label("开源许可").assertHasClickAction()
            label("主题").assertIsDisplayed()
            if (name == "工具") {
                tap("深色")
                ui.activityRule.scenario.recreate()
                tab("深色").assertIsSelected()
                assertEquals("DARK", app.getSharedPreferences("workspace", Context.MODE_PRIVATE)
                    .getString("appearance", ""))
                waitFor(hasText("跟随系统") and hasAnyAncestor(hasTestTag("theme"))).performClick()
                ui.runOnIdle { assertEquals(Appearance.SYSTEM, app.appearance) }
            }
            icon("关闭").performClick()
            tab(name).assertIsSelected()
        }
    }

    @Test fun openSourceNoticesCoverThePackagedRuntime() {
        val files = app.assets.list("notices")!!.toList()
        val modules = app.assets.open("open-source-modules.txt").bufferedReader().use { it.readLines() }
        val projects = openSourceProjects(files, modules)
        assertEquals(files.toSet(), projects.map { it.notice }.toSet())
        assertEquals(projects.size, projects.distinctBy { it.name }.size)
        assertEquals(modules.sorted(), projects.flatMap { it.modules }.sorted())
        assertTrue(modules.any { it.startsWith("androidx.compose.ui:ui-android:") })
        assertTrue(modules.any { it.startsWith("gvisor.dev/gvisor:") })
        assertTrue(modules.none { it.contains("junit") || it.startsWith("androidx.test") })
        for (project in projects) {
            if ('@' in project.notice && project.modules.isNotEmpty()) {
                assertEquals(project.notice, project.notice.substringAfter('@').removeSuffix(".txt"), project.version)
            }
            val raw = app.assets.open("notices/${project.notice}").bufferedReader().use { it.readText() }
            assertTrue(project.name, raw.isNotBlank())
            val spaces = Regex("\\s+")
            assertEquals(project.name, raw.trim().replace(spaces, " "), reflowNotice(raw).replace(spaces, " "))
        }
    }

    @Test fun openSourceSearchAndLicenseSurviveRecreationAndBack() {
        icon("切换会话").performClick()
        icon("更多操作").performClick()
        tap("找功能")
        icon("搜索功能").performTextReplacement("开源组件")
        tap("开源许可")
        icon("搜索开源组件").performTextReplacement("no-such-project")
        label("没有匹配的项目")
        tap("查看全部项目")
        icon("搜索开源组件").performTextReplacement("cole bemis")
        tap("Lucide")
        waitFor(hasText("Copyright (c) 2013-present Cole Bemis", substring = true))
        icon("复制许可原文").assertIsEnabled()
        ui.activityRule.scenario.recreate()
        waitFor(hasText("ISC License", substring = true))
        Espresso.pressBack()
        icon("搜索开源组件").assertTextContains("cole bemis")
        label("Lucide").assertIsDisplayed()
        icon("搜索开源组件").performTextReplacement("androidx.compose.ui:ui-android")
        tap("Jetpack Compose")
        tap("依赖模块")
        waitFor(hasText("androidx.compose.ui:ui-android:", substring = true))
        icon("返回").performClick()
        Espresso.pressBack()
        label("历史会话").assertIsDisplayed()
    }

    @Test fun openSourceListKeepsItsPlaceWhenReturningFromAProject() {
        icon("更多操作").performClick()
        tap("开源许可")
        ui.onNodeWithText("感谢每一位开源贡献者").assertDoesNotExist()
        waitFor(hasScrollToIndexAction()).performScrollToNode(hasText("eCapture"))
        label("eCapture").performScrollTo().performClick()
        label("许可原文")
        ui.activityRule.scenario.recreate()
        label("许可原文")
        icon("返回").performClick()
        label("eCapture").assertIsDisplayed()
        ui.activityRule.scenario.recreate()
        label("eCapture").assertIsDisplayed()
        Espresso.pressBack()
        tab("抓包").assertIsSelected()
    }

    @Test fun openSourceLargeTextKeepsTheOriginalAndWorksWithoutABrowser() {
        var copied: String? = null
        val unavailable = object : UriHandler {
            override fun openUri(uri: String) = throw IllegalArgumentException("No browser")
        }
        ui.runOnUiThread {
            ui.activity.setContent {
                val clipboard = object : Clipboard by LocalClipboard.current {
                    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                        copied = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
                    }
                }
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.6f),
                    LocalClipboard provides clipboard,
                    LocalUriHandler provides unavailable,
                ) {
                    WorkspaceTheme(Appearance.DARK) {
                        Box(Modifier.width(320.dp)) { OpenSourcePage {} }
                    }
                }
            }
        }
        icon("搜索开源组件").performTextReplacement("Material Apache 2.0")
        waitFor(hasText("Material 3") and hasText("\nApache-2.0", substring = true)).assertIsDisplayed()
        tap("Material 3")
        label("许可原文")
        icon("复制许可原文").performClick()
        val original = app.assets.open("notices/Apache-2.0.txt").bufferedReader().use { it.readText() }
        ui.runOnIdle { assertEquals(original, copied) }
        val site = "github.com/androidx/androidx/tree/androidx-main/compose/material3"
        label(site).performScrollTo().performClick()
        icon("复制项目地址").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("https://$site", copied) }
    }

    @Test fun finderResolvesAliasesAndOpensTheCorrectRuleTab() {
        assertEquals(Feature.WEAK, findFeatures("我想设置一下弱网").first())
        assertEquals(Feature.WEAK, findFeatures("RUOWANG").first())
        assertEquals(Feature.RANK, findFeatures("慢请求").first())
        assertEquals(Feature.REWRITES, findFeatures("阻断").first())
        assertEquals(Feature.REWRITES, findFeatures("本次拦截").first())
        assertEquals(Feature.HTTPS, findFeatures("证书安装").first())
        assertTrue(Feature.IMPORT in findFeatures("导入"))
        assertEquals(Feature.PRACTICE, findFeatures("商城分析练习").first())
        assertFalse(Feature.IMPORT in findFeatures("示例"))
        assertTrue(findFeatures("no such tool").isEmpty())
        icon("切换会话").performClick()
        icon("更多操作").performClick()
        tap("找功能")
        icon("搜索功能").performTextReplacement("gaibao")
        label(Feature.QUICK.location)
        icon("搜索功能").performTextReplacement("duandian")
        tap("断点规则")
        tab("规则").assertIsSelected()
        tab("断点").assertIsSelected()
        ui.runOnIdle { assertEquals(Feature.BREAKPOINTS, app.recentFeatures.first()) }
    }

    @Test fun importPreviewDoesNotCreateASessionUntilConfirmed() {
        val before = ui.runOnIdle { app.rows.map { it.str("ID") } }
        icon("切换会话").performClick()
        tap("导入")
        tab("HAR 1.2").assertIsSelected()
        ui.onNodeWithText("导入预览").assertDoesNotExist()
        ui.onNodeWithText("重新预览").assertDoesNotExist()
        ui.onNode(hasText("示例", substring = true) and hasAnyAncestor(isDialog())).assertDoesNotExist()
        pickDocument("选择 HAR 文件", null)
        ui.onNodeWithText("导入预览").assertDoesNotExist()
        pickSample(SessionSample.STOCK)
        label("导入 6 条记录").assertIsEnabled()
        label("2 个")
        label("异常记录")
        icon("关闭").performClick()
        ui.runOnIdle { assertEquals(before, app.rows.map { it.str("ID") }) }
        tap("导入")
        pickSample(SessionSample.STOCK)
        tap("导入 6 条记录")
        ui.waitUntil(5000) { app.personalSession.isNotEmpty() }
        imported.add(app.personalSession)
        label("分析此会话")
        ui.runOnIdle {
            assertEquals(6, app.viewedRows.size)
            assertTrue(app.viewedRows.all { it.str("Source") == HAR_SOURCE })
            assertEquals(1, app.saved.count { it.session == app.personalSession })
            assertNull(app.practice)
        }
        icon("切换会话").performClick()
        tab("已导入").performClick().assertIsSelected()
        fun checkImported() {
            waitFor(hasText("HAR 导入", substring = true)).assertIsDisplayed()
            ui.onNodeWithText("内置示例").assertDoesNotExist()
        }
        checkImported()
        icon("筛选会话").performClick()
        ui.onNodeWithText("恢复内置示例").assertDoesNotExist()
        icon("按最早时间排序").performClick()
        icon("关闭").performClick()
        checkImported()
    }

    @Test fun largeImportSeparatesSavedRowsFromTheWorkingSet() {
        val file = File.createTempFile("picked", ".axcap", app.cacheDir)
        documents += file
        file.bufferedWriter().use { out ->
            out.write("""{"Version":1,"Rows":[""")
            repeat(520) { i ->
                if (i > 0) out.write(",")
                out.write("""{"ID":"r$i","Session":"s","At":${1700000000000L + i},"Host":"saved.test","Path":"/item/$i","Protocol":"HTTP/1.1","Method":"GET","Request":{"Method":"GET","URL":"http://saved.test/item/$i"}}""")
            }
            out.write("]}")
        }
        icon("切换会话").performClick()
        tap("导入")
        tab("JSON").performClick()
        pickDocument("选择 JSON 文件", file)
        waitFor(hasText("将保存全部 520 条记录，最近 500 条会载入内存", substring = true))
        tap("导入 520 条记录")
        ui.waitUntil(8000) { app.personalSession.isNotEmpty() }
        imported.add(app.personalSession)
        ui.waitUntil(15000) { app.currentWindow?.page?.count == 520 }
        ui.runOnIdle {
            assertEquals(500, app.viewedRows.size)
            assertTrue(app.viewedRows.none { it.str("Path") == "/item/0" })
        }
        icon("排序").performClick()
        tap("最早在前")
        label("/item/0").performClick()
        label("1/520")
        icon("返回").performClick()
    }

    @Test fun deleteRechecksTheReviewedSessionAndOnlyForgetsItOnSuccess() {
        sample()
        val session = imported.single()
        val record = app.viewedRows.first().str("ID")
        val root = app.recordings.root
        val directory = File(root, session)
        icon("切换会话").performClick()
        icon("搜索会话、主机或备注").performTextReplacement(session)
        fun review() {
            icon("会话操作").performClick()
            tap("删除")
            label("删除会话？")
            waitFor(hasText("工作集 6 条，存档 6 条。", substring = true))
        }
        fun receipts() = Bridge.invoke("remoteStatus").getJSONArray("audit").objects().filter {
            it.str("sessionId") == session && it.str("client") == "android" && it.str("action") == "session_delete"
        }
        review()
        tap("取消")
        assertTrue(receipts().isEmpty())
        review()
        runBlocking { annotateSelection(session, listOf(localDetail(record)), "red", "require a new review") }
        tap("删除")
        ui.waitUntil(5000) { receipts().size == 1 }
        assertEquals("revision_conflict", receipts().single().str("error"))
        assertTrue(directory.exists())
        assertEquals("require a new review", localDetail(record).str("Comment"))
        review()
        tap("删除")
        label("没有匹配的会话")
        assertFalse(directory.exists())
        ui.runOnIdle {
            assertTrue(app.rows.none { it.str("Session") == session })
            assertTrue(app.saved.none { it.session == session })
        }
        val id = receipts().single { it.str("state") == "succeeded" }.getString("operationId")
        assertEquals("succeeded", localOperation(id).str("state"))
        assertEquals("succeeded", Bridge.invoke("sessionDelete", "Path" to root, "Session" to session, "Token" to id).str("state"))
        assertEquals(2, receipts().size)
        imported.remove(session)
    }

    @Test fun switchingFormatsOrPickingAnInvalidFileClearsThePreview() {
        icon("切换会话").performClick()
        tap("导入")
        val file = pickSample(SessionSample.STOCK)
        label("导入 6 条记录")
        tab("JSON").performClick()
        label("选择 JSON 文件")
        ui.onNodeWithText("导入预览").assertDoesNotExist()
        ui.onNode(hasText("示例", substring = true) and hasAnyAncestor(isDialog())).assertDoesNotExist()
        ui.onNodeWithText("导入 6 条记录").assertDoesNotExist()
        pickSample(SessionSample.NETLAB)
        label("导入 7 条记录")
        pickDocument("重新选择文件", file)
        label("重新预览").assertIsEnabled()
        ui.onNodeWithText("导入预览").assertDoesNotExist()
        ui.onNodeWithText("导入 7 条记录").assertDoesNotExist()
        file.writeBytes(app.assets.open("samples/netlab.axcap").use { it.readBytes() })
        tap("重新预览")
        label("导入 7 条记录").assertIsEnabled()
        icon("关闭").performClick()
    }

    @Test fun singleHttpImportIsSeparateFromSessionPreviews() {
        icon("切换会话").performClick()
        tap("导入")
        label("选择 HAR 文件")
        label("导入单条 HTTP 报文").performScrollTo().performClick()
        label("选择明文文件").assertIsEnabled()
        tab("HTTPS").assertIsSelected()
        tab("HTTP").performClick().assertIsSelected()
        tap("返回")
        label("选择 HAR 文件").assertHasClickAction()
        icon("关闭").performClick()
        ui.onNodeWithText("导入预览").assertDoesNotExist()
    }

    @Test fun plainHttpPickerRechecksFileAndSchemeBeforePublishing() {
        val before = ui.runOnIdle { app.rows.map { it.str("ID") } }
        val source = File.createTempFile("single", ".http", app.cacheDir)
        fun write(path: String) = source.writeBytes(
            "POST /$path HTTP/1.1\r\nHost: preview.test\r\nContent-Length: 2\r\n\r\n".toByteArray() +
                byteArrayOf(0, -1))
        try {
            write("first")
            icon("切换会话").performClick()
            tap("导入")
            label("选择 HAR 文件")
            label("导入单条 HTTP 报文").performScrollTo().performClick()
            pickDocument("选择明文文件", source)
            label("POST · preview.test")
            label("确认导入这条报文").assertIsEnabled()
            tab("HTTP").performClick().assertIsSelected()
            label("确认导入这条报文").assertIsEnabled()
            ui.runOnIdle { assertEquals(before, app.rows.map { it.str("ID") }) }
            write("other")
            tap("确认导入这条报文")
            label(mutationMessage("revision_conflict"))
            ui.runOnIdle { assertEquals(before, app.rows.map { it.str("ID") }) }
            label("重新预览").performScrollTo().performClick()
            tap("确认导入这条报文")
            ui.waitUntil(8000) { app.selected.isNotEmpty() && app.personalSession.isNotEmpty() }
            val session = app.personalSession
            imported += session
            val row = localDetail(app.selected)
            assertEquals(session, row.str("Session"))
            assertEquals("离线明文", row.str("Source"))
            assertEquals("http://preview.test/other", row.getJSONObject("Request").str("URL"))
            assertArrayEquals(byteArrayOf(0, -1), row.getJSONObject("Request").body())
            ui.runOnIdle { assertEquals(1, app.rows.count { it.str("Session") == session }) }
        } finally {
            source.delete()
        }
    }

    @Test fun nativeImportRestoresMessagesMarkersAndVersionsButNeverLiveActions() {
        val before = ui.runOnIdle { app.rows.map { it.str("ID") } }
        icon("切换会话").performClick()
        tap("导入")
        label("选择 HAR 文件")
        tab("JSON").performClick()
        label("选择 JSON 文件")
        ui.onNodeWithText("netlab.axcap").assertDoesNotExist()
        ui.onNodeWithText("导入预览").assertDoesNotExist()
        pickSample(SessionSample.NETLAB)
        label("导入 7 条记录").assertIsEnabled()
        ui.activityRule.scenario.recreate()
        tab("JSON").assertIsSelected()
        ui.runOnIdle { assertEquals(before, app.rows.map { it.str("ID") }) }
        tap("导入 7 条记录")
        ui.waitUntil(8000) { app.personalSession.isNotEmpty() }
        imported.add(app.personalSession)
        label("分析此会话")
        ui.runOnIdle {
            assertEquals(7, app.viewedRows.size)
            assertTrue(app.viewedRows.all {
                it.str("Source") == JSON_SOURCE && it.optBoolean("ReadOnly") && !it.optBoolean("CanReplay") && !it.ticket()
            })
            assertEquals(listOf("查看库存", "订阅库存变化"), app.viewedMoments.map { it.label })
            assertEquals(2, app.viewedRows.sumOf { it.optInt("MessageCount") })
            app.selected = app.viewedRows.single { it.str("Highlight") == "purple" }.str("ID")
        }
        label("修改版已交付")
        tap("记录详情")
        label("导入记录只读，不支持重放或断点")
        tap("上游响应")
        tab("实际交付").performClick().assertIsSelected()
        tap("概览")
        label("原始来源")
        ui.onNodeWithText("旁路只读", substring = true).assertDoesNotExist()
        icon("更多操作").performClick()
        label("导出记录")
        ui.onNodeWithText("重放完整请求副本").assertDoesNotExist()
        ui.onNodeWithText("快速改包").assertDoesNotExist()
        Espresso.pressBack()
        Espresso.pressBack()
        icon("导出").performClick()
        tab("JSON").assertIsSelected()
        label("7 条记录")
        tab(".axcap").assertIsSelected()
        tab(".json").performClick().assertIsSelected()
        icon("包含正文").assertIsOn()
        icon("包含备注").assertIsOn()
        icon("包含请求 URL 查询串").assertIsOn()
        ui.onNodeWithContentDescription("遮盖敏感头").assertDoesNotExist()
        label("包含备注和时间标记")
        tab("HAR 1.2").performClick()
        waitFor(hasText("6 条 HTTP 记录 · 跳过 1 条", substring = true))
        tap("取消")
        icon("切换会话").performClick()
        tab("已导入").performClick()
        waitFor(hasText("JSON 导入", substring = true))
    }

    @Test fun openingTheSameSessionFromTheManagerPreservesItsListAndFilters() {
        sample()
        val id = app.personalSession
        tab("异常").performClick()
        icon("搜索当前会话记录").performTextReplacement("try again")
        Espresso.closeSoftKeyboard()
        ui.waitUntil(5000) { app.inlineResults != null && app.filteredRows.size == 1 }
        ui.runOnIdle { app.filter = app.filter.copy(methods = setOf("GET"), order = RowOrder.DURATION) }
        tap("503")
        label("请求详情")
        Espresso.pressBack()
        tab("异常").assertIsSelected()
        ui.runOnIdle {
            assertEquals("try again", app.filter.query)
            assertEquals(RowOrder.DURATION, app.filter.order)
            assertEquals(503, app.filteredRows.single().clientCode())
        }
        icon("切换会话").performClick()
        tab("已导入").performClick()
        waitFor(hasText("HAR · 2 个主机") and hasClickAction()).performClick()
        label("分析此会话")
        tab("异常").assertIsSelected()
        ui.runOnIdle {
            assertEquals(id, app.personalSession)
            assertEquals("try again", app.filter.query)
            assertEquals(RowOrder.DURATION, app.filter.order)
            assertEquals(setOf("GET"), app.filter.methods)
            assertEquals(503, app.filteredRows.single().clientCode())
        }
    }

    @Test fun reselectingTheCurrentCapturePreservesPauseAndFilter() {
        sample()
        val id = app.personalSession
        val previous = app.session
        val mode = app.mode
        val frozen = app.frozenIds
        val pausedRows = setOf(app.viewedRows.single { it.clientCode() == 503 }.str("ID"))
        val start = app.viewedRows.minOf { it.optLong("At") }
        val captureFilter = RecordFilter(query = "items", status = 5)
        try {
            ui.runOnIdle {
                app.book.followCapture()
                app.session = id
                app.mode = "debug"
                app.frozenIds = pausedRows
                app.moments[id] = listOf(CaptureMoment("first", "开始", start))
                app.tab = WorkspaceTab.CAPTURE
                app.filter = captureFilter
                app.category = 3
            }
            icon("切换会话").performClick()
            waitFor(hasText("HAR · 2 个主机") and hasClickAction()).performClick()
            ui.waitUntil(5000) { app.tab == WorkspaceTab.CAPTURE }
            tab("分析").performClick()
            ui.runOnIdle {
                assertEquals(id, app.personalSession)
                assertEquals(pausedRows, app.frozenIds)
                assertEquals(6, app.viewedRows.size)
            }
            tab("抓包").performClick()
            tab("异常").assertIsSelected()
            ui.runOnIdle {
                assertEquals(captureFilter, app.filter)
                assertEquals(pausedRows, app.visibleSource.map { it.str("ID") }.toSet())
            }
        } finally {
            ui.runOnIdle {
                app.frozenIds = frozen
                app.mode = mode
                app.session = previous
            }
        }
    }

    @Test fun retryComparisonLetsMeChooseQueryVariantsAndReturnToOnlyTheFailedRequest() {
        sample()
        tab("异常").performClick()
        tap("503")
        label("导入记录只读，不支持重放或断点")
        tap("对比同类请求")
        label("选择记录 B")
        tab("同类请求").assertIsSelected()
        label("910 ms")
        label("164 ms")
        ui.onNodeWithText("/v2/cart/preview").assertDoesNotExist()
        tab("当前会话").performClick()
        label("/v2/cart/preview")
        ui.activityRule.scenario.recreate()
        tab("当前会话").assertIsSelected()
        Espresso.pressBack()
        label("对比同类请求")
        tap("对比同类请求")
        tab("同类请求").assertIsSelected()
        icon("仅看后续同目标请求").performClick()
        label("含查询串的目标相同且开始时间更晚，不能据此认定为业务重试。")
        ui.onNodeWithText("164 ms").assertDoesNotExist()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("254 ms"))
        tap("254 ms")
        label("减少 656 ms")
        icon("交换").performClick()
        label("增加 656 ms")
        ui.activityRule.scenario.recreate()
        label("增加 656 ms")
        tap("完成")
        label("对比同类请求")
        Espresso.pressBack()
        tab("异常").assertIsSelected()
        ui.runOnIdle { assertEquals(503, app.filteredRows.single().clientCode()) }
    }

    @Test fun comparisonMatchesAnExactRouteAndExcludesPendingOrUnrelatedRecords() {
        fun request(id: String, path: String = "/items?tag=one") = json(
            "ID" to id, "Session" to "shop", "Method" to "GET", "Path" to path,
            "Origin" to "https://shop.example.test", "Host" to "shop.example.test", "Port" to 443,
        )
        val current = request("current")
        val rows = listOf(
            current, request("retry"), request("query", "/items?page=2"), request("plain", "/items"),
            request("other", "/items/"), request("escaped", "/%69tems"), request("prefix", "/items/1"),
            request("domain").put("Origin", "https://other.example.test"),
            request("port").put("Origin", "https://shop.example.test:8443"),
            request("method").put("Method", "POST"), request("session").put("Session", "old"),
            request("pending").put("Ticket", "waiting"), request("replay").put("Parent", "retry"),
        )
        assertEquals(listOf("retry", "query", "plain"), relatedRequests(current, rows).map { it.str("ID") })
        assertTrue(relatedRequests(current, listOf(current)).isEmpty())
    }

    @Test fun importedBreakpointIsHistoricalAndCannotActivateALocalRuleOrTicket() {
        val source = Json(app.assets.open("samples/netlab.axcap").bufferedReader().use { it.readText() })
        val row = source.getJSONArray("Rows").getJSONObject(1)
        val hit = json("ID" to "original-rule", "Action" to "response", "Name" to "库存响应")
        row.put("Ticket", "original-ticket").put("Deadline", 9999999999999L)
            .put("State", "等待响应").put("Hits", JSONArray().put(hit)).put("CanReplay", true)
        val id = importFixture(app.recordings.root, "json", source.toString().toByteArray().pluginData()).getString("sessionId")
        imported.add(id)
        runBlocking(Dispatchers.Main) { app.refresh() }
        ui.runOnIdle {
            val original = app.rows.single { it.str("Session") == id && it.hits().isNotEmpty() }
            assertEquals("库存响应", original.hits().single().str("Name"))
            assertEquals("导出时未完成", original.str("State"))
            assertTrue(original.optBoolean("Partial"))
            assertFalse(original.ticket())
            assertEquals(0L, original.optLong("Deadline"))
            assertFalse(original.optBoolean("CanReplay"))
            assertTrue(app.breakpointHistory.none { it.str("Session") == id })
        }
    }

    @Test fun exportIncludesBodiesAndCommentsByDefaultInBothFormats() {
        sample()
        fun save(mime: String): Json {
            val data = captureDocument(mime) { target ->
                waitFor(hasText("选择保存位置") and isEnabled()).performClick()
                ui.waitUntil(8000) {
                    target.length() > 0 && ui.onAllNodesWithText("重新预览").fetchSemanticsNodes().isEmpty()
                }
            }
            return Json(String(data))
        }

        icon("导出").performClick()
        tab("HAR 1.2").assertIsSelected()
        val entries = save("application/har+json").getJSONObject("log").getJSONArray("entries").objects()
        val first = entries.single { it.str("comment") == "第一次库存记录" }
        assertTrue(first.getJSONObject("request").str("url").contains("?page=1"))
        assertTrue(first.getJSONObject("response").getJSONObject("content").str("text").contains("Lime"))
        val post = entries.single { it.getJSONObject("request").str("method") == "POST" }
        assertEquals("item=Lime&qty=2", post.getJSONObject("request").getJSONObject("postData").str("text"))

        icon("导出").performClick()
        tab("JSON").performClick()
        label("6 条记录")
        val rows = save("application/vnd.axiomcap.session+json").getJSONArray("Rows").objects()
        val original = rows.single { it.str("Comment") == "第一次库存记录" }
        assertTrue(original.getJSONObject("Request").str("URL").contains("?page=1"))
        assertTrue(original.getJSONObject("Response").body().decodeToString().contains("Lime"))
        assertEquals("item=Lime&qty=2", rows.single { it.str("Method") == "POST" }.getJSONObject("Request").body().decodeToString())
    }

    @Test fun inlineBodySearchAndExportShareTheFilteredSelection() {
        sample()
        icon("搜索当前会话记录").performTextReplacement("try again")
        Espresso.closeSoftKeyboard()
        ui.waitUntil(5000) { app.inlineResults != null && app.filteredRows.size == 1 }
        ui.runOnIdle { assertEquals(503, app.filteredRows.single().clientCode()) }
        icon("导出").performClick()
        label("已选记录 · 1 条")
        waitFor(hasText("1 条 HTTP 记录", substring = true))
        tap("JSON")
        label("1 条记录")
        ui.runOnIdle { app.filter = RecordFilter() }
        tap("HAR 1.2")
        label("已选记录 · 1 条")
        waitFor(hasText("1 条 HTTP 记录", substring = true))
        tap("取消")
        ui.runOnIdle { assertEquals(6, app.filteredRows.size) }
    }

    @Test fun historicalAnalysisHasItsOwnTabsAndOrderedRecordLinks() {
        sample()
        tab("异常").performClick()
        tap("分析此会话")
        tab("接口").assertIsSelected()
        label("2 个站点 · 3 个接口 · 6 条记录")
        ui.onNodeWithText("检查").assertDoesNotExist()
        ui.onNodeWithText("耗时").assertDoesNotExist()
        tab("操作").performClick()
        tap("503")
        ui.runOnIdle {
            assertEquals(6, app.previewOrder.size)
            assertEquals(app.previewOrder[2].id, app.selected)
            assertEquals(app.viewedRows.sortedBy { it.optLong("At") }.map { it.str("ID") }, app.previewOrder.map { it.id })
        }
        Espresso.pressBack()
        tab("操作").assertIsSelected()
        tab("接口").performClick()
        tap("/v2/items")
        tap("记录 4")
        label("在列表中查看").performScrollTo().performClick()
        label("分析此会话")
        ui.runOnIdle {
            assertEquals(4, app.filteredRows.size)
            assertTrue(app.filteredRows.all { it.str("Path").startsWith("/v2/items?") })
            assertEquals(0, app.category)
        }
    }

    @Test fun switchingFromAnalysisBindsAllThreeTabsWithoutReplacingTheCollector() {
        sample()
        val source = app.personalSession
        val previous = app.session
        ui.runOnIdle { app.book.followCapture() }
        tab("分析").performClick()
        icon("切换会话").performClick()
        label("历史会话")
        waitFor(hasText("HAR · 2 个主机") and hasClickAction()).performClick()
        tab("分析").performClick()
        label("2 个站点 · 3 个接口 · 6 条记录")
        for (title in listOf("重发", "抓包", "规则", "工具", "分析")) {
            tab(title).performClick()
            ui.runOnIdle {
                assertEquals(source, app.viewedSession)
                assertEquals(source, app.repeater.workspace)
                assertEquals(previous, app.session)
            }
        }
    }

    @Test fun quickRewriteUsesTheChosenCopyAndNeverEditsTheSource() {
        sample()
        val preview = app.viewedRows.single { it.str("Path") == "/v2/cart/preview" }
        val id = preview.str("ID")
        fun original() = Bridge.invoke("detail", "ID" to id).getJSONObject("Response").str("Body")
        val initial = original()
        tab("工具").performClick()
        tap("快速改包")
        tap("从请求记录填入")
        icon("搜索内存中的 HTTP 记录").performTextReplacement("cart/preview")
        waitFor(hasText("POST  /v2/cart/preview") and hasText(app.number(preview), substring = true)).performClick()
        waitFor(hasText("Lime", substring = true))
        label("保存改包").assertIsNotEnabled()
        icon("编辑正文").performTextReplacement("""{"qty":3}""")
        Espresso.closeSoftKeyboard()
        label("保存改包").assertIsEnabled()
        assertEquals(initial, original())
    }

    @Test fun jsonCopyCannotExposeOtherRowsOrUncheckedFields() {
        fun payload() = json("URL" to "https://test.invalid/data?token=secret",
            "Headers" to json("Cookie" to JSONArray().put("cookie-value")),
            "Trailers" to json("x-api-key" to JSONArray().put("key-value")), "Body" to "c2VjcmV0")
        val row = json("ID" to "selected", "Session" to "s", "Protocol" to "HTTPS/2",
            "Path" to "/data?token=secret", "Comment" to "secret",
            "Request" to payload(), "Sent" to payload(), "Response" to payload(), "Delivered" to payload(),
            "Messages" to JSONArray().put(json("Topic" to "secret")), "DNS" to json("Name" to "secret"))
        val other = json("ID" to "other", "Session" to "s", "Protocol" to "DNS", "Host" to "secret")
        val source = json("Version" to 1, "Rows" to JSONArray().put(row).put(other),
            "Moments" to JSONArray().put(json("Label" to "secret"))).toString().toByteArray()
        val copy = exportCopy(source, selectedIds = listOf("selected"),
            includeQuery = false, includeBodies = false, includeComments = false)
        assertEquals(1, copy.count)
        assertFalse(String(copy.data).contains("secret"))
        assertFalse(String(copy.data).contains("c2VjcmV0"))
        val selected = Json(String(copy.data)).getJSONArray("Rows").getJSONObject(0)
        assertEquals("/data", selected.str("Path"))
        for (part in listOf("Request", "Sent", "Response", "Delivered")) {
            val message = selected.getJSONObject(part)
            assertEquals("https://test.invalid/data", message.str("URL"))
            assertEquals("cookie-value", message.getJSONObject("Headers").getJSONArray("Cookie").getString(0))
            assertEquals("key-value", message.getJSONObject("Trailers").getJSONArray("x-api-key").getString(0))
            assertTrue(message.optBoolean("Partial"))
            assertTrue(message.isNull("Body"))
        }
        assertTrue(String(source).contains("secret"))
        assertThrows(IllegalStateException::class.java) {
            exportCopy(source, selectedIds = listOf("selected", "evicted"))
        }
        assertThrows(IllegalStateException::class.java) { exportCopy(source, selectedIds = emptyList()) }
    }
}
