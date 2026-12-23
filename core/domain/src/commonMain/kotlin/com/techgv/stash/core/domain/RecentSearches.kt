package com.techgv.stash.core.domain

import com.techgv.stash.core.model.RecentSearch
import kotlin.time.Instant

object RecentSearches {
    const val MAX = 5

    /** Adds [query] at the front: at most 5, newest first, a case-insensitive repeat replaces the older entry. */
    fun add(recent: List<RecentSearch>, query: String, at: Instant): List<RecentSearch> {
        val text = query.trim()
        if (text.isEmpty()) return recent
        val others = recent.filterNot { it.query.equals(text, ignoreCase = true) }.sortedByDescending { it.usedAt }
        return (listOf(RecentSearch(text, at)) + others).take(MAX)
    }

    /** The newest [MAX] searches of both lists; a case-insensitive repeat keeps the newer one. */
    fun merge(first: List<RecentSearch>, second: List<RecentSearch>): List<RecentSearch> =
        (first + second).filter { it.query.isNotBlank() }.sortedByDescending { it.usedAt }.distinctBy { it.query.lowercase() }.take(MAX)
}
