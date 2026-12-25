package com.techgv.stash.core.domain

import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.SavedItem
import kotlin.time.Instant

/**
 * The links the user selected on the shelf while it showed [filter]: [ids], tapped one by one, and after "Select all"
 * everything that was there at that moment ([allUntil]), except the ones taken out again ([except]). So "Select all" on
 * 50,000 links names none of them.
 */
data class ShelfSelection(
    val filter: ShelfFilter = ShelfFilter.All,
    val ids: Set<ItemId> = emptySet(),
    val allUntil: Instant? = null,
    val except: Set<ItemId> = emptySet(),
) {
    /**
     * Whether [item], as it is now, is selected: the rule behind the check marks, the count and [Command.ArchiveSelection].
     * A link the filter no longer shows is not, even when it was tapped: its check mark is gone with it. Nor is one that was
     * saved or shared again after "Select all": the user had not seen it there.
     */
    fun covers(item: SavedItem): Boolean =
        item.isOnShelf && filter.shows(item) && (item.id in ids || (allUntil != null && item.id !in except && item.addedAt <= allUntil))

    /** This selection with [id] in it or not. */
    fun with(id: ItemId, selected: Boolean): ShelfSelection =
        if (selected) copy(ids = ids + id, except = except - id) else copy(ids = ids - id, except = if (allUntil == null) except else except + id)
}
