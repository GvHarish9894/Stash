package com.techgv.stash.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlin.time.Instant

/** The operation log keeps 30 days. */
internal const val OPERATION_RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000

@Dao
interface OperationDao {
    /** Append-only: a repeated op id fails instead of overwriting the log. */
    @Insert
    suspend fun insert(operations: List<OperationEntity>)

    @Query("SELECT * FROM operation WHERE op_id = :opId")
    suspend fun get(opId: String): OperationEntity?

    /**
     * The operations of a bulk command (`OperationBatch`) that wrote [firstOpId] to [lastOpId] at [createdAt], after [afterOpId]
     * in id order; pass "" first. The ids alone would do within one run of the app. Ids of an earlier run, made while the
     * device's clock was ahead, can lie between them, but not with the same time.
     */
    @Query(
        "SELECT * FROM operation WHERE op_id >= max(:firstOpId, :afterOpId) AND op_id <> :afterOpId AND op_id <= :lastOpId " +
            "AND created_at = :createdAt ORDER BY op_id LIMIT :limit",
    )
    suspend fun batch(firstOpId: String, lastOpId: String, createdAt: Instant, afterOpId: String, limit: Int): List<OperationEntity>

    /** Deletes rows created more than 30 days before [now]; a row exactly 30 days old stays. Returns the count. */
    @Query("DELETE FROM operation WHERE created_at < :now - $OPERATION_RETENTION_MILLIS")
    suspend fun prune(now: Instant): Int
}
