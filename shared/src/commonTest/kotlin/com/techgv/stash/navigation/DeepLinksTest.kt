package com.techgv.stash.navigation

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DeepLinksTest {
    @AfterTest
    fun clear() {
        DeepLinks.pending.value?.let(DeepLinks::consumed)
    }

    private fun opened(url: String): DeepLink {
        assertTrue(DeepLinks.open(url), url)
        return assertNotNull(DeepLinks.pending.value, url)
    }

    @Test
    fun readsEachLink() {
        assertEquals("0192-abc", assertIs<DeepLink.Reader>(opened("stash://reader/0192-abc")).itemId)
        assertEquals("id1", assertIs<DeepLink.Reader>(opened("stash://reader/id1?from=widget#x")).itemId)
        assertIs<DeepLink.Add>(opened("stash://add"))
        assertIs<DeepLink.Search>(opened("stash://search"))
        assertIs<DeepLink.Search>(opened("stash://search?from=elsewhere#x"))
        assertIs<DeepLink.ReadShort>(opened("stash-shortcut://read-short"))
    }

    @Test
    fun aUrlThatIsNoLinkOfTheAppChangesNothing() {
        val waiting = opened("stash://search")
        listOf(
            "", "stash://", "stash://settings", "stash://reader", "stash://reader/", "stash://reader/a/b", "stash://add/x", "stash://address",
            "https://example.com/stash://reader/x", "https://example.com/?u=stash://add",
            // Marks an item read, and iOS lets a web page open any stash:// URL.
            "stash://read-short",
        ).forEach { url ->
            assertFalse(DeepLinks.open(url), url)
            assertSame(waiting, DeepLinks.pending.value, url)
        }
    }

    @Test
    fun aLinkWaitsUntilItIsConsumedAndOnlyOneCallGetsIt() {
        val link = opened("stash://add")
        assertSame(link, DeepLinks.pending.value)
        assertTrue(DeepLinks.consumed(link))
        assertNull(DeepLinks.pending.value)
        assertFalse(DeepLinks.consumed(link), "a second window finds it taken")
    }

    @Test
    fun consumingAnOlderLinkKeepsANewerOneEvenTheSameLinkAgain() {
        for (newer in listOf("stash://reader/b", "stash://reader/a", "stash://add")) {
            val first = opened("stash://reader/a")
            val second = opened(newer)
            assertFalse(DeepLinks.consumed(first), newer)
            assertSame(second, DeepLinks.pending.value, newer)
            assertTrue(DeepLinks.consumed(second), newer)
            assertNull(DeepLinks.pending.value, newer)
        }
    }
}
