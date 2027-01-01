package com.techgv.stash.core.domain.importing

/** One element of an HTML file, such as a link or a heading, with entities decoded in [attributes] and [text]. */
internal class HtmlElement(val name: String, val attributes: Map<String, String>, val text: String)

/** Their content is code, where a `<` starts no tag. */
private val codeElements = setOf("script", "style")

/** Other attributes are passed over without a copy: browsers embed whole images in `ICON`. */
private val readAttributes = setOf("href", "add_date", "time_added", "tags")

private class Tag(val name: String, val attributes: Map<String, String>, val end: Int)

/**
 * The elements of [html] named in [names], in order. One pass over the text with no tree (decision D23): a comment, tag,
 * script or quoted value that never ends takes the rest of the file, so nothing is read twice. An element also ends where
 * the next one of [names] starts, because a missing end tag must not join two links.
 */
internal fun htmlElements(html: String, names: Set<String>): Sequence<HtmlElement> = sequence {
    var open: Tag? = null
    val text = StringBuilder()
    var i = 0
    while (i < html.length) {
        val lt = html.indexOf('<', i).orEnd(html)
        if (open != null) text.append(html, i, lt)
        val next = html.getOrNull(lt + 1)
        when {
            html.startsWith("<!--", lt) -> i = html.indexOf("-->", lt + 4).orEnd(html) + 3
            next == '!' || next == '?' -> i = html.indexOf('>', lt).orEnd(html) + 1
            next == '/' || next.isAsciiLetter() -> {
                val closing = next == '/'
                val tag = readTag(html, if (closing) lt + 2 else lt + 1) ?: break
                if (tag.name in names) {
                    open?.let { yield(HtmlElement(it.name, it.attributes, unescapeHtml(text.toString()))) }
                    open = tag.takeUnless { closing }
                    text.setLength(0)
                }
                val code = !closing && tag.name in codeElements
                i = if (code) html.indexOf("</${tag.name}", tag.end, ignoreCase = true).orEnd(html) else tag.end
            }
            else -> {
                if (open != null && lt < html.length) text.append('<')
                i = lt + 1
            }
        }
    }
    open?.let { yield(HtmlElement(it.name, it.attributes, unescapeHtml(text.toString()))) }
}

private fun Int.orEnd(text: String) = if (this < 0) text.length else this

private fun Char?.isAsciiLetter() = this != null && (this in 'a'..'z' || this in 'A'..'Z')

/** Reads the tag whose name starts at [start]. Null when the text ends inside it. */
private fun readTag(html: String, start: Int): Tag? {
    var i = start
    fun skipWhile(condition: (Char) -> Boolean) {
        while (i < html.length && condition(html[i])) i++
    }

    skipWhile { !it.isWhitespace() && it != '/' && it != '>' }
    val name = html.substring(start, i).lowercase()
    val attributes = HashMap<String, String>()
    while (true) {
        skipWhile { it.isWhitespace() || it == '/' }
        if (i >= html.length) return null
        if (html[i] == '>') return Tag(name, attributes, i + 1)
        val nameStart = i++
        skipWhile { !it.isWhitespace() && it != '/' && it != '>' && it != '=' }
        val attribute = html.substring(nameStart, i).lowercase()
        skipWhile { it.isWhitespace() }
        if (html.getOrNull(i) != '=') continue
        i++
        skipWhile { it.isWhitespace() }
        val quote = html.getOrNull(i)?.takeIf { it == '"' || it == '\'' }
        val valueStart = if (quote != null) i + 1 else i
        if (quote != null) i = html.indexOf(quote, valueStart).orEnd(html) else skipWhile { !it.isWhitespace() && it != '>' }
        if (attribute in readAttributes && attribute !in attributes) {
            attributes[attribute] = unescapeHtml(html.substring(valueStart, i))
        }
        if (quote != null) i++
    }
}

// shortcut: only the named entities that exporters write (Chromium and Firefox escape nothing else); others stay as they
// are. Add names here when an exporter that uses them turns up.
private val namedEntities = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

/** Longest reference looked for, `&#x10FFFF;`. */
private const val MAX_ENTITY = 10

/**
 * Decodes numeric references and [namedEntities]. The `;` is required: Firefox writes URLs without escaping `&`, so the
 * `&copy=` in `?a=1&copy=2` is a parameter, not a sign.
 */
internal fun unescapeHtml(text: String): String {
    if ('&' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '&') {
            val end = (i + 1 until minOf(i + MAX_ENTITY, text.length)).firstOrNull { text[it] == ';' }
            val decoded = end?.let { decodeEntity(text.substring(i + 1, it)) }
            if (decoded != null) {
                out.append(decoded)
                i = end + 1
                continue
            }
        }
        out.append(c)
        i++
    }
    return out.toString()
}

private fun decodeEntity(name: String): String? {
    if (!name.startsWith('#')) return namedEntities[name.lowercase()]
    val hex = name.startsWith("#x") || name.startsWith("#X")
    val code = if (hex) name.substring(2).toIntOrNull(16) else name.substring(1).toIntOrNull()
    return when (code) {
        null, in 0xD800..0xDFFF -> null
        in 1..0xFFFF -> code.toChar().toString()
        in 0x10000..0x10FFFF -> {
            val offset = code - 0x10000
            charArrayOf((0xD800 + (offset shr 10)).toChar(), (0xDC00 + (offset and 0x3FF)).toChar()).concatToString()
        }
        else -> null
    }
}
