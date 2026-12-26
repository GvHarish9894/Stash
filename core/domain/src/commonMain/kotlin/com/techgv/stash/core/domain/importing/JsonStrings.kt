package com.techgv.stash.core.domain.importing

/**
 * Reports the string values of JSON [text] in order, each with its nesting depth (1 inside the outermost brackets) and
 * the last key read before it, and [onClose] with the depth of each object or array that ends. One pass with no tree and
 * no recursion, so deep nesting costs nothing. Never fails: broken or cut-off JSON gives what could be read.
 */
internal fun walkJsonStrings(
    text: String,
    onClose: (depth: Int) -> Unit = {},
    onString: (depth: Int, key: String?, value: String) -> Unit,
) {
    var depth = 0
    var key: String? = null
    var i = 0
    while (i < text.length) {
        when (text[i++]) {
            '{', '[' -> depth++
            '}', ']' -> onClose(depth--)
            '"' -> {
                val value = StringBuilder()
                i = readJsonString(text, i, value)
                while (i < text.length && text[i].isWhitespace()) i++
                if (text.getOrNull(i) == ':') key = value.toString() else onString(depth, key, value.toString())
            }
        }
    }
}

/** Appends the string whose content starts at [start] to [out] and returns the index after its closing quote. */
private fun readJsonString(text: String, start: Int, out: StringBuilder): Int {
    var i = start
    while (i < text.length) {
        val c = text[i++]
        if (c == '"') return i
        if (c != '\\' || i == text.length) {
            out.append(c)
            continue
        }
        when (val escaped = text[i++]) {
            'n' -> out.append('\n')
            't' -> out.append('\t')
            'r' -> out.append('\r')
            'b' -> out.append('\b')
            'f' -> out.append('\u000C')
            'u' -> {
                val digits = text.substring(i, minOf(i + 4, text.length)).takeWhile { it.digitToIntOrNull(16) != null }
                out.append(if (digits.length == 4) digits.toInt(16).toChar() else '\uFFFD')
                i += digits.length
            }
            else -> out.append(escaped)
        }
    }
    return i
}
