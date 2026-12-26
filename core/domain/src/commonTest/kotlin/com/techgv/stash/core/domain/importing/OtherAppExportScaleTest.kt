package com.techgv.stash.core.domain.importing

import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportLink
import com.techgv.stash.core.domain.ImportSource
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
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

    private fun parse(name: String, file: String): ImportCheck {
        val (result, took) = measureTimedValue { OtherAppExportParser.parse(file) }
        println("${took.inWholeMilliseconds} ms  ${file.length / 1_000} kB  $name")
        assertTrue(took < bound, "$name took $took")
        return result
    }

    private fun rows(header: String, row: (Int) -> String) = buildString {
        append(header).append('\n')
        repeat(50_000) { append(row(it)).append('\n') }
    }

    private suspend fun assertAllRead(result: ImportCheck, source: ImportSource): ImportContent {
        val content = assertIs<ImportCheck.Ready>(result).content
        assertEquals(source, content.source)
        assertEquals(50_000, content.linkCount)
        assertEquals(0, content.skipped)
        val last = assertIs<ImportLink.Partial>(content.links.toList().last())
        assertEquals("https://example.com/articles/49999?a=1&b=2", last.url)
        assertEquals("Title, number 49999", last.title)
        return content
    }

    @Test
    fun fiftyThousandPocketRows() = runTest {
        val file = rows("title,url,time_added,tags,status") {
            "\"Title, number $it\",https://example.com/articles/$it?a=1&b=2,${1_600_000_000 + it},tag${it % 100}|x,${if (it % 2 == 0) "unread" else "archive"}"
        }
        val content = assertAllRead(parse("Pocket CSV", file), ImportSource.Pocket)
        assertEquals(101, content.droppedLabels)
        assertEquals(25_000, content.links.toList().count { (it as ImportLink.Partial).archived })
    }

    @Test
    fun fiftyThousandInstapaperRows() = runTest {
        val file = rows("URL,Title,Selection,Folder,Timestamp,Tags") {
            "https://example.com/articles/$it?a=1&b=2,\"Title, number $it\",,Unread,${1_600_000_000 + it},\"[\"\"tag${it % 100}\"\"]\""
        }
        assertAllRead(parse("Instapaper CSV", file), ImportSource.Instapaper)
    }

    @Test
    fun twentyMegabytesOfBookmarksWithIcons() = runTest {
        val icon = "iVBORw0KGgo".repeat(28)
        val file = rows("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n<DL><p>") {
            "<DT><A HREF=\"https://example.com/articles/$it?a=1&amp;b=2\" ADD_DATE=\"1600000000\" ICON=\"data:image/png;base64,$icon\">Title, number $it</A>"
        }
        assertTrue(file.length > 20_000_000)
        assertAllRead(parse("Bookmarks", file), ImportSource.Bookmarks)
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
            "a first quote that never closes" to "\"" + "url,title\n".repeat(n / 10),
            "quotes only" to pocket + "\"".repeat(n),
            "cells that open a quote" to pocket + "\"a,".repeat(n / 3),
            "a title of spaces" to pocket + " ".repeat(n) + "x,https://example.com,1",
            "tags that never end" to bookmarks + "<a ".repeat(n / 3),
            "comments that never end" to bookmarks + "<!--".repeat(n / 4),
            "attribute quotes that never end" to bookmarks + "<a href=\"x\" y=\"".repeat(n / 15),
            "scripts that never end" to "<html><a href=x>" + "<script>".repeat(n / 8),
            "empty scripts" to "<html>" + "<script></script>".repeat(n / 17),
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
