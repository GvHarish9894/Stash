package com.techgv.stash.core.database

import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.immediateTransaction
import androidx.room.migration.Migration
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import com.techgv.stash.core.model.ContentType
import com.techgv.stash.core.model.FetchStatus
import kotlinx.datetime.LocalDate
import kotlin.coroutines.CoroutineContext
import kotlin.time.Instant

internal const val STASH_DATABASE_NAME = "stash.db"

// v1.0.0 shipped with version 1, so an exported schema never changes any more: a change gets a new version with a
// migration, and StashDatabaseSchemaTest opens a file of every released version. Never add a destructive-migration
// fallback.
@Database(
    entities = [
        SavedItemEntity::class,
        SavedItemFtsEntity::class,
        ArticleContentEntity::class,
        MetadataAttemptEntity::class,
        OperationEntity::class,
        StreakDayEntity::class,
        PlannedNotificationEntity::class,
        RecentSearchEntity::class,
        AppStateEntity::class,
    ],
    version = 2,
)
@TypeConverters(StashConverters::class)
@ConstructedBy(StashDatabaseConstructor::class)
abstract class StashDatabase : RoomDatabase() {
    abstract fun savedItemDao(): SavedItemDao
    abstract fun operationDao(): OperationDao
    abstract fun appStateDao(): AppStateDao
    abstract fun streakDayDao(): StreakDayDao
    abstract fun plannedNotificationDao(): PlannedNotificationDao
    abstract fun recentSearchDao(): RecentSearchDao
    abstract fun articleContentDao(): ArticleContentDao
    abstract fun metadataAttemptDao(): MetadataAttemptDao
}

// Room's KSP processor generates the actual implementations.
@Suppress("KotlinNoActualForExpect")
expect object StashDatabaseConstructor : RoomDatabaseConstructor<StashDatabase> {
    override fun initialize(): StashDatabase
}

// Written by hand: with `autoMigrations` in the annotation, Kotlin/Native 2.4.21 cannot compile a suspend function that
// extends StashDatabase ("CONSTRUCTOR_CALL is not expected"), such as writeTransaction below.
private val addReadProgress = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) = connection.execSQL("ALTER TABLE saved_item ADD COLUMN read_progress REAL")
}

/** Tests may pass their dispatcher as [queryContext] so database work runs on the test scheduler. */
fun RoomDatabase.Builder<StashDatabase>.buildStashDatabase(queryContext: CoroutineContext = Dispatchers.IO): StashDatabase =
    addMigrations(addReadProgress)
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(queryContext)
        .build()

/**
 * Runs [block] in one IMMEDIATE transaction on the writer connection. Every DAO call made inside [block] joins it, so
 * an item write, its operation rows and the app-state update commit together, or all roll back when [block] throws.
 * Readers on other connections see the state before or after the whole block, never a part of it.
 *
 * Cancelling the caller does NOT roll back: Room runs [block] under its own job, so it runs to completion and commits
 * while holding the only writer, and every other write waits. So [block] must contain only database work and pure
 * computation: no network, no settings writes, no waiting on events, no concurrent child coroutines.
 */
suspend fun <R> StashDatabase.writeTransaction(block: suspend () -> R): R =
    useWriterConnection { transactor -> transactor.immediateTransaction { block() } }

/** Instants are stored as epoch milliseconds (UTC); dates as ISO text, which sorts like the date. */
internal object StashConverters {
    @TypeConverter
    fun instantToMillis(instant: Instant?): Long? = instant?.toEpochMilliseconds()

    @TypeConverter
    fun millisToInstant(millis: Long?): Instant? = millis?.let(Instant::fromEpochMilliseconds)

    // A name this version does not know (written by a newer one, before a downgrade) reads as the default, so one row
    // cannot fail a whole page. Renaming a constant has the same effect on existing rows: keep the stored names.
    @TypeConverter
    fun contentTypeToName(type: ContentType): String = type.name

    @TypeConverter
    fun nameToContentType(name: String): ContentType = ContentType.entries.firstOrNull { it.name == name } ?: ContentType.Article

    @TypeConverter
    fun fetchStatusToName(status: FetchStatus): String = status.name

    /** An unknown status reads as pending, so the metadata is simply fetched again. */
    @TypeConverter
    fun nameToFetchStatus(name: String): FetchStatus = FetchStatus.entries.firstOrNull { it.name == name } ?: FetchStatus.Pending

    @TypeConverter
    fun dateToText(date: LocalDate?): String? = date?.toString()

    @TypeConverter
    fun textToDate(text: String?): LocalDate? = text?.let(LocalDate::parse)
}
