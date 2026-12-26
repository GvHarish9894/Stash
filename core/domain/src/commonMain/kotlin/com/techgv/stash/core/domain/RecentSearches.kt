package com.techgv.stash.core.domain

import com.techgv.stash.core.model.RecentSearch
import kotlin.time.Instant

object RecentSearches {
    const val MAX = 5

    /** No search anyone types is longer. The app itself sets no limit, but a file's text is not taken on trust. */
    private const val MAX_IMPORTED_LENGTH = 200

    /** Adds [query] at the front: at most 5, newest first, a case-insensitive repeat replaces the older entry. */
    fun add(recent: List<RecentSearch>, query: String, at: Instant): List<RecentSearch> {
        val text = query.trim()
        if (text.isEmpty()) return recent
        val others = recent.filterNot { it.query.equals(text, ignoreCase = true) }.sortedByDescending { it.usedAt }
        return (listOf(RecentSearch(text, at)) + others).take(MAX)
    }

    /**
     * The newest [MAX] searches of the device and an import file; a case-insensitive repeat keeps the newer one. Blank
     * queries of the [file] and ones over 200 characters are dropped.
     */
    fun merge(device: List<RecentSearch>, file: List<RecentSearch>): List<RecentSearch> =
        (device + file.filter { it.query.isNotBlank() && it.query.length <= MAX_IMPORTED_LENGTH })
            .sortedByDescending { it.usedAt }.distinctBy { it.query.lowercase() }.take(MAX)
}
