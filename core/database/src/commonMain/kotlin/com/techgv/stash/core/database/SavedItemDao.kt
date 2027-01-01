package com.techgv.stash.core.database

import androidx.paging.PagingSource
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.RoomRawQuery
import androidx.room.Transaction
import androidx.room.Update
import com.techgv.stash.core.domain.ShelfFilter
import com.techgv.stash.core.domain.SourceCount
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ShelfSort
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

/** Thrown by [SavedItemDao.upsert] when another item already has the normalized URL; nothing is written. */
class NormalizedUrlTakenException(val normalizedUrl: String, val existingId: String) :
    IllegalStateException("Item $existingId already has the normalized URL $normalizedUrl")

data class ShelfCounts(val total: Int, val unread: Int)

/** How many items, and their known reading minutes added up. */
data class ReadTotals(val items: Int, val minutes: Int)

/** Search hits of one source; [archived] of them are in the archive. */
data class SearchSourceCount(@ColumnInfo(name = "source_key") val sourceKey: String, val count: Int, val archived: Int)

/**
 * Saved items. No function loads the whole item set: lists are paged, counts are SQL aggregates and bulk commands read
 * candidates in keyset chunks. Search takes an [FtsMatch], which only [ftsMatch] builds; raw SQL entry points are internal.
 */
@Dao
abstract class SavedItemDao {
    // Writes

    /**
     * Inserts or updates each item by id. Never uses REPLACE: it deletes the old row, and that delete cascades to the
     * item's cached `article_content` (the FTS triggers would cope, as Room enables recursive triggers). Throws
     * [NormalizedUrlTakenException] when an item's normalized URL belongs to another item.
     */
    @Transaction
    open suspend fun upsert(items: List<SavedItemEntity>) {
        for (item in items) {
            val owner = idWithNormalizedUrl(item.normalizedUrl)
            if (owner != null && owner != item.id) throw NormalizedUrlTakenException(item.normalizedUrl, owner)
            if (update(item) == 0) insert(item)
        }
    }

    // Raw writes skip the normalized-URL check: only upsert may call them.
    @Insert
    internal abstract suspend fun insert(item: SavedItemEntity)

    @Update
    internal abstract suspend fun update(item: SavedItemEntity): Int

    @Query("SELECT id FROM saved_item WHERE normalized_url = :normalizedUrl")
    internal abstract suspend fun idWithNormalizedUrl(normalizedUrl: String): String?

    // Import: the caller reads what is stored in the same transaction, so the checks of upsert would only repeat it. A
    // taken id or normalized URL fails the transaction.
    @Insert
    abstract suspend fun insertAll(items: List<SavedItemEntity>)

    @Update
    abstract suspend fun updateAll(items: List<SavedItemEntity>)

    /**
     * Writes only `read_progress`, and nothing when the item is deleted or already has [progress]: a row that does not
     * change reloads no list. Returns how many rows changed.
     */
    @Query(
        "UPDATE saved_item SET read_progress = :progress " +
            "WHERE id = :id AND deleted_at IS NULL AND read_progress IS NOT :progress",
    )
    abstract suspend fun setReadProgress(id: String, progress: Float?): Int

    // Lookups

    @Query("SELECT * FROM saved_item WHERE id = :id")
    abstract suspend fun get(id: String): SavedItemEntity?

    @Query("SELECT * FROM saved_item WHERE id = :id")
    abstract fun observe(id: String): Flow<SavedItemEntity?>

    /** Includes deleted items, so a re-share finds them. */
    @Query("SELECT * FROM saved_item WHERE normalized_url = :normalizedUrl")
    abstract suspend fun getByNormalizedUrl(normalizedUrl: String): SavedItemEntity?

    /** [getByNormalizedUrl] for an import chunk, deleted items included. */
    @Query("SELECT * FROM saved_item WHERE normalized_url IN (:normalizedUrls)")
    abstract suspend fun getByNormalizedUrls(normalizedUrls: List<String>): List<SavedItemEntity>

    /** Which of [ids] are taken. */
    @Query("SELECT id FROM saved_item WHERE id IN (:ids)")
    abstract suspend fun existingIds(ids: List<String>): List<String>

    /**
     * What an export holds: every item except those deleted before [deletedSince], after [afterId] in id order; pass ""
     * first, then the last id of the previous page. The unary `+` keeps the walk on the id, like the candidates below.
     */
    @Query(
        "SELECT * FROM saved_item WHERE id > :afterId AND (+deleted_at IS NULL OR +deleted_at >= :deletedSince) " +
            "ORDER BY id LIMIT :limit",
    )
    abstract suspend fun exportPage(afterId: String, deletedSince: Instant, limit: Int): List<SavedItemEntity>

    /** Whether the shelf or the archive holds anything. */
    @Query("SELECT EXISTS(SELECT 1 FROM saved_item WHERE deleted_at IS NULL)")
    abstract suspend fun hasItems(): Boolean

    /**
     * Differs whenever an item was added or changed, for a backup to see whether there is anything new. Read items are
     * counted because an import can mark one read without touching `updated_at`. Reads the whole table, so ask it only
     * when a backup is due: that backup reads every row as well.
     */
    @Query("SELECT COUNT(*) || ' ' || COUNT(read_at) || ' ' || COALESCE(SUM(updated_at), 0) FROM saved_item")
    abstract suspend fun changeStamp(): String

    /** Like `ReminderPlanner.shortestUnread`: fewest minutes, unknown minutes last, then newest. */
    @Query(
        "SELECT * FROM saved_item WHERE $ON_SHELF AND read_at IS NULL " +
            "ORDER BY reading_minutes IS NULL, reading_minutes, $NEWEST_FIRST LIMIT 1",
    )
    abstract suspend fun shortestUnread(): SavedItemEntity?

    @Query("SELECT * FROM saved_item WHERE $ON_SHELF AND read_at IS NULL ORDER BY $NEWEST_FIRST LIMIT :limit")
    abstract suspend fun newestUnread(limit: Int): List<SavedItemEntity>

    @Query("SELECT COUNT(*) FROM saved_item WHERE $ON_SHELF AND read_at IS NULL")
    abstract suspend fun unreadCount(): Int

    /** Ids of items that are not deleted and have [status], newest first: pending or failed metadata to fetch. */
    @Query("SELECT id FROM saved_item WHERE fetch_status = :status AND deleted_at IS NULL ORDER BY $NEWEST_FIRST LIMIT :limit")
    abstract suspend fun idsWithFetchStatus(status: FetchStatus, limit: Int): List<String>

    /** Read items on the shelf read at or before [cutoff] (`AutoArchivePolicy.cutoff`), after [afterId] in id order. */
    @Query("SELECT * FROM saved_item WHERE $CANDIDATE_ON_SHELF AND +read_at <= :cutoff AND id > :afterId ORDER BY id LIMIT :limit")
    abstract suspend fun autoArchiveCandidates(cutoff: Instant, afterId: String, limit: Int): List<SavedItemEntity>

    @Query("SELECT COUNT(*) FROM saved_item WHERE $ON_SHELF AND read_at <= :cutoff")
    abstract suspend fun countAutoArchiveDue(cutoff: Instant): Int

    /** Read items on the shelf after [afterId] in id order; pass "" first, then the last id of the previous chunk. */
    @Query("SELECT * FROM saved_item WHERE $CANDIDATE_ON_SHELF AND +read_at IS NOT NULL AND id > :afterId ORDER BY id LIMIT :limit")
    abstract suspend fun clearReadCandidates(afterId: String, limit: Int): List<SavedItemEntity>

    /** The items [ids], deleted ones included. Pass a chunk at a time: SQLite limits the values one statement binds. */
    @Query("SELECT * FROM saved_item WHERE id IN (:ids)")
    abstract suspend fun getAll(ids: List<String>): List<SavedItemEntity>

    /**
     * What "Select all" (`ShelfSelection`) covers, the links taken out again included, after [afterId] in id order: on the
     * shelf, added until [until] and passing the filter: unread when [unreadOnly], of [sourceKey] when it is set.
     */
    @Query(
        "SELECT * FROM saved_item WHERE $CANDIDATE_ON_SHELF AND +added_at <= :until AND (NOT :unreadOnly OR +read_at IS NULL) " +
            "AND (:sourceKey IS NULL OR +source_key = :sourceKey) AND id > :afterId ORDER BY id LIMIT :limit",
    )
    abstract suspend fun selectAllCandidates(until: Instant, unreadOnly: Boolean, sourceKey: String?, afterId: String, limit: Int): List<SavedItemEntity>

    // Paged lists

    /**
     * The shelf for an applied filter (after `ShelfQuery.effectiveFilter`), ordered like `ShelfQuery.comparator`.
     * Shelf search hits are `shelf(All or Source(key), ShelfSort.Newest, match)`.
     */
    fun shelf(filter: ShelfFilter, sort: ShelfSort, match: FtsMatch?): PagingSource<Int, SavedItemEntity> =
        itemList(ItemListSql.shelf(filter, sort, match?.query))

    /** The archive screen like `ShelfQuery.archive`. */
    fun archive(match: FtsMatch?): PagingSource<Int, SavedItemEntity> = itemList(ItemListSql.archive(match?.query))

    /** Archive search hits like `ShelfQuery.search(...).archive`, optionally for one source. */
    fun archiveSearch(match: FtsMatch, sourceKey: String?): PagingSource<Int, SavedItemEntity> =
        itemList(ItemListSql.archiveSearch(match.query, sourceKey))

    /** The query must come from [ItemListSql]. */
    @RawQuery(observedEntities = [SavedItemEntity::class])
    internal abstract fun itemList(query: RoomRawQuery): PagingSource<Int, SavedItemEntity>

    // Counts

    @Query("SELECT COUNT(*) AS total, COALESCE(SUM(read_at IS NULL), 0) AS unread FROM saved_item WHERE $ON_SHELF")
    abstract fun observeShelfCounts(): Flow<ShelfCounts>

    /** Sources with at least 2 items on the shelf, by count, then newest, then key (see `ShelfQuery.chipCounts`). */
    @Query(
        "SELECT source_key AS `key`, COUNT(*) AS count FROM saved_item WHERE $ON_SHELF GROUP BY source_key " +
            "HAVING COUNT(*) >= 2 ORDER BY count DESC, MAX(added_at) DESC, source_key",
    )
    abstract fun observeShelfSources(): Flow<List<SourceCount>>

    @Query("SELECT COUNT(*) FROM saved_item WHERE $IN_ARCHIVE")
    abstract fun observeArchiveCount(): Flow<Int>

    /** Search hits (shelf and archive) per source, by count, then newest, then key (see `ShelfQuery.search`). */
    @Query(
        "SELECT source_key, COUNT(*) AS count, SUM(archived_at IS NOT NULL) AS archived FROM saved_item " +
            "WHERE deleted_at IS NULL AND rowid IN (SELECT docid FROM saved_item_fts WHERE saved_item_fts MATCH :match) " +
            "GROUP BY source_key ORDER BY count DESC, MAX(added_at) DESC, source_key",
    )
    internal abstract fun searchSources(match: String): Flow<List<SearchSourceCount>>

    fun observeSearchSources(match: FtsMatch): Flow<List<SearchSourceCount>> = searchSources(match.query)

    // How many items selectAllCandidates walks, one query per filter so that each is answered from an index alone.

    @Query("SELECT COUNT(*) FROM saved_item WHERE $ON_SHELF AND added_at <= :until")
    abstract suspend fun countShelfUntil(until: Instant): Int

    /** All unread items less the few added later: no index has both `read_at` and `added_at`. */
    @Query(
        "SELECT (SELECT COUNT(*) FROM saved_item WHERE $ON_SHELF AND read_at IS NULL) - " +
            "(SELECT COUNT(*) FROM saved_item WHERE $ON_SHELF AND +read_at IS NULL AND added_at > :until)",
    )
    abstract suspend fun countUnreadUntil(until: Instant): Int

    @Query("SELECT COUNT(*) FROM saved_item WHERE $ON_SHELF AND added_at <= :until AND source_key = :sourceKey")
    abstract suspend fun countSourceUntil(until: Instant, sourceKey: String): Int

    /**
     * Items marked read from [from] until before [until] that still are, each once, deleted ones included. Goes by the
     * operation log because `read_at` also changes when a link is restored or imported. The minutes stop at the largest
     * Int: a page can claim any length, and Room would cut a larger sum down to a negative number.
     */
    @Query(
        "SELECT COUNT(*) AS items, MIN(COALESCE(SUM(reading_minutes), 0), ${Int.MAX_VALUE}) AS minutes FROM saved_item " +
            "WHERE read_at IS NOT NULL AND id IN " +
            "(SELECT item_id FROM operation WHERE type = 'MarkRead' AND created_at >= :from AND created_at < :until)",
    )
    abstract suspend fun markedRead(from: Instant, until: Instant): ReadTotals
}
