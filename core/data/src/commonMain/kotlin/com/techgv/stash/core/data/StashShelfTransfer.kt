package com.techgv.stash.core.data

import com.techgv.stash.core.database.StashDatabase
import com.techgv.stash.core.database.toEntity
import com.techgv.stash.core.database.toModel
import com.techgv.stash.core.database.writeTransaction
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportLink
import com.techgv.stash.core.domain.ImportMerge
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.domain.RecentSearches
import com.techgv.stash.core.domain.ShelfTransfer
import com.techgv.stash.core.domain.StreakEngine
import com.techgv.stash.core.domain.ZoneProvider
import com.techgv.stash.core.domain.importing.OtherAppExportParser
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.StreakDay
import com.techgv.stash.core.preferences.SettingsStore
import com.techgv.stash.core.preferences.toExport
import com.techgv.stash.core.preferences.withExport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** Export and import of the whole shelf: [StashExportFormat] is the file, [LinkImporter] the bulk write path. */
internal class StashShelfTransfer(
    private val database: StashDatabase,
    private val settings: SettingsStore,
    private val importer: LinkImporter,
    private val clock: Clock,
    private val zones: ZoneProvider,
    private val effects: SideEffects,
    private val sync: StashSync,
    /** The application's scope: the fetches after an import outlive it and the screen that asked for it. */
    private val scope: CoroutineScope,
) : ShelfTransfer {
    private val items = database.savedItemDao()

    override suspend fun export(appVersion: String, write: suspend (ByteArray) -> Unit): Int = withContext(Dispatchers.Default) {
        val now = clock.now()
        val zone = zones.zone()
        val preferences = settings.preferences.first()
        // One read transaction, so the items, the streak and `unreadZeroSince` come from one state.
        database.readTransaction {
            val since = database.appStateDao().unreadZeroSince().cappedAt(now)
            val days = database.streakDayDao().all()
            val restDays = StreakEngine.restDays(days, since, StreakEngine.dayOf(now, zone), zone).map { StreakDay(it, firstReadAt = null) }
            val head = ExportHead(
                exportedAt = now,
                appVersion = appVersion,
                settings = settingsToJson(preferences.toExport()),
                streak = ExportStreak((days + restDays).sortedBy { it.date }.map { it.toExport() }, since),
                recentSearches = database.recentSearchDao().all().map { it.toModel().toExport() },
            )
            write(StashExportFormat.head(head).encodeToByteArray())
            var links = 0
            var after = ""
            while (true) {
                val page = items.exportPage(after, deletedSince = now - DELETED_KEPT, PAGE).map { it.toModel() }
                if (page.isEmpty()) break
                write(StashExportFormat.items(page, first = after.isEmpty()).encodeToByteArray())
                links += page.count { it.deletedAt == null }
                after = page.last().id.value
            }
            write(StashExportFormat.TAIL.encodeToByteArray())
            links
        }
    }

    /** Stops reading a file as soon as what was read shows that it cannot be imported. */
    private class Refused(val check: ImportCheck) : Exception()

    override suspend fun check(file: PickedFile): ImportCheck = withContext(Dispatchers.Default) {
        try {
            val check = checkStashExport(file)
            if (check == ImportCheck.NotAnExport) OtherAppExportParser.parse(readText(file)) else check
        } catch (e: CancellationException) {
            // One thrown by the file's provider (a timeout) is a failed read, like in [isolated].
            currentCoroutineContext().ensureActive()
            ImportCheck.Unreadable
        } catch (e: Refused) {
            e.check
        } catch (e: Exception) {
            // Whatever the file's provider throws.
            ImportCheck.Unreadable
        }
    }

    /** The text of a file that is not a Stash export. Reads no further than needed to see that it is a zip or too large. */
    private suspend fun readText(file: PickedFile): String {
        var bytes = ByteArray(64 * 1024)
        var size = 0
        file.read { piece ->
            if (piece.size > MAX_OTHER_FILE_BYTES - size) throw Refused(ImportCheck.TooLarge)
            if (size + piece.size > bytes.size) bytes = bytes.copyOf(maxOf(minOf(bytes.size * 2, MAX_OTHER_FILE_BYTES), size + piece.size))
            piece.copyInto(bytes, size)
            size += piece.size
            if (OtherAppExportParser.isZip(bytes)) throw Refused(ImportCheck.Zip)
        }
        return bytes.decodeToString(0, size)
    }

    /** Decodes every value once, items included, so [import] starts only on a file that is whole. */
    private suspend fun checkStashExport(file: PickedFile): ImportCheck {
        var format: String? = null
        var version: Int? = null
        var exportedAt: Instant? = null
        var streak = ExportStreak(emptyList())
        var searches = emptyList<ExportSearch>()
        var preferences: JsonObject? = null
        var links = 0
        try {
            StashExportFormat.read(file) { name, value ->
                when (name) {
                    "format" -> format = StashExportFormat.decode<String>(value)
                    "version" -> version = StashExportFormat.decode<Int>(value)
                    "exportedAt" -> exportedAt = StashExportFormat.decode<Instant>(value).coerceIn(OLDEST, clock.now())
                    "settings" -> preferences = StashExportFormat.decode<JsonObject>(value)
                    "streak" -> streak = StashExportFormat.decode<ExportStreak>(value)
                    "recentSearches" -> searches = StashExportFormat.decode<List<ExportSearch>>(value)
                    StashExportFormat.ITEMS -> if (StashExportFormat.decodeItem(value).deletedAt == null) links++
                }
                val foreign = format != null && format != StashExportFormat.FORMAT
                if (foreign) throw Refused(ImportCheck.NotAnExport)
                if (format != null && (version ?: 0) > StashExportFormat.VERSION) throw Refused(ImportCheck.NewerVersion)
            }
        } catch (e: Refused) {
            return e.check
        } catch (e: IllegalArgumentException) {
            // SerializationException included: the text is not what an export holds.
            return if (format == null) ImportCheck.NotAnExport else ImportCheck.Unreadable
        }
        if (format == null) return ImportCheck.NotAnExport
        if (version == null || exportedAt == null) return ImportCheck.Unreadable
        return ImportCheck.Ready(
            ImportContent(
                source = ImportSource.Stash,
                linkCount = links,
                links = flow {
                    StashExportFormat.read(file) { name, value ->
                        if (name == StashExportFormat.ITEMS) emit(ImportLink.Full(StashExportFormat.decodeItem(value)))
                    }
                },
                exportedAt = exportedAt,
                streakDays = streak.days.map { it.toModel() },
                unreadZeroSince = streak.unreadZeroSince,
                recentSearches = searches.map { it.toModel() },
                settings = preferences?.let { file -> { device -> device.withExport(settingsFromJson(file)) } },
            ),
        )
    }

    /**
     * Settings first: they are for an empty shelf, so after a failure halfway the second try could no longer tell. Then
     * the streak and searches, then the links in chunks.
     */
    override suspend fun import(content: ImportContent): ImportResult = withContext(Dispatchers.Default + NonCancellable) {
        val now = clock.now()
        try {
            content.settings?.let { if (!items.hasItems()) settings.update(it) }
            database.writeTransaction {
                val days = database.streakDayDao()
                days.upsert(ImportMerge.streakDays(days.all(), content.streakDays, StreakEngine.dayOf(now, zones.zone())).map { it.toEntity() })
                val searches = database.recentSearchDao()
                val merged = RecentSearches.merge(searches.all().map { it.toModel() }, content.recentSearches)
                searches.deleteAll()
                searches.insert(merged.map { it.toEntity() })
            }
            val done = importer.merge(content.links)
            database.writeTransaction {
                // Null with nothing unread only on a shelf that never had an unread link: the file's empty shelf goes on.
                val state = database.appStateDao()
                if (state.unreadZeroSince() == null && items.unreadCount() == 0) state.setUnreadZeroSince(content.unreadZeroSince?.coerceIn(OLDEST, now))
            }
            done
        } catch (e: Exception) {
            // The file's provider can throw anything. Every step is committed whole and safe to repeat.
            ImportResult.Failed
        } finally {
            // Also after a failure: the chunks before it are on the shelf.
            effects.requestRefresh()
            scope.launch { sync.onImported() }
        }
    }

    private companion object {
        const val PAGE = 500

        /** The architecture plan's age limit for deleted links in a backup. */
        val DELETED_KEPT = 30.days

        /**
         * No time in a file is older. The extremes an instant can hold have no calendar date, and the streak walks every
         * day since `unreadZeroSince`.
         */
        val OLDEST = Instant.fromEpochMilliseconds(0)

        /**
         * The whole text is in memory while it is parsed, on Android with two bytes per character: a 32 MB file took a
         * phone with a 128 MB heap to its limit. A bookmark file with an icon in every line has 20 MB for 43,000 links.
         */
        const val MAX_OTHER_FILE_BYTES = 24 * 1024 * 1024
    }
}
