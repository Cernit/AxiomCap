package dev.axiomcap

import android.util.JsonReader
import android.util.JsonToken

internal const val JSON_FIELD_LIMIT = 500

internal data class JsonLeaf(val path: String, val value: String, val type: JsonToken) {
    val literal get() = if (type == JsonToken.STRING) Json.quote(value) else value
}

internal fun jsonFields(text: String): Map<String, String>? =
    jsonLeaves(text)?.associate { it.path to it.literal }

private val simpleName = Regex("""[\p{L}\p{N}_-]+""")
internal fun fieldName(name: String) = if (simpleName.matches(name)) name else "[" + Json.quote(name) + "]"

// Read tokens directly so duplicate names and large numbers survive. Quoted
// bracket paths distinguish {"a.b":1} from {"a":{"b":1}}. If the structural
// view exceeds its bounds fall back to comparing the entire retained text.
internal fun jsonLeaves(text: String): List<JsonLeaf>? {
    if (text.firstOrNull { !it.isWhitespace() } !in listOf('{', '[')) return null
    return runCatching {
        val fields = mutableListOf<JsonLeaf>()
        var pathBudget = 256 * 1024
        JsonReader(text.reader()).use { reader ->
            fun visit(path: String, depth: Int) {
                pathBudget -= path.length
                check(depth <= 64 && fields.size < JSON_FIELD_LIMIT && pathBudget >= 0)
                when (val type = reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        if (!reader.hasNext()) fields += JsonLeaf(path.ifEmpty { "$" }, "{}", JsonToken.BEGIN_OBJECT)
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
                        if (!reader.hasNext()) fields += JsonLeaf(path.ifEmpty { "$" }, "[]", JsonToken.BEGIN_ARRAY)
                        var i = 0
                        while (reader.hasNext()) visit("$path[${i++}]", depth + 1)
                        reader.endArray()
                    }
                    JsonToken.STRING, JsonToken.NUMBER -> fields += JsonLeaf(path, reader.nextString(), type)
                    JsonToken.BOOLEAN -> fields += JsonLeaf(path, reader.nextBoolean().toString(), type)
                    JsonToken.NULL -> {
                        reader.nextNull()
                        fields += JsonLeaf(path, "null", type)
                    }
                    else -> error(uiText(R.string.jsonfields_invalid_json))
                }
            }
            visit("", 0)
            check(reader.peek() == JsonToken.END_DOCUMENT)
        }
        fields
    }.getOrNull()
}
