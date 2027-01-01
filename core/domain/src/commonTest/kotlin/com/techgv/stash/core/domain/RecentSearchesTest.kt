package com.techgv.stash.core.domain

import com.techgv.stash.core.model.RecentSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class RecentSearchesTest {
    private fun recent(vararg queries: String) = queries.mapIndexed { i, q -> RecentSearch(q, T0 - (i + 1).minutes) }

    @Test
    fun newestFirstAtMostFive() {
        val result = RecentSearches.add(recent("e", "d", "c", "b", "a"), "f", T0)
        assertEquals(listOf("f", "e", "d", "c", "b"), result.map { it.query })
        assertEquals(T0, result.first().usedAt)
    }

    @Test
    fun caseInsensitiveRepeatMovesToTheFrontWithTheNewSpelling() {
        val result = RecentSearches.add(recent("compose", "room", "typography"), "  ROOM ", T0)
        assertEquals(listOf("ROOM", "compose", "typography"), result.map { it.query })
    }

    @Test
    fun blankQueriesAreIgnored() {
        val existing = recent("compose")
        assertEquals(existing, RecentSearches.add(existing, "   ", T0))
    }

    @Test
    fun mergingKeepsTheNewestOfBothOncePerQuery() {
        val here = recent("compose", "room", "paging") // 1, 2 and 3 minutes ago
        val file = listOf(RecentSearch("Room", T0), RecentSearch(" ", T0), RecentSearch("swift", T0 - 9.minutes), RecentSearch("ktor", T0 - 8.minutes), RecentSearch("old", T0 - 10.minutes))
        assertEquals(listOf("Room", "compose", "paging", "ktor", "swift"), RecentSearches.merge(here, file).map { it.query })
        assertEquals(here, RecentSearches.merge(here, here))
    }

    @Test
    fun aFilesOverlongSearchIsDroppedAndTheDevicesOwnStays() {
        val own = RecentSearch("x".repeat(300), T0 - 5.minutes)
        val file = listOf(RecentSearch("y".repeat(201), T0), RecentSearch("z".repeat(200), T0))
        assertEquals(listOf(file[1], own), RecentSearches.merge(listOf(own), file))
    }
}
