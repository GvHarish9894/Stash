package com.techgv.stash.feature.shelf

import androidx.compose.runtime.Immutable
import com.techgv.stash.core.designsystem.component.ClipboardSuggestion
import com.techgv.stash.core.domain.ChipCounts
import com.techgv.stash.core.domain.GroupLabel
import com.techgv.stash.core.domain.OperationBatch
import com.techgv.stash.core.domain.ShelfFilter
import com.techgv.stash.core.domain.ShelfSelection
import com.techgv.stash.core.domain.StreakState
import com.techgv.stash.core.domain.SwipeOutcome
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.OperationType
import com.techgv.stash.core.model.ReminderLevel
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.UserPreferences
import kotlinx.datetime.TimeZone
import kotlin.time.Instant

/** Everything Home draws except the paged list ([ShelfViewModel.rows]). */
@Immutable
data class ShelfState(
    val now: Instant,
    val zone: TimeZone,
    val preferences: UserPreferences = UserPreferences(),
    val chips: ChipCounts = ChipCounts(all = 0, unread = 0, sources = emptyList()),
    /** The applied filter: a selected source that disappeared falls back to All. */
    val filter: ShelfFilter = ShelfFilter.All,
    /** Null until the first streak state arrives. */
    val streak: StreakState? = null,
    val nudge: ShelfNudge? = null,
    val archiveCount: Int = 0,
    /** Cards rise in, staggered, until the first load settles. */
    val firstLoad: Boolean = true,
    /** The item just saved here, which drops in with the paper flutter. */
    val newItemId: ItemId? = null,
    /** The item just marked read here, whose pencil strike animates. */
    val struckItemId: ItemId? = null,
    /** The item whose card plays the page tear of Remove from the item menu; the command goes out when it is torn. */
    val tearingItemId: ItemId? = null,
    /** The item an accepted Undo just brought back, whose card flies back in. */
    val flyBackItemId: ItemId? = null,
    /** The item whose options sheet is open. */
    val menuItem: SavedItem? = null,
    val moreSourcesOpen: Boolean = false,
    /** The add-link sheet, null while closed. Its text is [ShelfViewModel.addLinkUrl]. */
    val addLink: AddLinkState? = null,
    val undo: UndoOffer? = null,
    val toast: ShelfToast? = null,
    /** What is selected while the user selects several links; null otherwise. */
    val selection: ShelfSelection? = null,
    /** How many links [selection] covers, also the ones that are not loaded. */
    val selectedCount: Int = 0,
    /** The selection is on its way to the archive. */
    val archiving: Boolean = false,
    /** It arrived there a moment ago: the button is still Archive, switched off, so a second tap on it does not open Add link. */
    val justArchived: Boolean = false,
    /** An Undo is bringing links back. */
    val undoing: Boolean = false,
    /** What a command over thousands of links does, once it takes longer than a moment; shown like a toast until it ends. */
    val working: ShelfToast? = null,
) {
    val showGestureTip: Boolean get() = !preferences.gestureTipDismissed

    /** Everything [filter] shows is selected, so "Select all" now selects nothing. */
    val allSelected: Boolean get() = selection != null && selectedCount == chips.count(filter)

    /** Something is selected, and neither a batch nor an Undo is on its way. */
    val canArchive: Boolean get() = selection != null && selectedCount > 0 && !archiving && !undoing

    /** One of the shelf's own sheets is open. On an expanded window it covers the reader pane too. */
    val sheetOpen: Boolean get() = menuItem != null || moreSourcesOpen || addLink != null
}

/** The nudge banner: [title] is the shortest unread item's title, already capped. */
@Immutable
data class ShelfNudge(val level: ReminderLevel, val streak: Int, val itemId: ItemId, val title: String, val minutes: Int?)

@Immutable
data class AddLinkState(
    /** What shared found on the clipboard when the sheet opened; null for nothing (or not answered yet). */
    val clipboard: ClipboardSuggestion? = null,
    val error: AddLinkError? = null,
)

enum class AddLinkError { Empty, NotALink }

/**
 * Undo for the last undoable command on [itemId]; [type] picks the message. A newer offer replaces it. For links archived
 * together it is the [batch] of all [count] of them, and [itemId] is null.
 */
@Immutable
data class UndoOffer(val opId: String, val type: OperationType, val itemId: ItemId?, val batch: OperationBatch? = null, val count: Int = 1)

@Immutable
sealed interface ShelfToast {
    data object OpenedInBrowser : ShelfToast
    data object BrowserFailed : ShelfToast
    data object LinkCopied : ShelfToast
    data object AlreadyOnShelf : ShelfToast
    data object SaveFailed : ShelfToast
    data object ActionFailed : ShelfToast
    data object Archiving : ShelfToast
    data object BringingBack : ShelfToast

    /** An Undo brought back [back] of [count] links: the others changed since. */
    data class PartlyBack(val back: Int, val count: Int) : ShelfToast
}

/** A row of the paged shelf list: a group header, or a card with the swipe outcomes resolved for it. */
sealed interface ShelfListRow {
    val key: String

    data class Header(val label: GroupLabel) : ShelfListRow {
        override val key: String get() = "header:$label"
    }

    data class Card(val item: SavedItem, val startAction: SwipeOutcome, val endAction: SwipeOutcome) : ShelfListRow {
        override val key: String get() = item.id.value
    }
}
