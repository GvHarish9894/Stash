package com.techgv.stash.core.domain.importing

import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportLink
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.domain.ImportSource.Bookmarks
import com.techgv.stash.core.domain.ImportSource.Instapaper
import com.techgv.stash.core.domain.ImportSource.Omnivore
import com.techgv.stash.core.domain.ImportSource.Pocket
import com.techgv.stash.core.domain.ImportSource.Text
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun link(url: String, title: String? = null, added: Long? = null, archived: Boolean = false) =
    ImportLink.Partial(url, title, added?.let { Instant.fromEpochSeconds(it) }, archived)

private class ExportCase(
    val name: String,
    val file: String,
    val source: ImportSource,
    val links: List<ImportLink>,
    val skipped: Int = 0,
    val labels: Int = 0,
)

/*
 * SYNTHETIC files: written to follow the documented formats (sources in OtherAppExportParser), not exported from the real
 * apps and holding no one's data.
 */

private val SYNTHETIC_POCKET_CSV = listOf(
    ExportCase(
        "Documented columns, unread and archive",
        "title,url,time_added,tags,status\n" +
            "First page,https://example.com/1,1600322788,,unread\n" +
            "\"Commas, and \"\"quotes\"\"\",https://example.com/2?a=1&b=2,1600172739,kotlin|slow reading,archive\n",
        Pocket,
        listOf(
            link("https://example.com/1", "First page", 1600322788),
            link("https://example.com/2?a=1&b=2", "Commas, and \"quotes\"", 1600172739, archived = true),
        ),
        labels = 2,
    ),
    ExportCase(
        "Variant with a byte order mark, capitalised names and a cursor column",
        "\uFEFFTitle,URL,time_added,cursor,tags,status\r\nPage,https://example.com/1,1684913522,MTY4,reading|tech,archive\r\n",
        Pocket,
        listOf(link("https://example.com/1", "Page", 1684913522, archived = true)),
        labels = 2,
    ),
    ExportCase(
        "Reordered and missing columns",
        "url,time_added\nhttps://example.com/1,1600322788",
        Pocket,
        listOf(link("https://example.com/1", added = 1600322788)),
    ),
    ExportCase(
        "Line breaks inside a quoted title, every line ending, blank lines",
        "title,url,time_added,tags,status\r\n\"Two\r\n\r\nlines\",https://example.com/1,1,,unread\r\r\n" +
            "B,https://example.com/2,2,,unread\r\n\nC,https://example.com/3,3,,unread",
        Pocket,
        listOf(
            link("https://example.com/1", "Two lines", 1),
            link("https://example.com/2", "B", 2),
            link("https://example.com/3", "C", 3),
        ),
    ),
    ExportCase(
        "A title that repeats the URL is no title",
        "title,url,time_added,tags,status\nhttps://example.com/1,https://example.com/1,1600322788,,unread",
        Pocket,
        listOf(link("https://example.com/1", added = 1600322788)),
    ),
    ExportCase(
        "Rows without a usable URL are counted; a short row and an unknown status are unread",
        "title,url,time_added,tags,status\nJs,javascript:alert(1),1,,unread\nData,\"data:text/html,x\",1,,unread\n" +
            "Relative,/read/1,1,,unread\nNone,,1,,unread\nShort,https://example.com/s\nOdd,https://example.com/o,1,,later",
        Pocket,
        listOf(link("https://example.com/s", "Short"), link("https://example.com/o", "Odd", 1)),
        skipped = 4,
    ),
    ExportCase(
        "Dates that are missing, not a number, negative, zero or in milliseconds give no date",
        "url,time_added\nhttps://a.com,\nhttps://b.com,soon\nhttps://c.com,-5\nhttps://d.com,0\nhttps://e.com,1600322788000",
        Pocket,
        listOf("https://a.com", "https://b.com", "https://c.com", "https://d.com", "https://e.com").map { link(it) },
    ),
    ExportCase(
        "A quote that never closes loses the rest of the file, not the rows before it",
        "url,time_added\nhttps://example.com/1,1\n\"https://example.com/2,2\nhttps://example.com/3,3",
        Pocket,
        listOf(link("https://example.com/1", added = 1)),
        skipped = 1,
    ),
    ExportCase(
        "A link listed again is one link: first place and date, a title from either, archived when either is",
        "title,url,time_added,tags,status\n,https://example.com/1?utm_source=x,1,,unread\nB,https://example.com/2,2,,archive\n" +
            "One,https://EXAMPLE.com/1/,3,,archive\nOther,https://example.com/2,4,,unread",
        Pocket,
        listOf(link("https://example.com/1?utm_source=x", "One", 1, archived = true), link("https://example.com/2", "B", 2, archived = true)),
    ),
)

private val SYNTHETIC_POCKET_HTML = listOf(
    ExportCase(
        "Unread and Read Archive sections",
        """
        <!DOCTYPE html>
        <html>
            <!--So long and thanks for all the fish-->
            <head>
                <meta http-equiv="Content-Type" content="text/html; charset=UTF-8" />
                <title>Pocket Export</title>
            </head>
            <body>
                <h1>Unread</h1>
                <ul>
                    <li><a href="https://example.com/1?a=1&amp;b=2" time_added="1688628695" tags="kotlin,ui">Tom &amp; Jerry</a></li>
                    <li><a href="https://example.com/2" tags="">https://example.com/2</a></li>
                </ul>
                <h1>Read Archive</h1>
                <ul>
                    <li><a href="https://example.com/3" time_added="1688627412" tags="ui">Third</a></li>
                    <li><a href="javascript:void(0)" time_added="1688627412" tags="">Script</a></li>
                </ul>
            </body>
        </html>
        """.trimIndent(),
        Pocket,
        listOf(
            link("https://example.com/1?a=1&b=2", "Tom & Jerry", 1688628695),
            link("https://example.com/2"),
            link("https://example.com/3", "Third", 1688627412, archived = true),
        ),
        skipped = 1,
        labels = 2,
    ),
    ExportCase(
        "Recognised by time_added when the title is missing",
        "<h1>Read Archive</h1><ul><li><a href='https://example.com/1' time_added=1688627412 tags=x>One</a></ul>",
        Pocket,
        listOf(link("https://example.com/1", "One", 1688627412, archived = true)),
        labels = 1,
    ),
)

private val SYNTHETIC_INSTAPAPER = listOf(
    ExportCase(
        "Newer export with Timestamp and Tags",
        "URL,Title,Selection,Folder,Timestamp,Tags\n" +
            "https://example.com/1,One,,Unread,1700000001,\"[]\"\n" +
            "https://example.com/2,Two,\"Some, text\",Archive,1700000002,\"[\"\"react\"\",\"\"caf\\u00e9\"\"]\"\n" +
            "https://example.com/3,Three,,Starred,1700000003,\"[\"\"react\"\"]\"\n" +
            "https://example.com/4,Four,,Recipes,not-a-timestamp,\n",
        Instapaper,
        listOf(
            link("https://example.com/1", "One", 1700000001),
            link("https://example.com/2", "Two", 1700000002, archived = true),
            link("https://example.com/3", "Three", 1700000003),
            link("https://example.com/4", "Four"),
        ),
        labels = 4, // react, café, Starred, Recipes
    ),
    ExportCase(
        "Older export with four columns, and a text note without a URL",
        "URL,Title,Selection,Folder\r\nhttps://example.com/1,One,,Archive\r\n,Note,Just text,Unread\r\n",
        Instapaper,
        listOf(link("https://example.com/1", "One", archived = true)),
        skipped = 1,
    ),
)

private val SYNTHETIC_BOOKMARKS = listOf(
    ExportCase(
        "Chrome: folders, icons, escaped text",
        "<!DOCTYPE NETSCAPE-Bookmark-file-1>\r\n<!-- This is an automatically generated file.\r\n     DO NOT EDIT! -->\r\n" +
            "<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\r\n<TITLE>Bookmarks</TITLE>\r\n" +
            "<H1>Bookmarks</H1>\r\n<DL><p>\r\n" +
            "    <DT><H3 ADD_DATE=\"1600000000\" LAST_MODIFIED=\"0\" PERSONAL_TOOLBAR_FOLDER=\"true\">Bookmarks bar</H3>\r\n    <DL><p>\r\n" +
            "        <DT><A HREF=\"https://example.com/?a=1&amp;b=2\" ADD_DATE=\"1600000001\" ICON=\"data:image/png;base64,iVBOR>w0K\">It&#39;s &lt;b&gt; &quot;x&quot;</A>\r\n" +
            "        <DT><A HREF=\"javascript:alert(1)\" ADD_DATE=\"1600000002\">Bookmarklet</A>\r\n    </DL><p>\r\n</DL><p>\r\n",
        Bookmarks,
        listOf(link("https://example.com/?a=1&b=2", "It's <b> \"x\"", 1600000001)),
        skipped = 1,
        labels = 1,
    ),
    ExportCase(
        "Firefox: URL not escaped, tags, descriptions, place: queries",
        "<!DOCTYPE NETSCAPE-Bookmark-file-1>\n<TITLE>Bookmarks</TITLE>\n<H1>Bookmarks Menu</H1>\n<DL><p>\n" +
            "<DT><A HREF=\"place:sort=8\" ADD_DATE=\"1600000000\">Most visited</A>\n" +
            "<DT><A HREF=\"https://example.com/?a=1&copy=2&lt=3\" ADD_DATE=\"1600000001\" TAGS=\"news,kotlin\">News</A>\n" +
            "<DD>A description that is not part of the title\n<HR>\n<DT><A HREF=\"https://example.com/2\">No date</A>\n</DL>",
        Bookmarks,
        listOf(link("https://example.com/?a=1&copy=2&lt=3", "News", 1600000001), link("https://example.com/2", "No date")),
        skipped = 1,
        labels = 2,
    ),
    ExportCase(
        "Lowercase markup and single quotes; an h1 called Read Archive means nothing here",
        "<!doctype netscape-bookmark-file-1>\n<h1>Read Archive</h1>\n<dt><h3 folded>Reading</h3>\n<dl><p><dt><a href='http://example.com/1'>One</a></dl>",
        Bookmarks,
        listOf(link("http://example.com/1", "One")),
        labels = 1,
    ),
    ExportCase(
        "Damaged markup: missing end tags, a stray <, a comment with a link, a file cut off in a tag",
        "<!DOCTYPE NETSCAPE-Bookmark-file-1><DL><!-- <A HREF=\"https://hidden.example.com\">no</A> -->" +
            "<DT><A HREF=\"https://example.com/1\">a < b<DT><A HREF = https://example.com/2 HREF=\"https://other.example.com\" / >Two</A>" +
            "<A NAME=x></A><DT><A HREF=\"https://example.com/3\">Three</A><DT><A HREF=\"https://exam",
        Bookmarks,
        listOf(link("https://example.com/1", "a < b"), link("https://example.com/2", "Two"), link("https://example.com/3", "Three")),
        skipped = 1,
    ),
)

private const val OMNIVORE_ENTRY =
    """{"id":"1","slug":"one-1","title":"One \"quoted\" \u00e9\n\/","description":"See https://no.example.com","author":null,
    "url":"https://example.com/1?a=1\u0026b=2","state":"Archived","readingProgress":0,"thumbnail":"https://img.example.com/1.jpg",
    "labels":["RSS","Tech"],"savedAt":"2024-10-29T16:30:11.000Z","updatedAt":"2024-10-31T13:01:28.320Z","publishedAt":null}"""

private val SYNTHETIC_OMNIVORE = listOf(
    ExportCase(
        "Archived, Active and Unknown states; labels; an entry without a link",
        """[$OMNIVORE_ENTRY,
          {"slug":"two","title":"Two","url":"https://example.com/2","state":"Active","labels":[],"savedAt":"2024-10-29T16:30:11.000Z"},
          {"slug":"three","title":null,"url":"https://example.com/3","state":"Unknown","labels":["RSS"],"savedAt":"yesterday"},
          {"slug":"four","title":"Four","url":null,"state":"Active","labels":[],"savedAt":"2024-10-29T16:30:11.000Z"}]""",
        Omnivore,
        listOf(
            link("https://example.com/1?a=1&b=2", "One \"quoted\" é /", 1730219411, archived = true),
            link("https://example.com/2", "Two", 1730219411),
            link("https://example.com/3"),
        ),
        skipped = 1,
        labels = 2,
    ),
    ExportCase(
        "Several metadata files joined end to end, the last one cut off",
        """[$OMNIVORE_ENTRY][{"url":"https://example.com/2","savedAt":"2024-10-29T16:30:11.000Z"}][{"url":"https://exam""",
        Omnivore,
        listOf(
            link("https://example.com/1?a=1&b=2", "One \"quoted\" é /", 1730219411, archived = true),
            link("https://example.com/2", added = 1730219411),
        ),
        labels = 2,
    ),
)

private val SYNTHETIC_TEXT = listOf(
    ExportCase(
        "Every link in order, cleaned like a shared link, once each",
        "Read later:\n- https://b.example.com/two?utm_source=x\n- (https://a.example.com/one).\n" +
            "https://B.example.com/two/ and https://www.google.com/url?q=https%3A%2F%2Fc.example.com%2F3 ftp://d.example.com",
        Text,
        listOf(link("https://b.example.com/two"), link("https://a.example.com/one"), link("https://c.example.com/3")),
    ),
    ExportCase(
        "A web page gives the links people can follow, not the addresses in its markup and scripts",
        "<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.0 Strict//EN\" \"http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd\">\n" +
            "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><link rel=\"stylesheet\" href=\"https://cdn.example.com/a.css\">" +
            "<script src=\"https://cdn.example.com/a.js\"></script><style>a[href^=\"https://style.example.com\"]{}</style></head><body>" +
            "<SCRIPT>for (i=0; i<n; i++) { x = \"<a href='https://script.example.com'>\"; }</script><h3>Links</h3><a href=\"/about\">About</a>" +
            "<a href=\"https://example.com/?a=1&amp;b=2\"><img src=\"https://img.example.com/1.png\"></a>" +
            "<a class=t href=\"https://example.com/?a=1&amp;b=2\"><h3>The <b>headline</b></h3></a> https://text.example.com</body></html>",
        Text,
        listOf(link("https://example.com/?a=1&b=2", "The headline")),
    ),
    ExportCase(
        "HTML without a link to follow: every URL in it, entities decoded",
        "<html><body><a href=\"#top\">Top</a> https://example.com/?a=1&amp;b=2 &#8212; https://example.com/2</body></html>",
        Text,
        listOf(link("https://example.com/?a=1&b=2"), link("https://example.com/2")),
    ),
    ExportCase(
        "JSON that is no known export",
        """[{"href":"https://example.com/1","description":"One"},["https://example.com/2"]]""",
        Text,
        listOf(link("https://example.com/1"), link("https://example.com/2")),
    ),
    ExportCase(
        "An object that is not Stash's export",
        """{"format":"other","nested":{"format":"stash-export"},"link":"https://example.com/1"}""",
        Text,
        listOf(link("https://example.com/1")),
    ),
    ExportCase(
        "The CSV of another app: its url and title columns, whatever follows them",
        "id,Title,note,URL,folder,created,tags\n1,\"One, two\",\"See https://no.example.com\",https://example.com/1,Unsorted,2024-01-01,a\n" +
            "2,,,https://example.com/2,Unsorted,2024-01-02,b\n3,No link,,,,,\n",
        Text,
        listOf(link("https://example.com/1", "One, two"), link("https://example.com/2")),
        skipped = 1,
    ),
    ExportCase(
        "A url column without a usable link: the links elsewhere in the text",
        "url,note\nexample.com/1,see https://example.com/1\n",
        Text,
        listOf(link("https://example.com/1")),
    ),
    ExportCase(
        "An opening quote that never closes, before what would be a header",
        "\"notes\nurl,title\nhttps://example.com/1 and more",
        Text,
        listOf(link("https://example.com/1")),
    ),
    ExportCase(
        "A link too long to be real is skipped",
        "https://example.com/${"x".repeat(9_000)} https://example.com/1",
        Text,
        listOf(link("https://example.com/1")),
        skipped = 1,
    ),
)

class OtherAppExportParserTest {
    private suspend fun check(cases: List<ExportCase>) {
        for (case in cases) {
            val content = assertIs<ImportCheck.Ready>(OtherAppExportParser.parse(case.file), case.name).content
            assertEquals(case.links, content.links.toList(), case.name)
            assertEquals(
                listOf(case.source, case.links.size, case.skipped, case.labels),
                listOf(content.source, content.linkCount, content.skipped, content.droppedLabels),
                case.name,
            )
        }
    }

    @Test
    fun pocketCsv() = runTest { check(SYNTHETIC_POCKET_CSV) }

    @Test
    fun pocketHtml() = runTest { check(SYNTHETIC_POCKET_HTML) }

    @Test
    fun instapaperCsv() = runTest { check(SYNTHETIC_INSTAPAPER) }

    @Test
    fun netscapeBookmarks() = runTest { check(SYNTHETIC_BOOKMARKS) }

    @Test
    fun omnivoreMetadata() = runTest { check(SYNTHETIC_OMNIVORE) }

    @Test
    fun otherText() = runTest { check(SYNTHETIC_TEXT) }

    @Test
    fun aZipIsKnownByItsFirstBytes() {
        val signature = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        assertTrue(OtherAppExportParser.isZip(signature + "part_000000.csv".encodeToByteArray()))
        assertFalse(OtherAppExportParser.isZip(signature.copyOf(3)))
        assertFalse(OtherAppExportParser.isZip("PKs,url".encodeToByteArray()))
    }

    @Test
    fun filesWithNothingToImportAreNoExports() {
        val files = mapOf(
            "empty" to "",
            "byte order mark only" to "\uFEFF",
            "blank" to " \r\n\t ",
            "no link" to "Just some notes, nothing more",
            "a Pocket file with only its header" to "title,url,time_added,tags,status\n",
            "bookmarks that are all scripts" to
                "<!DOCTYPE NETSCAPE-Bookmark-file-1><DT><A HREF=\"javascript:open('https://example.com')\">Bookmarklet</A>",
            "binary with a link in its metadata" to "\u0089PNG\u0000\u0000 http://ns.adobe.com/xap/1.0/",
        )
        for ((name, file) in files) assertEquals(ImportCheck.NotAnExport, OtherAppExportParser.parse(file), name)
    }

    @Test
    fun aFileThatSaysItIsAStashExportIsADamagedOne() {
        // A whole one never gets here.
        val files = listOf(
            """{"format":"stash-export","version":1,"items":[{"url":"https://example.com/1"}""",
            "\uFEFF{\n  \"items\": [ { \"url\": \"https://example.com/1\" } ],\n  \"format\" : \"stash-export\"\n",
        )
        for (file in files) assertEquals(ImportCheck.Unreadable, OtherAppExportParser.parse(file), file)
    }

    @Test
    fun aLongTitleIsCapped() = runTest {
        check(listOf(ExportCase("long", "url,title\nhttps://example.com/1,${"x".repeat(600)}", Text, listOf(link("https://example.com/1", "x".repeat(500))))))
    }

    @Test
    fun htmlEntities() {
        val cases = mapOf(
            "&amp;&LT;&gt;&quot;&apos;a&nbsp;b" to "&<>\"'a b",
            "&#39;&#x27;&#X2014;&#x1F600;" to "''—😀",
            "&amp;lt;" to "&lt;",
            "&eacute; &unknown; & &; &copy=1 &amp" to "&eacute; &unknown; & &; &copy=1 &amp",
            "&#0; &#xD800; &#x110000; &#99999999999; &#; &#x;" to "&#0; &#xD800; &#x110000; &#99999999999; &#; &#x;",
            "&#x10FFFF;" to "\uDBFF\uDFFF",
        )
        for ((text, expected) in cases) assertEquals(expected, unescapeHtml(text), text)
    }

    @Test
    fun brokenJsonGivesWhatCanBeRead() {
        val cases = mapOf(
            """["\u00e9\b\f\r\t\x"]""" to listOf("é\b\u000C\r\tx"),
            """["\u12", "\uZZZZ", "a"]""" to listOf("\uFFFD", "\uFFFDZZZZ", "a"),
            """]]}["a"""" to listOf("a"),
            """["open""" to listOf("open"),
            """["end\""" to listOf("end\\"),
            """["cut\u00""" to listOf("cut\uFFFD"),
        )
        for ((json, expected) in cases) {
            val strings = buildList { walkJsonStrings(json) { _, _, value -> add(value) } }
            assertEquals(expected, strings, json)
        }
    }
}
