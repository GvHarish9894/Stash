package com.techgv.stash.core.data

import com.techgv.stash.core.database.StashDatabase
import com.techgv.stash.core.database.toEntity
import com.techgv.stash.core.database.toModel
import com.techgv.stash.core.database.writeTransaction
import com.techgv.stash.core.domain.IdGenerator
import com.techgv.stash.core.domain.ImportLink
import com.techgv.stash.core.domain.ImportMerge
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.ZoneProvider
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.SavedItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.chunked
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The bulk write path of an import: merges links into `saved_item` by [ImportMerge]'s rules, [CHUNK] per transaction.
 * It exists beside the command bus because `SaveLink` stamps "now", bumps an existing item and fans out per item. Like
 * a command, each chunk keeps `unreadZeroSince`; unlike one it writes no operations (an import has no undo, and what it
 * brings as read is not this week's reading) and starts no side effects: the caller asks for one refresh at the end.
 */
internal class LinkImporter(
    private val database: StashDatabase,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val zones: ZoneProvider,
) {
    private val items = database.savedItemDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun merge(links: Flow<ImportLink>): ImportResult.Done {
        var imported = 0
        var alreadyThere = 0
        links.chunked(CHUNK).collect { chunk ->
            val done = database.writeTransaction { mergeChunk(chunk) }
            imported += done.imported
            alreadyThere += done.alreadyThere
        }
        return ImportResult.Done(imported, alreadyThere)
    }

    private suspend fun mergeChunk(links: List<ImportLink>): ImportResult.Done {
        // Whole milliseconds, as the database stores them.
        val now = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
        val unreadBefore = items.unreadCount()
        val incoming = links.mapNotNull { link -> ImportMerge.newItem(link, ids, now)?.let { link to it } }
        // By normalized URL: what is stored, then also what this chunk adds, so a link listed twice merges with itself.
        val shelf = items.getByNormalizedUrls(incoming.map { it.second.normalizedUrl }.distinct())
            .associateTo(HashMap()) { it.normalizedUrl to it.toModel() }
        val takenIds = items.existingIds(incoming.map { it.second.id.value }.distinct()).toHashSet()
        val added = LinkedHashMap<ItemId, SavedItem>()
        val changed = LinkedHashMap<ItemId, SavedItem>()
        var imported = 0
        var alreadyThere = 0
        for ((link, item) in incoming) {
            val existing = shelf[item.normalizedUrl]
            val merged = when {
                existing != null -> ImportMerge.merge(existing, link, item)
                takenIds.add(item.id.value) -> item
                else -> item.copy(id = ItemId(ids.next()))
            }
            if (item.deletedAt == null) {
                if (existing != null && existing.deletedAt == null) alreadyThere++ else if (merged.deletedAt == null) imported++
            }
            if (merged != existing) {
                shelf[item.normalizedUrl] = merged
                if (existing == null || existing.id in added) added[merged.id] = merged else changed[merged.id] = merged
            }
        }
        items.insertAll(added.values.map { it.toEntity() })
        items.updateAll(changed.values.map { it.toEntity() })
        database.trackUnreadZero(unreadBefore, now, zones.zone())
        return ImportResult.Done(imported, alreadyThere)
    }

    companion object {
        const val CHUNK = 500
    }
}
