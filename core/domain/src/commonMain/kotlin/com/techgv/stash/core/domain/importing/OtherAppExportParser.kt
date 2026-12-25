package com.techgv.stash.core.domain.importing

import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportLink
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.domain.LinkCapturePolicy
import kotlinx.coroutines.flow.asFlow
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
 *
 * Any other file counts as [ImportSource.Text], all unread: a CSV with a `url` column gives that column and `title`, an
 * HTML page its `<a href>` links, and everything else (also those two when that finds nothing) every http(s) URL in the
 * text.
 */
object OtherAppExportParser {
    /** A format's marker, or the header of a CSV, is within its first lines. */
    private const val HEAD_CHARS = 4_096

    /** RFC 9110 asks software to support URLs of at least 8,000 bytes; a longer one is junk. */
    private const val MAX_URL = 8_192

    /** 2100-01-01. A date outside 1970–2100 is a broken value or another unit, such as milliseconds. */
    private const val MAX_EPOCH_SECONDS = 4_102_444_800

    private val zipSignature = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val omnivoreFields = setOf("title", "url", "state", "savedAt")
    private val whitespace = Regex("""\s+""")

    /** Whether a file that starts with [head] is a zip, as the exports of Pocket and Omnivore arrive. */
    fun isZip(head: ByteArray): Boolean = head.size >= zipSignature.size && zipSignature.indices.all { head[it] == zipSignature[it] }

    /**
     * Reads the whole text of a file that could not be read as a Stash export (one that says it is one is damaged). Each
     * link comes once by its dedupe key, in the place and with the date of its first entry; it is archived when any entry
     * is. Takes time in proportion to the file's size, so call it off the main thread.
     */
    fun parse(file: String): ImportCheck {
        val text = file.removePrefix("\uFEFF").trimStart()
        val head = text.take(HEAD_CHARS)
        return when {
            text.startsWith('{') && isStashExport(text) -> ImportCheck.Unreadable
            text.startsWith('[') -> parseOmnivore(text)
            !text.startsWith('<') -> parseCsv(text, head)
            head.contains("NETSCAPE-Bookmark-file", ignoreCase = true) -> parseHtml(text, ImportSource.Bookmarks)
            head.contains("<title>Pocket Export", ignoreCase = true) || head.contains(" time_added=", ignoreCase = true) ->
                parseHtml(text, ImportSource.Pocket)
            else -> parseHtml(text, ImportSource.Text)
        } ?: parseText(text) ?: ImportCheck.NotAnExport
    }

    private fun isStashExport(text: String): Boolean {
        var found = false
        walkJsonStrings(text) { depth, key, value -> if (depth == 1 && key == "format" && value == "stash-export") found = true }
        return found
    }

    /** The header is looked for in [head] only, so a file that opens with a quote and never closes it is not read as a cell. */
    private fun parseCsv(text: String, head: String): ImportCheck? {
        val header = csvRows(head).firstOrNull().orEmpty().map { it.trim().lowercase() }
        val source = when {
            "url" !in header -> return null
            "time_added" in header -> ImportSource.Pocket
            // Raindrop's CSV also has url, title and folder; only Instapaper has a selection.
            "selection" in header && "folder" in header -> ImportSource.Instapaper
            else -> ImportSource.Text
        }
        val out = Collector(source)
        for (row in csvRows(text).drop(1)) {
            fun cell(column: String) = row.getOrElse(header.indexOf(column)) { "" }
            when (source) {
                ImportSource.Pocket -> {
                    val archived = cell("status").trim().equals("archive", ignoreCase = true)
                    out.link(cell("url"), cell("title"), epochSeconds(cell("time_added")), archived)
                    cell("tags").split('|').forEach(out::label)
                }
                ImportSource.Instapaper -> {
                    val folder = cell("folder").trim()
                    out.link(cell("url"), cell("title"), epochSeconds(cell("timestamp")), archived = folder == "Archive")
                    if (folder != "Archive" && folder != "Unread") out.label(folder)
                    walkJsonStrings(cell("tags")) { _, _, tag -> out.label(tag) }
                }
                else -> out.link(cell("url"), cell("title"))
            }
        }
        return out.result()
    }

    private fun parseHtml(html: String, source: ImportSource): ImportCheck? {
        val out = Collector(source)
        val names = when (source) {
            ImportSource.Pocket -> setOf("a", "h1")
            ImportSource.Bookmarks -> setOf("a", "h3")
            else -> setOf("a")
        }
        var archived = false
        for (element in htmlElements(html, names)) {
            when (element.name) {
                "h1" -> archived = element.text.trim().equals("Read Archive", ignoreCase = true)
                "h3" -> out.label(element.text)
                "a" -> {
                    val date = element.attributes[if (source == ImportSource.Pocket) "time_added" else "add_date"]
                    out.link(element.attributes["href"].orEmpty(), element.text, date?.let(::epochSeconds), archived)
                    element.attributes["tags"]?.split(',')?.forEach(out::label)
                }
            }
        }
        // The menus and page anchors of a web page are no entries the user would miss.
        if (source == ImportSource.Text) out.skipped = 0
        return out.result()
    }

    /** Null when no entry has Omnivore's fields. Files joined end to end are read as one. */
    private fun parseOmnivore(json: String): ImportCheck? {
        val out = Collector(ImportSource.Omnivore)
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
        return if (recognised) out.result() else null
    }

    private fun parseText(text: String): ImportCheck? {
        if ('\u0000' in text) return null // a binary file; links in one are metadata, not saved pages
        val out = Collector(ImportSource.Text)
        LinkCapturePolicy.linksIn(if (text.startsWith('<')) unescapeHtml(text) else text).forEach { out.link(it) }
        return out.result()
    }

    private fun epochSeconds(value: String): Instant? =
        value.trim().toLongOrNull()?.takeIf { it in 1..MAX_EPOCH_SECONDS }?.let { Instant.fromEpochSeconds(it) }

    private class Collector(private val source: ImportSource) {
        /** By dedupe key. */
        private val links = LinkedHashMap<String, ImportLink.Partial>()
        private val labels = HashSet<String>()
        var skipped = 0

        fun link(rawUrl: String, rawTitle: String = "", addedAt: Instant? = null, archived: Boolean = false) {
            val url = rawUrl.trim()
            // A line break inside a URL means damaged quoting swallowed the rows after it.
            val key = if (url.length > MAX_URL || url.any { it < ' ' }) null else LinkCapturePolicy.normalize(url)
            if (key == null) {
                skipped++
                return
            }
            // Pocket writes the URL as the title of a page it could not read.
            val title = rawTitle.replace(whitespace, " ").trim().takeIf { it.isNotEmpty() && it != url }?.take(LinkCapturePolicy.MAX_TITLE)
            val first = links[key]
            links[key] = first?.copy(title = first.title ?: title, archived = first.archived || archived)
                ?: ImportLink.Partial(url, title, addedAt, archived)
        }

        fun label(name: String) {
            name.trim().takeIf { it.isNotEmpty() }?.let(labels::add)
        }

        /** Null when a file of no known app gave nothing this way: it may still hold links elsewhere in its text. */
        fun result(): ImportCheck? = when {
            links.isNotEmpty() -> ImportCheck.Ready(
                ImportContent(source, links.size, links.values.toList().asFlow(), skipped = skipped, droppedLabels = labels.size),
            )
            source == ImportSource.Text -> null
            else -> ImportCheck.NotAnExport
        }
    }
}
