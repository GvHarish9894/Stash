package com.techgv.stash.core.domain

import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.StreakDay
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.time.Instant

/**
 * How imported data meets what the device has: merge, never wipe. Importing the same file twice changes nothing, except
 * that a file copy dated in the future counts as changed now and so wins each time (see [newItem]).
 */
object ImportMerge {
    /**
     * The item [link] stands for when the device does not have it: a full item as it is, or one built like a new save.
     * Null when a partial link's URL is not http(s). A time after [now] comes from a wrong clock and counts as [now].
     *
     * An archived partial link counts as read and archived when it was added, the only date its file gives (now without
     * one): the archive sorts and dates its cards by that time, so the links keep the other app's order and age. It
     * counts as already fetched: nothing is downloaded for the archive, and neither "loading" nor "couldn't load" would
     * be true.
     */
    fun newItem(link: ImportLink, ids: IdGenerator, now: Instant): SavedItem? = when (link) {
        is ImportLink.Full -> link.item
        is ImportLink.Partial -> LinkCapturePolicy.captureUrl(link.url, link.title)?.let { c ->
            val addedAt = link.addedAt ?: now
            SavedItem(
                id = ItemId(ids.next()),
                url = c.url,
                normalizedUrl = c.normalizedUrl,
                title = c.title,
                description = null,
                imageUrl = null,
                faviconUrl = null,
                siteName = c.siteName,
                domain = c.domain,
                sourceKey = c.sourceKey,
                contentType = c.contentType,
                sourceApp = null,
                readingMinutes = null,
                addedAt = addedAt,
                readAt = addedAt.takeIf { link.archived },
                archivedAt = addedAt.takeIf { link.archived },
                deletedAt = null,
                fetchStatus = if (link.archived) FetchStatus.Fetched else FetchStatus.Pending,
                updatedAt = now,
            )
        }
    }?.withNoTimeAfter(now)

    // Otherwise the item sorts above everything for years, and its updatedAt wins against every later change.
    private fun SavedItem.withNoTimeAfter(now: Instant) = copy(
        addedAt = minOf(addedAt, now),
        readAt = readAt?.coerceAtMost(now),
        archivedAt = archivedAt?.coerceAtMost(now),
        deletedAt = deletedAt?.coerceAtMost(now),
        updatedAt = minOf(updatedAt, now),
    )

    /**
     * What to store when the device already has [existing] for the same normalized URL and the file has [incoming] (from
     * [newItem]): the copy updated last, under the device's id; the device's copy when both are equally new. Whichever is
     * kept, read wins over unread, unless either copy is deleted, and it takes the other's reading progress when it has
     * none. Returns [existing] itself when nothing changes.
     *
     * An [ImportLink.Partial] never changes an item the device has, its read state included: what the user did in Stash
     * is newer than another app's record, and a read dated long ago would let auto-archive take an unread link off the
     * shelf.
     */
    fun merge(existing: SavedItem, link: ImportLink, incoming: SavedItem): SavedItem {
        if (link is ImportLink.Partial) return existing
        val fileIsNewer = incoming.updatedAt > existing.updatedAt
        val kept = if (fileIsNewer) incoming.copy(id = existing.id) else existing
        val other = if (fileIsNewer) existing else incoming
        val readElsewhere = kept.readAt == null && other.readAt != null && kept.deletedAt == null && other.deletedAt == null
        val merged = if (readElsewhere) kept.copy(readAt = other.readAt) else kept
        return if (merged.readProgress == null && other.readProgress != null) merged.copy(readProgress = other.readProgress) else merged
    }

    /**
     * The days of both shelves. A day read on either one is a read day; with two reads the device's time stays. Days of
     * the [file] more than one day after [today] are dropped: [StreakEngine] ignores them until their date comes, and
     * would then count reads that never happened. Tomorrow can be a real read, made before travelling west.
     */
    fun streakDays(device: List<StreakDay>, file: List<StreakDay>, today: LocalDate): List<StreakDay> {
        val days = device.associateByTo(LinkedHashMap()) { it.date }
        val latest = today.plus(1, DateTimeUnit.DAY)
        for (day in file) if (day.date <= latest && days[day.date]?.firstReadAt == null) days[day.date] = day
        return days.values.toList()
    }
}
