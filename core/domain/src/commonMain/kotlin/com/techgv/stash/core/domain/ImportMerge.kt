package com.techgv.stash.core.domain

import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.StreakDay
import kotlin.time.Instant

/** How imported data meets what the device has: merge, never wipe. Importing the same file twice changes nothing. */
object ImportMerge {
    /**
     * The item [link] stands for when the device does not have it: a full item as it is, or one built like a new save.
     * Null when a partial link's URL is not http(s).
     *
     * An archived partial link counts as read and archived now, since its file does not say when, and as already fetched:
     * nothing is downloaded for the archive, and neither "loading" nor "couldn't load" would be true.
     */
    fun newItem(link: ImportLink, ids: IdGenerator, now: Instant): SavedItem? = when (link) {
        is ImportLink.Full -> link.item
        is ImportLink.Partial -> LinkCapturePolicy.captureUrl(link.url, link.title)?.let { c ->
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
                addedAt = link.addedAt ?: now,
                readAt = now.takeIf { link.archived },
                archivedAt = now.takeIf { link.archived },
                deletedAt = null,
                fetchStatus = if (link.archived) FetchStatus.Fetched else FetchStatus.Pending,
                updatedAt = now,
            )
        }
    }

    /**
     * What to store when the device already has [existing] for the same normalized URL and the file has [incoming] (from
     * [newItem]): the copy updated last, under the device's id; the device's copy when both are equally new. Whichever is
     * kept, read wins over unread, unless either copy is deleted. A [ImportLink.Partial] knows less than the device, so
     * it can only add that the link was read. Returns [existing] itself when nothing changes.
     */
    fun merge(existing: SavedItem, link: ImportLink, incoming: SavedItem): SavedItem {
        val fileIsNewer = link is ImportLink.Full && incoming.updatedAt > existing.updatedAt
        val kept = if (fileIsNewer) incoming.copy(id = existing.id) else existing
        val other = if (fileIsNewer) existing else incoming
        val readElsewhere = kept.readAt == null && other.readAt != null && kept.deletedAt == null && other.deletedAt == null
        return if (readElsewhere) kept.copy(readAt = other.readAt) else kept
    }

    /** The days of both shelves. A day read on either one is a read day; with two reads the device's time stays. */
    fun streakDays(device: List<StreakDay>, file: List<StreakDay>): List<StreakDay> {
        val days = device.associateByTo(LinkedHashMap()) { it.date }
        for (day in file) if (days[day.date]?.firstReadAt == null) days[day.date] = day
        return days.values.toList()
    }
}
