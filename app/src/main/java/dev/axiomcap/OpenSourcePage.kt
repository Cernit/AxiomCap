package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun OpenSourcePage(back: () -> Unit) {
    val assets = LocalContext.current.assets
    val projects by produceState<List<OpenSourceProject>?>(null) {
        value = withContext(Dispatchers.IO) {
            try {
                val modules = assets.open("open-source-modules.txt").bufferedReader().use { it.readLines() }
                openSourceProjects(assets.list("notices").orEmpty().toList(), modules)
            } catch (_: IOException) {
                emptyList()
            }
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val state = key(query) { rememberLazyListState() }
    val project = projects?.find { it.name == selected }
    if (project != null) {
        ProjectDetails(project) { selected = null }
        return
    }

    val matches = remember(projects, query) {
        val terms = query.trim().split(Regex("\\s+"))
        projects.orEmpty().filter { terms.all(it::matches) }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth / LocalDensity.current.fontScale < 330.dp
        Page(Feature.OPEN_SOURCE.title, back, action = {
            if (!compact && projects != null) Label("${matches.size} 项", Modifier.padding(end = 12.dp), 13, Muted)
        }) {
            Gap(12)
            Search(query, if (compact) "搜索开源组件" else "搜索项目、作者或许可证",
                Modifier.fillMaxWidth().gutter(), description = "搜索开源组件") { query = it }
            Gap(6)
            // A temporary one-row list would reset a restored scroll position.
            when {
                projects == null -> Note("正在读取开源组件…")
                projects.isNullOrEmpty() -> Note("无法读取开源组件清单。", warning = true)
                matches.isEmpty() -> Scroll {
                    Empty(Glyph.SearchX, "没有匹配的项目", "试试项目名称、作者或许可证名称。") {
                        Link("查看全部项目", Active) { query = "" }
                    }
                }
                else -> ProjectList(matches, state, compact, query.isBlank()) { selected = it.name }
            }
        }
    }
}

@Composable
private fun ProjectList(
    projects: List<OpenSourceProject>, state: LazyListState, compact: Boolean, showThanks: Boolean,
    open: (OpenSourceProject) -> Unit,
) {
    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 24.dp)) {
        if (showThanks) item {
            HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 12.dp), 12) {
                if (!compact) Symbol(Glyph.Code, Tone.ORANGE, 42)
                Column(Modifier.weight(1f)) {
                    Label("感谢每一位开源贡献者", size = 16, bold = true)
                    Gap(2)
                    Label("点开项目可离线查看署名和许可原文。", size = 13, color = Muted)
                }
            }
        }
        projects.groupBy { it.section }.forEach { (section, entries) ->
            item(key = section) {
                Label(section, Modifier.fillMaxWidth().background(Subtle).gutter().padding(vertical = 8.dp)
                    .semantics { heading() }, 13, Body, bold = true)
            }
            itemsIndexed(entries, key = { _, entry -> entry.name }) { index, entry ->
                if (index > 0) DividerLine()
                Box(Modifier.padding(horizontal = 4.dp)) {
                    Setting(
                        entry.name,
                        subtitle = if (compact) "${entry.purpose}\n${entry.license}" else entry.purpose,
                        value = if (compact) "" else entry.license,
                    ) { open(entry) }
                }
            }
        }
    }
}

@Composable
private fun ProjectDetails(project: OpenSourceProject, back: () -> Unit) {
    val assets = LocalContext.current.assets
    val handler = LocalUriHandler.current
    val text by produceState<String?>(null, project.notice) {
        value = withContext(Dispatchers.IO) {
            try {
                assets.open("notices/${project.notice}").bufferedReader().use { it.readText() }
            } catch (_: IOException) {
                ""
            }
        }
    }
    var linkFailed by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    Page(project.name, back, action = { CopyTextButton("复制许可原文", text?.takeIf { it.isNotEmpty() }) }) {
        val original = text ?: return@Page Note("正在读取许可…")
        Scroll {
            Column(Modifier.gutter().padding(top = 16.dp)) {
                Label(project.purpose, size = 16, bold = true)
                Gap(5)
                SelectionContainer { Label(project.authors, color = Body) }
                Gap(10)
                Tag(project.license, Tone.BLUE)
                if (project.version.isNotEmpty()) {
                    Gap(8)
                    Label("版本 ${project.version}", size = 13, color = Muted)
                }
            }
            HLine(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "打开项目主页") {
                linkFailed = runCatching { handler.openUri("https://${project.site}") }.isFailure
            }.gutter().heightIn(min = 48.dp).padding(vertical = 8.dp)) {
                IconLine(Glyph.Globe, Blue, 17)
                Label(project.site, Modifier.weight(1f), 14, Blue)
                IconLine(Glyph.ChevronRight, Faint, 16)
            }
            if (linkFailed) HLine(Modifier.fillMaxWidth().gutter()) {
                Label("无法打开浏览器，可复制项目地址。", Modifier.weight(1f), color = Muted)
                CopyTextButton("复制项目地址", "https://${project.site}")
            }
            DividerLine()
            if (project.modules.isNotEmpty()) {
                HLine(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
                    .gutter().heightIn(min = 48.dp)) {
                    Label("依赖模块", Modifier.weight(1f), bold = true)
                    Label("${project.modules.size} 个", size = 13, color = Muted)
                    IconLine(if (expanded) Glyph.ChevronUp else Glyph.ChevronDown, Faint, 16)
                }
                if (expanded) SelectionContainer {
                    Label(project.modules.joinToString("\n\n"), Modifier.gutter().padding(bottom = 14.dp), 13, Body, mono = true)
                }
                DividerLine()
            }
            Section("许可原文")
            if (original.isEmpty()) Note("无法读取许可文件 ${project.notice}。", warning = true)
            else SelectionContainer {
                Label(remember(original) { reflowNotice(original) }, Modifier.fillMaxWidth().gutter(), color = Body)
            }
        }
    }
}

// Upstream notices often wrap at 60–80 columns. Let the phone wrap those lines,
// preserving paragraphs, lists and attribution lines. Copy always uses the source.
internal fun reflowNotice(text: String): String = buildString {
    var continued = false
    for (raw in text.trim().lineSequence()) {
        val line = raw.trim()
        if (isNotEmpty()) {
            val join = continued && line.isNotEmpty() && !line.startsWith('*') && !line.startsWith("Copyright")
            append(if (join) ' ' else '\n')
        }
        append(line)
        continued = line.length >= 50 && !line.startsWith("---") && !line.startsWith("===")
    }
}
