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
            if (!compact && projects != null) Label(uiText(R.string.item_count, matches.size), Modifier.padding(end = 12.dp), 13, Muted)
        }) {
            Gap(12)
            Search(query, if (compact) uiText(R.string.search_open_source_components) else uiText(R.string.search_projects_authors_or_licenses),
                Modifier.fillMaxWidth().gutter(), description = uiText(R.string.search_open_source_components)) { query = it }
            Gap(6)
            // A temporary one-row list would reset a restored scroll position.
            when {
                projects == null -> Note(uiText(R.string.loading_open_source_components))
                projects.isNullOrEmpty() -> Note(uiText(R.string.cant_read_component_list), warning = true)
                matches.isEmpty() -> Scroll {
                    Empty(Glyph.SearchX, uiText(R.string.no_matching_projects), uiText(R.string.try_a_project_author_or_license)) {
                        Link(uiText(R.string.all_projects), Active) { query = "" }
                    }
                }
                else -> ProjectList(matches, state, compact) { selected = it.name }
            }
        }
    }
}

@Composable
private fun ProjectList(
    projects: List<OpenSourceProject>, state: LazyListState, compact: Boolean,
    open: (OpenSourceProject) -> Unit,
) {
    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 24.dp)) {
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
    Page(project.name, back, action = { CopyTextButton(uiText(R.string.copy_license_text), text?.takeIf { it.isNotEmpty() }) }) {
        val original = text ?: return@Page Note(uiText(R.string.reading_license))
        Scroll {
            Column(Modifier.gutter().padding(top = 16.dp)) {
                Label(project.purpose, size = 16, bold = true)
                Gap(5)
                SelectionContainer { Label(project.authors, color = Body) }
                Gap(10)
                Tag(project.license, Tone.BLUE)
                if (project.version.isNotEmpty()) {
                    Gap(8)
                    Label(uiText(R.string.version, project.version), size = 13, color = Muted)
                }
            }
            HLine(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = uiText(R.string.open_project_website)) {
                linkFailed = runCatching { handler.openUri("https://${project.site}") }.isFailure
            }.gutter().heightIn(min = 48.dp).padding(vertical = 8.dp)) {
                IconLine(Glyph.Globe, Blue, 17)
                Label(project.site, Modifier.weight(1f), 14, Blue)
                IconLine(Glyph.ChevronRight, Faint, 16)
            }
            if (linkFailed) HLine(Modifier.fillMaxWidth().gutter()) {
                Label(uiText(R.string.cant_open_browser_copy_the_project), Modifier.weight(1f), color = Muted)
                CopyTextButton(uiText(R.string.copy_project_url), "https://${project.site}")
            }
            DividerLine()
            if (project.modules.isNotEmpty()) {
                HLine(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
                    .gutter().heightIn(min = 48.dp)) {
                    Label(uiText(R.string.dependencies), Modifier.weight(1f), bold = true)
                    Label(uiText(R.string.count, project.modules.size), size = 13, color = Muted)
                    IconLine(if (expanded) Glyph.ChevronUp else Glyph.ChevronDown, Faint, 16)
                }
                if (expanded) SelectionContainer {
                    Label(project.modules.joinToString("\n\n"), Modifier.gutter().padding(bottom = 14.dp), 13, Body, mono = true)
                }
                DividerLine()
            }
            Section(uiText(R.string.license_text))
            if (original.isEmpty()) Note(uiText(R.string.cant_read_license_file, project.notice), warning = true)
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
