package com.techgv.stash.core.domain.importing

/** Cells after this many are ignored, so a line of millions of commas does not become millions of strings. */
private const val MAX_COLUMNS = 64

/**
 * The rows of comma-separated [text] (RFC 4180): quoted cells may hold commas, line breaks and doubled quotes. Lines end
 * with CRLF, LF or CR; blank lines are left out. Never fails: text after a closing quote joins the cell, and a quote left
 * open runs to the end of the text. Reads each character once.
 */
internal fun csvRows(text: String): Sequence<List<String>> = sequence {
    val cell = StringBuilder()
    var row = ArrayList<String>()
    var quoted = false

    fun endCell() {
        if (row.size < MAX_COLUMNS) row += cell.toString()
        cell.setLength(0)
    }

    var i = 0
    while (i < text.length) {
        val c = text[i++]
        when {
            quoted && c != '"' -> cell.append(c)
            quoted && text.getOrNull(i) == '"' -> {
                cell.append('"')
                i++
            }
            quoted -> quoted = false
            c == '"' && cell.isEmpty() -> quoted = true
            c == ',' -> endCell()
            c == '\n' || c == '\r' -> if (row.isNotEmpty() || cell.isNotEmpty()) {
                endCell()
                yield(row)
                row = ArrayList()
            }
            else -> cell.append(c)
        }
    }
    if (row.isNotEmpty() || cell.isNotEmpty()) {
        endCell()
        yield(row)
    }
}
