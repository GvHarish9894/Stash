package com.techgv.stash.core.domain

import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.SavedItem
import kotlin.time.Instant

/**
 * The links the user selected on the shelf: [ids], tapped one by one, and everything [all] covers except the ones taken
 * out again ([except]). So "Select all" on 50,000 links names none of them.
 */
data class ShelfSelection(
    val ids: Set<ItemId> = emptySet(),
    val all: SelectAll? = null,
    val except: Set<ItemId> = emptySet(),
) {
    /** Whether [item], as it is now, is selected: the rule behind the check marks, the count and [Command.ArchiveSelection]. */
    fun covers(item: SavedItem): Boolean =
        item.isOnShelf && (item.id in ids || (all != null && item.id !in except && all.covers(item)))

    /** This selection with [id] in it or not. */
    fun with(id: ItemId, selected: Boolean): ShelfSelection =
        if (selected) copy(ids = ids + id, except = except - id) else copy(ids = ids - id, except = if (all == null) except else except + id)
}

/**
 * "Select all", tapped [at] a moment when the shelf showed [filter]. A link that was saved or shared again after that is not
 * part of it: the user had not seen it there.
 */
data class SelectAll(val filter: ShelfFilter, val at: Instant) {
    fun covers(item: SavedItem): Boolean = item.isOnShelf && item.addedAt <= at && filter.shows(item)
}
