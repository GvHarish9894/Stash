package com.techgv.stash.core.domain.importing

import com.techgv.stash.core.domain.LinkCapturePolicy
import kotlin.time.Instant

/**
 * Reads the links out of an export file from another app. The format is found from the content, because file pickers often
 * give generic names. Files are untrusted: every format is read in linear time without a document tree (decision D23), and
 * broken input gives fewer links, never an exception.
 *
 * Formats and where they are documented:
 * - Pocket CSV, `part_000000.csv` in the 2025 export zip: `title,url,time_added,tags,status`, where `time_added` is Unix
 *   seconds, tags are separated by `|` and `status` is `unread` or `archive`. Some exports also have a `cursor` column,
 *   the names `Title,URL` or a byte order mark, so columns are found by name in any case.
 *   https://support.mozilla.org/en-US/kb/exporting-your-pocket-list,
 *   https://github.com/wallabag/wallabag/blob/master/src/Import/PocketCsvImport.php and its fixtures `pocket.csv` and
 *   `pocket-with-cursor.csv` in tests/fixtures/Import, https://github.com/go-shiori/shiori/issues/1110
 * - Pocket's older `ril_export.html`: the headings `Unread` and `Read Archive`, each with a list of
 *   `<a href time_added tags>`, tags separated by commas.
 *   https://github.com/wallabag/wallabag/blob/master/tests/fixtures/Import/ril_export.html,
 *   https://github.com/go-shiori/shiori/blob/master/internal/cmd/pocket.go
 * - Instapaper CSV: `URL,Title,Selection,Folder`, later also `Timestamp` (Unix seconds) and `Tags` (a JSON array).
 *   Instapaper publishes no description of it.
 *   https://github.com/wallabag/wallabag/blob/master/src/Import/InstapaperImport.php and its fixtures
 *   `instapaper-export.csv` and `instapaper-export-new.csv`
 * - Netscape bookmark file: `<DT><A HREF ADD_DATE>` with Unix seconds, folders as `<H3>`; Firefox and others add `TAGS`,
 *   separated by commas.
 *   https://learn.microsoft.com/en-us/previous-versions/windows/internet-explorer/ie-developer/platform-apis/aa753582(v=vs.85),
 *   https://github.com/chromium/chromium/blob/main/chrome/browser/bookmarks/bookmark_html_writer.cc,
 *   https://github.com/mozilla/gecko-dev/blob/master/toolkit/components/places/BookmarkHTMLUtils.sys.mjs
 * - Omnivore `metadata_*.json`, 20 items per file: an array of objects with `title`, `url`, `state` (`Archived`, `Active` or
 *   `Unknown`), `labels` and `savedAt` (ISO 8601).
 *   https://github.com/omnivore-app/omnivore/blob/main/packages/api/src/jobs/export.ts (the code that wrote the files)
 */
object OtherAppExportParser {
    /** A format's marker is within its first lines. */
    private const val HEAD_CHARS = 4_096

    /** RFC 9110 asks software to support URLs of at least 8,000 bytes; a longer one is junk. */
    private const val MAX_URL = 8_192

    /** 2100-01-01. A date outside 1970–2100 is a broken value or another unit, such as milliseconds. */
    private const val MAX_EPOCH_SECONDS = 4_102_444_800

    private val zipSignature = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val omnivoreFields = setOf("title", "url", "state", "savedAt")
    private val whitespace = Regex("""\s+""")

    /** Reads a whole file. Takes time in proportion to its size, so call it off the main thread. */
    fun parse(bytes: ByteArray): OtherAppExport {
        if (bytes.size >= zipSignature.size && zipSignature.indices.all { bytes[it] == zipSignature[it] }) return OtherAppExport.Zip
        val text = bytes.decodeToString().removePrefix("\uFEFF").trimStart()
        val head = text.take(HEAD_CHARS)
        return when {
            text.startsWith('{') && isStashExport(text) -> OtherAppExport.Unrecognized
            text.startsWith('[') -> parseOmnivore(text)
            !text.startsWith('<') -> parseCsv(text)
            head.contains("NETSCAPE-Bookmark-file", ignoreCase = true) -> parseHtml(text, ExportSource.Bookmarks)
            head.contains("<title>Pocket Export", ignoreCase = true) || head.contains(" time_added=", ignoreCase = true) ->
                parseHtml(text, ExportSource.Pocket)
            else -> null
        } ?: parseText(text)
    }

    private fun isStashExport(text: String): Boolean {
        var found = false
        walkJsonStrings(text) { depth, key, value -> if (depth == 1 && key == "format" && value == "stash-export") found = true }
        return found
    }

    private fun parseCsv(text: String): OtherAppExport.Links? {
        val rows = csvRows(text).iterator()
        if (!rows.hasNext()) return null
        val header = rows.next().map { it.trim().lowercase() }
        val source = when {
            header.containsAll(listOf("url", "time_added")) -> ExportSource.Pocket
            // Raindrop's CSV also has url, title and folder; only Instapaper has a selection.
            header.containsAll(listOf("url", "selection", "folder")) -> ExportSource.Instapaper
            else -> return null
        }
        val out = Collector(source)
        for (row in rows) {
            fun cell(column: String) = row.getOrElse(header.indexOf(column)) { "" }
            if (source == ExportSource.Pocket) {
                val archived = cell("status").trim().equals("archive", ignoreCase = true)
                out.link(cell("url"), cell("title"), epochSeconds(cell("time_added")), archived)
                cell("tags").split('|').forEach(out::label)
            } else {
                val folder = cell("folder").trim()
                out.link(cell("url"), cell("title"), epochSeconds(cell("timestamp")), archived = folder == "Archive")
                if (folder != "Archive" && folder != "Unread") out.label(folder)
                walkJsonStrings(cell("tags")) { _, _, tag -> out.label(tag) }
            }
        }
        return out.result()
    }

    private fun parseHtml(html: String, source: ExportSource): OtherAppExport.Links {
        val out = Collector(source)
        var archived = false
        for (element in htmlElements(html)) {
            when (element.name) {
                "h1" -> archived = source == ExportSource.Pocket && element.text.trim().equals("Read Archive", ignoreCase = true)
                "h3" -> out.label(element.text)
                "a" -> {
                    val date = element.attributes[if (source == ExportSource.Pocket) "time_added" else "add_date"]
                    out.link(element.attributes["href"].orEmpty(), element.text, date?.let(::epochSeconds), archived)
                    element.attributes["tags"]?.split(',')?.forEach(out::label)
                }
            }
        }
        return out.result()
    }

    /** Null when no entry has Omnivore's fields. Files joined end to end are read as one. */
    private fun parseOmnivore(json: String): OtherAppExport.Links? {
        val out = Collector(ExportSource.Omnivore)
        val entry = HashMap<String, String>()
        var recognised = false
        walkJsonStrings(
            json,
            onClose = { depth ->
                if (depth == 2) {
                    if ("url" in entry && "savedAt" in entry) recognised = true
                    val savedAt = entry["savedAt"]?.let(Instant::parseOrNull)?.takeIf { it.epochSeconds in 1..MAX_EPOCH_SECONDS }
                    out.link(entry["url"].orEmpty(), entry["title"].orEmpty(), savedAt, archived = entry["state"] == "Archived")
                    entry.clear()
                }
            },
        ) { depth, key, value ->
            if (depth == 2 && key != null && key in omnivoreFields) entry[key] = value
            if (depth == 3 && key == "labels") out.label(value)
        }
        return out.result().takeIf { recognised }
    }

    private fun parseText(text: String): OtherAppExport {
        if ('\u0000' in text) return OtherAppExport.Unrecognized // a binary file; links in one are metadata, not saved pages
        val urls = LinkCapturePolicy.linksIn(if (text.startsWith('<')) unescapeHtml(text) else text)
        if (urls.isEmpty()) return OtherAppExport.Unrecognized
        val out = Collector(ExportSource.Text)
        for (url in urls) out.link(url, title = "", addedAt = null, archived = false)
        return out.result()
    }

    private fun epochSeconds(value: String): Instant? =
        value.trim().toLongOrNull()?.takeIf { it in 1..MAX_EPOCH_SECONDS }?.let { Instant.fromEpochSeconds(it) }

    private class Collector(private val source: ExportSource) {
        private val links = ArrayList<OtherAppLink>()
        private val labels = HashSet<String>()
        private var skipped = 0

        fun link(rawUrl: String, title: String, addedAt: Instant?, archived: Boolean) {
            val url = rawUrl.trim()
            // A line break inside a URL means damaged quoting swallowed the rows after it.
            if (url.length > MAX_URL || url.any { it < ' ' } || LinkCapturePolicy.normalize(url) == null) {
                skipped++
                return
            }
            // Pocket writes the URL as the title of a page it could not read.
            val cleanTitle = title.replace(whitespace, " ").trim().takeIf { it.isNotEmpty() && it != url }
            links += OtherAppLink(url, cleanTitle?.take(LinkCapturePolicy.MAX_TITLE), addedAt, archived)
        }

        fun label(name: String) {
            name.trim().takeIf { it.isNotEmpty() }?.let(labels::add)
        }

        fun result() = OtherAppExport.Links(source, links, skipped, labels.size)
    }
}
