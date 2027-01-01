package com.techgv.stash.core.database

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlin.time.Instant

/** Articles that do not fit in `:maxBytes` once the most recently opened ones are kept. */
private const val BEYOND_BUDGET = "html_bytes > 0 AND item_id IN (SELECT item_id FROM (SELECT item_id, " +
    "SUM(html_bytes) OVER (ORDER BY last_opened_at DESC, item_id DESC) AS kept_bytes FROM article_content) " +
    "WHERE kept_bytes > :maxBytes)"

@Dao
interface ArticleContentDao {
    @Upsert
    suspend fun upsert(content: ArticleContentEntity)

    @Query("SELECT * FROM article_content WHERE item_id = :itemId")
    suspend fun get(itemId: String): ArticleContentEntity?

    @Query("DELETE FROM article_content WHERE item_id = :itemId")
    suspend fun delete(itemId: String)

    @Query("UPDATE article_content SET last_opened_at = :at WHERE item_id = :itemId")
    suspend fun touch(itemId: String, at: Instant)

    /**
     * Those of [itemIds] a download should skip: [extractorVersion] or a newer one has saved their text, or found
     * nothing to save after [retryBefore].
     */
    @Query(
        "SELECT item_id FROM article_content WHERE item_id IN (:itemIds) AND extractor_version >= :extractorVersion " +
            "AND (html_bytes > 0 OR extracted_at > :retryBefore)",
    )
    suspend fun settledIds(itemIds: List<String>, extractorVersion: Int, retryBefore: Instant): List<String>

    /**
     * Keeps the most recently opened articles whose sizes add up to at most [maxBytes] and evicts the rest, least
     * recently opened first: never opened (downloaded) ones before any opened one, the earliest saved first. Returns how
     * many were evicted. A never opened one leaves an empty row, so it is not downloaded again right away only to be
     * evicted again.
     */
    @Transaction
    suspend fun evictBeyond(maxBytes: Long): Int = emptyNeverOpenedBeyond(maxBytes) + deleteBeyond(maxBytes)

    @Query(
        "UPDATE article_content SET extracted_html = '', standfirst = NULL, text_length = 0, html_bytes = 0 " +
            "WHERE last_opened_at = 0 AND $BEYOND_BUDGET",
    )
    suspend fun emptyNeverOpenedBeyond(maxBytes: Long): Int

    @Query("DELETE FROM article_content WHERE $BEYOND_BUDGET")
    suspend fun deleteBeyond(maxBytes: Long): Int
}
