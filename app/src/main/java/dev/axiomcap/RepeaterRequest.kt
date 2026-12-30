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
    val split = requireNotNull(headerEnd.find(input)) { uiText(R.string.leave_a_blank_line_between_headers) }
    val head = input.substring(0, split.range.first).replace("\r\n", "\n")
    require('\r' !in head && '\u0000' !in input) { uiText(R.string.check_line_breaks_and_binary_characters) }
    val start = requireNotNull(requestLine.matchEntire(head.substringBefore('\n'))) {
        uiText(R.string.separate_the_method_path_and_with, version)
    }
    val (method, target, protocol) = start.destructured
    require(protocol == version) { uiText(R.string.keep_the_current_version_at_the, version) }
    require('#' !in target && '\\' !in target) { uiText(R.string.remove_url_fragments_and_backslashes) }
    var host: String? = null
    val fields = mutableListOf<String>()
    for (line in head.lineSequence().drop(1)) {
        val name = line.substringBefore(':')
        require(':' in line && name.isNotBlank() && name.none(Char::isWhitespace)) {
            uiText(R.string.enter_one_header_name_and_value)
        }
        if (name.equals("Host", true)) {
            require(host == null) { uiText(R.string.keep_only_one_host_header) }
            host = line.substringAfter(':').trim()
            require(host.isNotEmpty() && host.none { it.isWhitespace() || it in "/?#@\\" }) {
                uiText(R.string.check_the_hostname_and_port_in)
            }
        } else if (!generatedHeader(name)) fields.add(line)
    }
    val url = when {
        target.startsWith('/') -> {
            require(host != null) { uiText(R.string.enter_host_or_use_a_full) }
            "$scheme://$host$target"
        }
        target.startsWith("http://", true) || target.startsWith("https://", true) -> {
            val authority = target.substringAfter("://").substringBefore('/').substringBefore('?')
            require(authority.isNotEmpty() && '@' !in authority) { uiText(R.string.enter_a_hostname_without_credentials_in) }
            require(host == null || host.equals(authority, true)) { uiText(R.string.host_does_not_match_the_full) }
            target
        }
        else -> throw IllegalArgumentException(uiText(R.string.enter_a_path_starting_with_or))
    }
    // Only the header block is normalized. CRLFs, blank lines, spaces and a
    // trailing newline in a text body are part of the user's payload.
    return RepeaterRequest(method, url, fields.joinToString("\n"), input.substring(split.range.last + 1))
}
