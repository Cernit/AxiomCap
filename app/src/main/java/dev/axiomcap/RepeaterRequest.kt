package dev.axiomcap

// UI values may be temporarily invalid. A null body means the native editor
// must keep the source's bytes. It is different from an empty text body.
internal data class RepeaterRequest(
    val method: String = "GET",
    val url: String = "",
    val headers: String = "",
    val body: String? = "",
) {
    val scheme get() = if (url.startsWith("http://", true)) "http" else "https"
    val authority get() = url.substringAfter("://", "").substringBefore('/').substringBefore('?')
    val path get() = url.substringAfter("://", "").removePrefix(authority).let {
        if (it.startsWith('/')) it else "/$it"
    }

    // The text view is a decoded HTTP message, never an arbitrary stream of
    // bytes. Routing comes from the scheme and Host, framing from the engine.
    fun raw(version: String): String = buildString {
        append(method).append(' ').append(path).append(' ').append(version).append('\n')
        append("Host: ").append(authority).append('\n')
        for (line in headers.lineSequence()) {
            if (line.isBlank() || ':' in line && generatedHeader(line.substringBefore(':'))) continue
            append(line).append('\n')
        }
        append('\n')
        if (body != null) append(body)
    }
}

private fun generatedHeader(name: String) = when (name.trim().lowercase()) {
    "host", "content-length", "transfer-encoding", "connection" -> true
    else -> false
}

private val headerEnd = Regex("""\r?\n\r?\n""")
private val requestLine = Regex("""(\S+) +(\S+) +(HTTP/\S+)""")

internal fun parseRepeaterRequest(input: String, scheme: String, version: String): RepeaterRequest {
    val split = requireNotNull(headerEnd.find(input)) { "请在请求头和正文之间留一个空行。" }
    val head = input.substring(0, split.range.first).replace("\r\n", "\n")
    require('\r' !in head && '\u0000' !in input) { "请检查换行和二进制字符。" }
    val start = requireNotNull(requestLine.matchEntire(head.substringBefore('\n'))) {
        "首行请填写方法、路径和 $version，用空格分隔。"
    }
    val (method, target, protocol) = start.destructured
    require(protocol == version) { "当前使用 $version，请保留请求行末尾的版本。" }
    require('#' !in target && '\\' !in target) { "请移除地址片段或反斜杠。" }
    var host: String? = null
    val fields = mutableListOf<String>()
    for (line in head.lineSequence().drop(1)) {
        val name = line.substringBefore(':')
        require(':' in line && name.isNotBlank() && name.none(Char::isWhitespace)) {
            "请按每行一个名称与值填写头部。"
        }
        if (name.equals("Host", true)) {
            require(host == null) { "请只保留一个 Host。" }
            host = line.substringAfter(':').trim()
            require(host.isNotEmpty() && host.none { it.isWhitespace() || it in "/?#@\\" }) {
                "请检查 Host 中的主机名和端口。"
            }
        } else if (!generatedHeader(name)) fields.add(line)
    }
    val url = when {
        target.startsWith('/') -> {
            require(host != null) { "请填写 Host，或在首行使用完整网址。" }
            "$scheme://$host$target"
        }
        target.startsWith("http://", true) || target.startsWith("https://", true) -> {
            val authority = target.substringAfter("://").substringBefore('/').substringBefore('?')
            require(authority.isNotEmpty() && '@' !in authority) { "请填写主机名，不要在地址中填写凭据。" }
            require(host == null || host.equals(authority, true)) { "Host 与完整网址中的目标不一致。" }
            target
        }
        else -> throw IllegalArgumentException("请使用以 / 开头的路径或完整的 HTTP(S) 网址。")
    }
    // Only the header block is normalized. CRLFs, blank lines, spaces and a
    // trailing newline in a text body are part of the user's payload.
    return RepeaterRequest(method, url, fields.joinToString("\n"), input.substring(split.range.last + 1))
}
