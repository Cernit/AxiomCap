package dev.axiomcap

import android.util.JsonReader
import android.util.JsonToken

internal enum class ComparePart { PARAMETERS, HEADERS, BODY, BYTES }

internal data class FieldDiff(val name: String, val a: String?, val b: String?) {
    val changed get() = a != b
}

internal data class Differences(
    val fields: List<FieldDiff>,
    val notices: List<String> = emptyList(),
    val byteChanges: Int? = null,
)

internal fun Json.comparisonMessage(response: Boolean, edited: Boolean): Json? =
    if (response) {
        val delivered = optJSONObject("Delivered")
        if (edited && delivered != null) delivered else optJSONObject("Response") ?: delivered
    } else {
        val sent = optJSONObject("Sent")
        if (edited && sent != null) sent else optJSONObject("Request")
    }

private fun diffFields(a: Map<String, String>, b: Map<String, String>) =
    (a.keys + b.keys).map { FieldDiff(it, a[it], b[it]) }

private fun Json?.headerFields(): Map<String, String> = buildMap {
    for (group in listOf("Headers", "Trailers")) {
        val h = this@headerFields?.optJSONObject(group) ?: continue
        val prefix = if (group == "Trailers") "尾部 · " else ""
        h.keys().asSequence().sorted().forEach { k ->
            val name = k.lowercase()
            val values = h.optJSONArray(k) ?: return@forEach
            val value = if (name in sensitiveHeaders) "••••••"
                else (0 until values.length()).joinToString("\n") { values.getString(it) }
            val key = prefix + name
            put(key, get(key)?.let { "$it\n$value" } ?: value)
        }
    }
}

private val simpleName = Regex("""[\p{L}\p{N}_-]+""")
private fun fieldName(name: String) = if (simpleName.matches(name)) name else "[" + Json.quote(name) + "]"

private fun Json?.parameterFields(notices: MutableSet<String>): Map<String, String> {
    if (this == null) return emptyMap()
    val url = str("URL")
    val fields = linkedMapOf("方法" to str("Method"), "地址" to url.substringBefore('?'))
    fun addParameters(label: String, raw: String, form: Boolean) {
        val occurrences = mutableMapOf<String, Int>()
        var offset = 0
        for ((index, p) in parameters(raw, form).withIndex()) {
            if (index == PARAMETER_LIMIT) {
                fields["$label（其余原文）"] = raw.substring(offset)
                notices.add("${label}参数超过 $PARAMETER_LIMIT 项，其余部分按原文比较。")
                break
            }
            offset += p.raw.length + 1
            val name = fieldName(p.decode(p.name))
            val n = (occurrences[name] ?: 0) + 1
            occurrences[name] = n
            val key = label + " · " + name + if (n == 1) "" else " #$n"
            fields[key] = if (p.hasValue) Json.quote(p.decode(p.value)) else "（无等号）"
        }
    }
    addParameters("查询", url.encodedQuery(), false)
    if (type().trim().equals(FORM_TYPE, true)) {
        val data = comparisonText(notices)
        if (data == null) notices.add("无法按 UTF-8 解析表单，请对比原始字节。")
        else addParameters("表单", data, true)
    }
    return fields
}

private fun Json.comparisonText(notices: MutableSet<String>): String? {
    if (!encoded()) return body().text()
    val view = bodyPreview()
    if (view.str("Notice").isNotBlank()) notices.add(view.str("Notice"))
    if (view.isNull("Body")) return if (view.str("Notice").isEmpty()) body().text() else null
    notices.add("正文按解压后的文本比较，原始字节保留传输编码。")
    return view.body().text()
}

// Read tokens directly so duplicate names and large numbers survive. Quoted
// bracket paths distinguish {"a.b":1} from {"a":{"b":1}}. If the structural
// view exceeds its bounds fall back to comparing the entire retained text.
internal fun jsonFields(text: String): Map<String, String>? {
    if (text.firstOrNull { !it.isWhitespace() } !in listOf('{', '[')) return null
    return runCatching {
        val fields = linkedMapOf<String, String>()
        var pathBudget = 256 * 1024
        JsonReader(text.reader()).use { reader ->
            fun visit(path: String, depth: Int) {
                pathBudget -= path.length
                check(depth <= 64 && fields.size < 500 && pathBudget >= 0)
                when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        if (!reader.hasNext()) fields[path.ifEmpty { "$" }] = "{}"
                        val counts = mutableMapOf<String, Int>()
                        while (reader.hasNext()) {
                            val name = fieldName(reader.nextName())
                            val n = (counts[name] ?: 0) + 1
                            counts[name] = n
                            val sep = if (path.isEmpty() || name.startsWith("[")) "" else "."
                            visit(path + sep + name + if (n == 1) "" else "#$n", depth + 1)
                        }
                        reader.endObject()
                    }
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        if (!reader.hasNext()) fields[path.ifEmpty { "$" }] = "[]"
                        var i = 0
                        while (reader.hasNext()) visit("$path[${i++}]", depth + 1)
                        reader.endArray()
                    }
                    JsonToken.STRING -> fields[path] = Json.quote(reader.nextString())
                    JsonToken.NUMBER -> fields[path] = reader.nextString()
                    JsonToken.BOOLEAN -> fields[path] = reader.nextBoolean().toString()
                    JsonToken.NULL -> {
                        reader.nextNull()
                        fields[path] = "null"
                    }
                    else -> error("无效的 JSON")
                }
            }
            visit("", 0)
            check(reader.peek() == JsonToken.END_DOCUMENT)
        }
        fields
    }.getOrNull()
}

private val byteFormat = HexFormat { bytes { byteSeparator = " " } }

private fun byteDiff(a: Json?, b: Json?, notices: Set<String>): Differences {
    val left = a?.body() ?: byteArrayOf()
    val right = b?.body() ?: byteArrayOf()
    val limit = maxOf(left.size, right.size)
    val changed = (0 until limit).count { i -> i >= left.size || i >= right.size || left[i] != right[i] }
    fun ByteArray.block(i: Int) = if (i >= size) null else toHexString(i, minOf(size, i + 8), byteFormat)
    val rows = (0 until limit step 8).map { offset ->
        FieldDiff("0x" + offset.toString(16).padStart(4, '0'), left.block(offset), right.block(offset))
    }
    return Differences(rows, notices.toList(), changed)
}

// Align unchanged lines so inserting one line doesn't mark the entire suffix.
// Large documents remain a single selectable field rather than allocating an
// unbounded LCS table, and no content past a preview cutoff is ignored.
private fun textDiff(a: String?, b: String?): List<FieldDiff> {
    fun single() = listOf(FieldDiff("正文", a, b))
    if (a == null || b == null || '\n' !in a && '\n' !in b) return single()
    if (a.count { it == '\n' } >= 500 || b.count { it == '\n' } >= 500) return single()
    val left = a.split('\n')
    val right = b.split('\n')
    val lcs = Array(left.size + 1) { IntArray(right.size + 1) }
    for (i in left.indices.reversed()) for (j in right.indices.reversed()) {
        lcs[i][j] = if (left[i] == right[j]) lcs[i + 1][j + 1] + 1
            else maxOf(lcs[i + 1][j], lcs[i][j + 1])
    }
    val fields = mutableListOf<FieldDiff>()
    var i = 0
    var j = 0
    fun emit(ai: Int?, bj: Int?) {
        val name = "行  " + (ai?.plus(1) ?: "—") + " → " + (bj?.plus(1) ?: "—")
        fields.add(FieldDiff(name, ai?.let { left[it] }, bj?.let { right[it] }))
    }
    while (i < left.size || j < right.size) {
        if (i < left.size && j < right.size && left[i] == right[j]) {
            emit(i++, j++)
            continue
        }
        val startI = i
        val startJ = j
        while (i < left.size || j < right.size) {
            if (i < left.size && j < right.size && left[i] == right[j]) break
            if (j == right.size || i < left.size && lcs[i + 1][j] >= lcs[i][j + 1]) i++ else j++
        }
        repeat(maxOf(i - startI, j - startJ)) { k ->
            emit((startI + k).takeIf { it < i }, (startJ + k).takeIf { it < j })
        }
    }
    return fields
}

internal fun compareMessages(a: Json?, b: Json?, part: ComparePart): Differences {
    val notes = linkedSetOf<String>()
    if (a == null || b == null) notes.add("部分记录缺少此消息，缺失的值以 — 显示。")
    if (part != ComparePart.HEADERS && (a?.optBoolean("Partial") == true || b?.optBoolean("Partial") == true))
        notes.add("内容不完整，仅比较已采集部分。")
    val fields = when (part) {
        ComparePart.PARAMETERS -> diffFields(a.parameterFields(notes), b.parameterFields(notes))
        ComparePart.HEADERS -> {
            notes.add("敏感头与尾部字段已遮盖，不对比其原值。")
            diffFields(a.headerFields(), b.headerFields())
        }
        ComparePart.BYTES -> return byteDiff(a, b, notes)
        ComparePart.BODY -> {
            val left = a?.comparisonText(notes)
            val right = b?.comparisonText(notes)
            if (a != null && left == null || b != null && right == null) {
                notes.add("正文无法按文本比较，已切换到原始字节。")
                return byteDiff(a, b, notes)
            }
            val before = left?.let(::jsonFields)
            val after = right?.let(::jsonFields)
            if (before != null && after != null) diffFields(before, after)
            else {
                if (left?.trimStart()?.firstOrNull() in listOf('{', '[') ||
                    right?.trimStart()?.firstOrNull() in listOf('{', '['))
                    notes.add("无法同时展开为 JSON 字段，按完整的已采集文本比较。")
                textDiff(left, right)
            }
        }
    }
    return Differences(fields, notes.toList())
}
