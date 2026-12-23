package com.techgv.stash.core.domain.importing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/**
 * Large and hostile files, all SYNTHETIC. The bound only separates linear from quadratic work, so that it holds on the iOS
 * simulator of a shared CI runner: quadratic work on these sizes takes from many minutes to days.
 */
class OtherAppExportScaleTest {
    private val bound = 60.seconds

    private fun parse(name: String, file: String): OtherAppExport {
        val bytes = file.encodeToByteArray()
        val (result, took) = measureTimedValue { OtherAppExportParser.parse(bytes) }
        println("${took.inWholeMilliseconds} ms  ${bytes.size / 1_000} kB  $name")
        assertTrue(took < bound, "$name took $took")
        return result
    }

    private fun rows(header: String, row: (Int) -> String) = buildString {
        append(header).append('\n')
        repeat(50_000) { append(row(it)).append('\n') }
    }

    private fun assertAllRead(result: OtherAppExport, source: ExportSource) {
        val links = assertIs<OtherAppExport.Links>(result)
        assertEquals(source, links.source)
        assertEquals(50_000, links.links.size)
        assertEquals(0, links.skipped)
        assertEquals("https://example.com/articles/49999?a=1&b=2", links.links.last().url)
        assertEquals("Title, number 49999", links.links.last().title)
    }

    @Test
    fun fiftyThousandPocketRows() {
        val file = rows("title,url,time_added,tags,status") {
            "\"Title, number $it\",https://example.com/articles/$it?a=1&b=2,${1_600_000_000 + it},tag${it % 100}|x,${if (it % 2 == 0) "unread" else "archive"}"
        }
        val result = parse("Pocket CSV", file)
        assertAllRead(result, ExportSource.Pocket)
        assertEquals(101, (result as OtherAppExport.Links).droppedLabels)
        assertEquals(25_000, result.links.count { it.archived })
    }

    @Test
    fun fiftyThousandInstapaperRows() {
        val file = rows("URL,Title,Selection,Folder,Timestamp,Tags") {
            "https://example.com/articles/$it?a=1&b=2,\"Title, number $it\",,Unread,${1_600_000_000 + it},\"[\"\"tag${it % 100}\"\"]\""
        }
        assertAllRead(parse("Instapaper CSV", file), ExportSource.Instapaper)
    }

    @Test
    fun twentyMegabytesOfBookmarksWithIcons() {
        val icon = "iVBORw0KGgo".repeat(28)
        val file = rows("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n<DL><p>") {
            "<DT><A HREF=\"https://example.com/articles/$it?a=1&amp;b=2\" ADD_DATE=\"1600000000\" ICON=\"data:image/png;base64,$icon\">Title, number $it</A>"
        }
        assertTrue(file.length > 20_000_000)
        assertAllRead(parse("Bookmarks", file), ExportSource.Bookmarks)
    }

    @Test
    fun hostileFilesTakeLinearTime() {
        val n = 2_000_000
        val pocket = "title,url,time_added\n"
        val bookmarks = "<!DOCTYPE NETSCAPE-Bookmark-file-1>"
        val files = mapOf(
            "one line without a break" to "x".repeat(n),
            "commas only" to pocket + ",".repeat(n),
            "a first line of commas" to ",".repeat(n),
            "quotes only" to pocket + "\"".repeat(n),
            "cells that open a quote" to pocket + "\"a,".repeat(n / 3),
            "a title of spaces" to pocket + " ".repeat(n) + "x,https://example.com,1",
            "tags that never end" to bookmarks + "<a ".repeat(n / 3),
            "comments that never end" to bookmarks + "<!--".repeat(n / 4),
            "attribute quotes that never end" to bookmarks + "<a href=\"x\" y=\"".repeat(n / 15),
            "bare <" to bookmarks + "<a href=x>" + "<".repeat(n),
            "bare &" to bookmarks + "<a href=x>" + "&".repeat(n),
            "unfinished entities" to bookmarks + "<a href=x>" + "&#x1F60".repeat(n / 7),
            "links without an end tag" to bookmarks + "<a href=x>".repeat(n / 10),
            "deeply nested arrays" to "[".repeat(n),
            "deeply nested objects" to "{\"a\":".repeat(n / 5),
            "JSON escapes" to "[{\"url\":\"" + "\\u00".repeat(n / 5),
            "one URL" to "https://example.com/" + "a".repeat(n),
            "one host" to "https://" + "a.".repeat(n / 2),
            "schemes only" to "https://".repeat(n / 8),
            "scheme beginnings" to "http".repeat(n / 4),
            "short URLs" to "http://a.b ".repeat(n / 11),
            "closing brackets" to "https://example.com/" + ")".repeat(n),
        )
        for ((name, file) in files) parse(name, file)
    }
}
