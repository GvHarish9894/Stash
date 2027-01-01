package com.techgv.stash.core.database

import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.techgv.stash.core.domain.SearchMatcher
import com.techgv.stash.core.domain.ShelfFilter
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.ShelfSort
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.savedItem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.runTest

/**
 * The database opens from an empty file, from a file it wrote earlier, and from a file of every released version, built
 * from its exported schema: version 1 is what v1.0.0 has on its users' devices.
 */
class StashDatabaseSchemaTest {
    private val path = temporaryDatabasePath()

    @AfterTest
    fun deleteFiles() = deleteDatabaseFiles(path)

    private suspend fun StashDatabase.search(text: String): List<String> =
        savedItemDao().shelf(ShelfFilter.All, ShelfSort.Newest, ftsMatch(SearchMatcher.tokens(text))).loadAllIds()

    @Test
    fun opensFromAnEmptyFile() = runTest {
        BundledSQLiteDriver().open(path).close() // creates a zero-byte file

        val database = fileDatabase(path)
        database.insertItems(listOf(savedItem("a")))

        assertEquals("a", database.savedItemDao().get("a")?.id)
        database.close()
    }

    /** A version-1 file holding [version1Rows], and those rows as SQLite reads them. */
    private fun createVersion1File(): Map<String, List<Map<String, String?>>> {
        val connection = migrationTestHelper(path).createDatabase(1)
        version1Rows.forEach(connection::execSQL)
        return connection.rows().also { connection.close() }
    }

    @Test
    fun aVersion1FileKeepsEveryValueAndHasNoProgressYet() = runTest {
        val before = createVersion1File()
        assertEquals(emptyList(), before.filterValues { it.isEmpty() }.keys.toList(), "every table holds something to lose")

        fileDatabase(path).apply {
            assertNotNull(savedItemDao().get("hindi")) // the first query opens the file and migrates it
            close()
        }

        val connection = BundledSQLiteDriver().open(path)
        val after = connection.rows()
        connection.close()
        val expected = before.mapValues { (table, rows) -> if (table == "saved_item") rows.map { it + ("read_progress" to null) } else rows }
        assertEquals(expected, after)
    }

    @Test
    fun aMigratedShelfReadsSearchesAndFollowsLaterChanges() = runTest {
        createVersion1File()
        val database = fileDatabase(path)
        val dao = database.savedItemDao()

        val hindi = savedItem(
            "hindi", title = "हिंदी समाचार", description = "About it", imageUrl = "https://img.example/1.jpg", faviconUrl = "https://example.com/f.ico",
            sourceApp = "com.android.chrome", readingMinutes = 7,
        )
        assertEquals(hindi, dao.get("hindi")?.toModel())
        assertEquals(
            listOf(ItemLifecycle.Unread, ItemLifecycle.Read, ItemLifecycle.Archived, ItemLifecycle.Deleted),
            listOf("hindi", "read", "archived", "deleted").map { dao.get(it)?.toModel()?.lifecycle },
        )
        assertEquals("<p>Saved text</p>", database.articleContentDao().get("read")?.extractedHtml)
        assertEquals(listOf("hindi"), database.search("हिं"))
        assertEquals(listOf("read"), database.search("slow read"))

        // The search index is fed by triggers, which Room drops for the migration and makes again after it.
        dao.upsert(listOf(hindi.copy(title = "Kotlin notes").toEntity()))
        assertEquals(1, dao.setReadProgress("read", 0.4f))
        assertEquals(emptyList(), database.search("हिं"))
        assertEquals(listOf("hindi"), database.search("kotlin"))
        assertEquals(listOf("read"), database.search("slow read"))
        database.useWriterConnection { it.usePrepared("INSERT INTO saved_item_fts(saved_item_fts) VALUES('integrity-check')") { check -> check.step() } }
        assertEquals(0.4f, dao.get("read")?.readProgress)
        database.close()
    }

    @Test
    fun reopensAFileItWroteEarlier() = runTest {
        fileDatabase(path).apply {
            insertItems(listOf(savedItem("a")))
            close()
        }

        val reopened = fileDatabase(path)

        assertEquals(savedItem("a"), reopened.savedItemDao().get("a")?.toModel())
        reopened.close()
    }

    private companion object {
        val now = FIXTURE_NOW.toEpochMilliseconds()

        fun item(id: String, title: String, optional: String, readAt: Long?, archivedAt: Long?, deletedAt: Long?) =
            "INSERT INTO saved_item (id, url, normalized_url, title, description, image_url, favicon_url, site_name, domain, source_key, " +
                "content_type, source_app, reading_minutes, added_at, read_at, archived_at, deleted_at, fetch_status, updated_at) VALUES " +
                "('$id', 'https://example.com/$id', 'https://example.com/$id', '$title', $optional, 'example.com', 'example.com', " +
                "'example.com', 'Article', ${if (id == "hindi") "'com.android.chrome', 7" else "NULL, NULL"}, $now, $readAt, $archivedAt, " +
                "$deletedAt, 'Fetched', $now)"

        /** What a used v1.0.0 holds: at least one row in every table. */
        val version1Rows = listOf(
            item("hindi", "हिंदी समाचार", "'About it', 'https://img.example/1.jpg', 'https://example.com/f.ico'", null, null, null),
            item("read", "Slow reading", "NULL, NULL, NULL", now, null, null),
            item("archived", "Put away", "NULL, NULL, NULL", now, now, null),
            item("deleted", "Removed", "NULL, NULL, NULL", null, null, now),
            "INSERT INTO article_content VALUES ('read', '<p>Saved text</p>', 'Standfirst', 10, $now, 1, 17, $now)",
            "INSERT INTO metadata_attempt VALUES ('hindi', 2, $now)",
            "INSERT INTO operation VALUES ('op-1', 'archived', 'Archive', '{\"type\":\"lifecycle\",\"before\":null,\"after\":{}}', $now)",
            "INSERT INTO operation VALUES ('op-2', 'deleted', 'Remove', '{\"type\":\"lifecycle\"}', ${now + 1})",
            "INSERT INTO streak_day VALUES ('2026-11-11', NULL)",
            "INSERT INTO streak_day VALUES ('2026-11-12', $now)",
            "INSERT INTO planned_notification VALUES ('2026-11-12-Daily', $now, 'Daily', 'hindi', 3, 1, 'हिंदी समाचार', 7)",
            "INSERT INTO recent_search VALUES ('समाचार', $now)",
            "INSERT INTO app_state VALUES (0, $now)",
        )

        /** Every row of the app's tables, column to text. */
        fun SQLiteConnection.rows(): Map<String, List<Map<String, String?>>> = listOf(
            "saved_item", "article_content", "metadata_attempt", "operation", "streak_day", "planned_notification", "recent_search", "app_state",
        ).associateWith { table ->
            prepare("SELECT * FROM $table ORDER BY 1").use { row ->
                buildList {
                    while (row.step()) add((0 until row.getColumnCount()).associate { row.getColumnName(it) to if (row.isNull(it)) null else row.getText(it) })
                }
            }
        }
    }
}
