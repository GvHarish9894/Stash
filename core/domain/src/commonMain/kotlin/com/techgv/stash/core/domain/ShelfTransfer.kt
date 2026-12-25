package com.techgv.stash.core.domain

import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.RecentSearch
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.StreakDay
import com.techgv.stash.core.model.UserPreferences
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

/** Writes the whole shelf to a file and merges links from a file into it ([ImportMerge] has the rules). */
interface ShelfTransfer {
    /**
     * Streams a Stash export to [write], piece by piece: every item (archived ones too, and those deleted in the last 30
     * days), the streak, recent searches and the settings that are not tied to this device. Returns how many links it
     * holds, not counting deleted ones. Throws when the shelf cannot be read or [write] throws.
     */
    suspend fun export(appVersion: String, write: suspend (ByteArray) -> Unit): Int

    /** Reads all of [file] and says what it holds. Writes nothing. */
    suspend fun check(file: PickedFile): ImportCheck

    /**
     * Merges [content] into the shelf. Links are committed in chunks: a failure keeps what was merged so far (never half
     * an item, never a loss) and importing the file again completes it. Once started it runs to the end even if the
     * caller is cancelled. Pending links are fetched afterwards, without holding the result back: as many as when the
     * app is opened, the rest on the next openings.
     */
    suspend fun import(content: ImportContent): ImportResult
}

/** What wrote an import file, for the confirmation's wording. */
enum class ImportSource {
    Stash,
    Pocket,
    Instapaper,

    /** A browser's or bookmark manager's bookmark file. */
    Bookmarks,
    Omnivore,

    /** Any other file with links in it. */
    Text,
}

sealed interface ImportCheck {
    data class Ready(val content: ImportContent) : ImportCheck

    /** Not a file Stash can import, or one without a link in it. */
    data object NotAnExport : ImportCheck

    /** A zip, as Pocket and Omnivore deliver their exports: the user has to unzip it and pick a file inside. */
    data object Zip : ImportCheck

    /** Not a Stash export, and larger than another app's list of links gets. */
    data object TooLarge : ImportCheck

    /** Written by a newer version of Stash, in a format this one does not know. */
    data object NewerVersion : ImportCheck

    /** A Stash export that is cut off or damaged, or a file that could not be read. */
    data object Unreadable : ImportCheck
}

/**
 * What a checked file adds to the shelf. Only [source], [linkCount] and [links] are needed; the rest is what a Stash
 * export also carries.
 */
class ImportContent(
    val source: ImportSource,
    /** Links the file holds, not counting deleted ones. */
    val linkCount: Int,
    /** Can be collected again. A Stash export is read again each time, so its links are never all in memory. */
    val links: Flow<ImportLink>,
    /** When the file was written, if it says so. */
    val exportedAt: Instant? = null,
    val streakDays: List<StreakDay> = emptyList(),
    /** `unreadZeroSince` of the exporting shelf (decision D13). */
    val unreadZeroSince: Instant? = null,
    val recentSearches: List<RecentSearch> = emptyList(),
    /** Puts the file's settings over the device's; applied only when the shelf was empty before the import. */
    val settings: ((UserPreferences) -> UserPreferences)? = null,
    /** Entries of another app's file that have no usable http(s) URL. */
    val skipped: Int = 0,
    /** Distinct tag and folder names in another app's file, which Stash does not keep. */
    val droppedLabels: Int = 0,
)

/** One link to merge into the shelf. */
sealed interface ImportLink {
    /** An item of a Stash export, with its own id, state, timestamps and metadata. */
    data class Full(val item: SavedItem) : ImportLink

    /**
     * A link from another app's file. The rest is derived from [url] as a save does; a [url] that is not http(s) is
     * skipped. A missing [title] shows the URL until the metadata arrives, a missing [addedAt] means now, and [archived]
     * means read and archived (at [addedAt]) instead of unread on the shelf. An item the device already has for the URL
     * stays exactly as it is.
     */
    data class Partial(
        val url: String,
        val title: String? = null,
        val addedAt: Instant? = null,
        val archived: Boolean = false,
    ) : ImportLink
}

sealed interface ImportResult {
    /**
     * [imported] links are new on the shelf or in the archive; [alreadyThere] were on one of them before. Deleted links
     * of the file, and links that stay deleted because they were removed here after the file was written, count as neither.
     */
    data class Done(val imported: Int, val alreadyThere: Int) : ImportResult

    /** The file or the database failed on the way; importing the file again completes what is missing. */
    data object Failed : ImportResult
}
