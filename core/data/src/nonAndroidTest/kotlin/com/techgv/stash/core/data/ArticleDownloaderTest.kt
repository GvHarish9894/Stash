package com.techgv.stash.core.data

import com.techgv.stash.core.database.ArticleContentEntity
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.ReaderResult
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.network.ReaderExtractor
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.savedItem
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private typealias Network = suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData

class ArticleDownloaderTest {
    private val page = TestData.articlePage("Saved")

    /** The data layer on an unmetered network. Like a real clock, this one is finer than the stored milliseconds. */
    private fun TestScope.onWifi(network: Network = page) = TestData(this, network = network).also {
        it.connectivity.unmetered = true
        it.clock.advanceBy(123.microseconds)
    }

    private suspend fun TestData.insertUnread(vararg ids: String) =
        insert(*ids.mapIndexed { n, id -> savedItem(id, addedAt = FIXTURE_NOW - n.minutes) }.toTypedArray())

    /** Ids with a saved article, not the rows that only remember a failed download. */
    private suspend fun TestData.savedIds() = strings("SELECT item_id FROM article_content WHERE html_bytes > 0 ORDER BY item_id")

    private suspend fun TestData.content(id: String) = database.articleContentDao().get(id)

    private fun oldArticle(id: String, html: String = "<p>Old text of $id.</p>") = ArticleContentEntity(
        id, html, null, html.length, FIXTURE_NOW, ReaderExtractor.EXTRACTOR_VERSION - 1, html.length.toLong(), FIXTURE_NOW - 1.days,
    )

    // ---- what is downloaded -----------------------------------------------------------------------------------

    @Test
    fun theNewestFiftyUnreadLinksAreSavedAndNothingElse() = runTest {
        val data = onWifi(TestData.articlePage("x", paragraphs = 3, repeat = 1))
        val unread = List(52) { "unread" + "$it".padStart(2, '0') }
        data.insertUnread(*unread.toTypedArray())
        listOf(ItemLifecycle.Read, ItemLifecycle.Archived, ItemLifecycle.Deleted).forEach {
            data.insert(savedItem("$it", it, addedAt = FIXTURE_NOW + 1.minutes))
        }

        assertTrue(data.downloader.run())

        assertEquals(unread.take(50).map { "https://example.com/$it" }, data.requests.sorted())
    }

    @Test
    fun aSavedArticleOpensOfflineAndIsNotDownloadedAgain() = runTest {
        val data = onWifi()
        data.insertUnread("a", "b")
        data.reader.article(ItemId("b")) // opened in reader mode before
        assertEquals(1, data.requests.size)

        assertTrue(data.downloader.run())
        assertEquals(listOf("https://example.com/b", "https://example.com/a"), data.requests)
        assertTrue(data.downloader.run())
        assertEquals(2, data.requests.size, "both are saved")

        data.network = { throw IOException("offline") }
        assertIs<ReaderResult.Ready>(data.reader.article(ItemId("a")))
    }

    @Test
    fun anOlderExtractorsArticleIsReplacedAndKeepsWhenItWasOpened() = runTest {
        val data = onWifi()
        data.insertUnread("a")
        data.database.articleContentDao().upsert(oldArticle("a"))

        data.downloader.run()

        val content = assertNotNull(data.content("a"))
        assertEquals(ReaderExtractor.EXTRACTOR_VERSION, content.extractorVersion)
        assertTrue("Saved" in content.extractedHtml)
        assertEquals(FIXTURE_NOW - 1.days, content.lastOpenedAt)
    }

    @Test
    fun aLinkSavedDuringARunIsDownloadedByThatRun() = runTest {
        val data = onWifi()
        data.insertUnread("a")
        val started = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        data.network = { started.complete(Unit); released.await(); page(it) }

        val run = async { data.downloader.run() }
        started.await()
        data.insertUnread("late")
        released.complete(Unit)

        assertTrue(run.await())
        assertEquals(listOf("a", "late"), data.savedIds())
    }

    // ---- when nothing is downloaded, and stopping -------------------------------------------------------------

    @Test
    fun nothingIsRequestedOnAMeteredNetworkOfflineOrWithTheSwitchOff() = runTest {
        val data = onWifi()
        data.insertUnread("a")

        data.connectivity.unmetered = false
        assertFalse(data.downloader.run(), "metered: later")
        data.connectivity.unmetered = true
        data.connectivity.online = false
        assertFalse(data.downloader.run(), "offline: later")
        data.connectivity.online = true
        data.bus.dispatch(Command.ChangeSetting { it.copy(saveArticlesOffline = false) })
        assertTrue(data.downloader.run(), "switched off: nothing to do")

        assertEquals(emptyList(), data.requests)
        assertEquals(emptyList(), data.strings("SELECT item_id FROM article_content"))
    }

    @Test
    fun turningTheSwitchOffOrAMeteredNetworkStopsARunningDownload() = runTest {
        val stops = mapOf<String, suspend (TestData) -> Unit>(
            "switch off" to { it.bus.dispatch(Command.ChangeSetting { prefs -> prefs.copy(saveArticlesOffline = false) }) },
            "metered" to { it.connectivity.unmetered = false },
        )
        for ((name, stop) in stops) {
            val started = CompletableDeferred<Unit>()
            val data = onWifi { started.complete(Unit); awaitCancellation() }
            data.insertUnread("a", "b", "c")

            val run = async { data.downloader.run() }
            started.await()
            stop(data)

            assertFalse(run.await(), "$name: not finished")
            assertTrue(data.requests.size <= 2, "$name: nothing new started")
            assertEquals(emptyList(), data.strings("SELECT item_id FROM article_content"), name)
            data.close()
        }
    }

    @Test
    fun aCancelledRunLeavesTheRestToTheNext() = runTest {
        val started = CompletableDeferred<Unit>()
        val data = onWifi { request ->
            if (request.url.encodedPath == "/a") page(request) else { started.complete(Unit); awaitCancellation() }
        }
        data.insertUnread("a", "b", "c")
        val run = launch { data.downloader.run() }
        started.await()
        assertNotNull(data.content("b"), "remembered while its page is fetched")
        run.cancelAndJoin()
        assertNull(data.content("b"), "taken back")

        data.network = page
        assertTrue(data.downloader.run())
        assertEquals(listOf("a", "b", "c"), data.savedIds())
    }

    // ---- idempotence ------------------------------------------------------------------------------------------

    @Test
    fun twoOverlappingRunsFetchEachItemOnceAndTwoAtATime() = runTest {
        val active = MutableStateFlow(0)
        val mostActive = MutableStateFlow(0)
        val two = CompletableDeferred<Unit>()
        val data = onWifi { request ->
            val now = active.updateAndGet { it + 1 }
            mostActive.updateAndGet { maxOf(it, now) }
            if (now == 2) two.complete(Unit)
            two.await()
            delay(20.milliseconds) // real time: long enough for a third request to start if one could
            active.updateAndGet { it - 1 }
            page(request)
        }
        // An even number, so no request waits for a partner that never comes.
        val ids = List(6) { "i$it" }
        data.insertUnread(*ids.toTypedArray())

        val runs = List(2) { async { data.downloader.run() } }

        assertEquals(listOf(true, true), runs.map { it.await() })
        assertEquals(ids.map { "https://example.com/$it" }, data.requests.sorted())
        assertEquals(2, mostActive.value)
    }

    // ---- failures ---------------------------------------------------------------------------------------------

    @Test
    fun aPageWithoutAnArticleOrADeadLinkIsTriedAgainOnlyAfterAWeek() = runTest {
        val permanent = mapOf<String, Network>(
            "no article" to TestData.html("<p>Short.</p>"),
            "gone" to TestData.status(HttpStatusCode.NotFound),
            "dead domain on an online device" to { throw IOException("no such host") },
        )
        for ((name, network) in permanent) {
            val data = onWifi(network)
            data.insertUnread("a")

            assertTrue(data.downloader.run(), name)
            data.clock.advanceBy(6.days)
            data.downloader.run()
            assertEquals(1, data.requests.size, name)

            data.clock.advanceBy(1.days)
            data.network = page
            data.downloader.run()
            assertEquals(listOf("a"), data.savedIds(), name)
            data.close()
        }
    }

    @Test
    fun aFailureThatMayPassIsTriedAgainByTheNextRun() = runTest {
        val passing = mapOf<String, (TestData) -> Network>(
            "timeout" to { { throw HttpRequestTimeoutException("https://example.com/a", 15_000) } },
            "busy server" to { TestData.status(HttpStatusCode.ServiceUnavailable) },
            "connection lost" to { data -> { data.connectivity.online = false; throw IOException("offline") } },
        )
        for ((name, network) in passing) {
            val data = onWifi()
            data.network = network(data)
            data.insertUnread("a")
            data.downloader.run()
            assertEquals(1, data.requests.size, "$name: once per run")
            assertNull(data.content("a"), "$name: nothing is remembered")

            data.connectivity.online = true
            data.network = page
            data.downloader.run()
            assertEquals(listOf("a"), data.savedIds(), name)
            data.close()
        }
    }

    @Test
    fun aPageThatEndsTheRunWithAnErrorIsLeftOutOfTheNextRuns() = runTest {
        // On Android an Error ends the app; a crash on iOS leaves the same row behind.
        val data = onWifi { request -> if (request.url.encodedPath == "/bad") throw Error("a parser bug") else page(request) }
        data.insertUnread("first", "bad", "last")
        assertFailsWith<Error> { data.downloader.run() }

        assertTrue(data.downloader.run())
        data.clock.advanceBy(23.hours)
        assertTrue(data.downloader.run())
        assertEquals(1, data.requests.count { it.endsWith("/bad") })
        assertEquals(listOf("first", "last"), data.savedIds())

        data.clock.advanceBy(1.hours)
        data.network = page
        data.downloader.run()
        assertEquals(listOf("bad", "first", "last"), data.savedIds(), "tried again after a day")
    }

    @Test
    fun anOlderExtractorsTextSurvivesEveryEndOfItsReplacement() = runTest {
        suspend fun TestData.assertOldText(version: Int, openedAt: Instant, name: String) {
            val content = assertNotNull(content("a"), name)
            assertTrue("Old text of a." in content.extractedHtml, name)
            assertEquals(version, content.extractorVersion, name)
            assertEquals(openedAt, content.lastOpenedAt, name)
        }
        val old = ReaderExtractor.EXTRACTOR_VERSION - 1
        val opened = FIXTURE_NOW - 1.days

        val crash = onWifi { throw Error("a parser bug") }
        crash.insertUnread("a")
        crash.database.articleContentDao().upsert(oldArticle("a"))
        assertFailsWith<Error> { crash.downloader.run() }
        crash.assertOldText(ReaderExtractor.EXTRACTOR_VERSION, opened, "error")
        assertTrue(crash.downloader.run())
        assertEquals(1, crash.requests.size, "error: the older text stays, and is not replaced")

        val busy = onWifi(TestData.status(HttpStatusCode.ServiceUnavailable))
        busy.insertUnread("a")
        busy.database.articleContentDao().upsert(oldArticle("a"))
        busy.downloader.run()
        busy.assertOldText(old, opened, "busy server")

        val started = CompletableDeferred<Unit>()
        val stopped = onWifi { started.complete(Unit); awaitCancellation() }
        stopped.insertUnread("a")
        stopped.database.articleContentDao().upsert(oldArticle("a"))
        val run = launch { stopped.downloader.run() }
        started.await()
        stopped.clock.advanceBy(1.minutes)
        assertNotNull(stopped.reader.savedArticle(ItemId("a"))) // read while its replacement downloads
        run.cancelAndJoin()
        stopped.assertOldText(old, FIXTURE_NOW + 1.minutes, "cancelled")

        for (data in listOf(busy, stopped)) {
            data.network = page
            data.downloader.run()
            assertTrue("Saved" in assertNotNull(data.content("a")).extractedHtml, "fetched again by the next run")
        }
    }

    @Test
    fun aFailedReplacementKeepsTheOlderText() = runTest {
        val data = onWifi(TestData.status(HttpStatusCode.NotFound))
        data.insertUnread("a")
        data.database.articleContentDao().upsert(oldArticle("a"))

        data.downloader.run()
        data.downloader.run()

        assertEquals(1, data.requests.size)
        assertTrue("Old text of a." in assertNotNull(data.content("a")).extractedHtml)
        assertNotNull(data.reader.savedArticle(ItemId("a")))
    }

    @Test
    fun aRememberedFailureIsNotASavedCopyAndDoesNotStopTheReaderFromTrying() = runTest {
        val data = onWifi(TestData.html("<p>Short.</p>"))
        data.insertUnread("a")
        data.downloader.run()

        assertNull(data.reader.savedArticle(ItemId("a")))
        data.network = { throw IOException("offline") }
        assertEquals(ReaderResult.Offline, data.reader.article(ItemId("a")))
        data.network = page
        assertIs<ReaderResult.Ready>(data.reader.article(ItemId("a")))
        assertEquals(listOf("a"), data.savedIds())
    }

    // ---- the cache budget -------------------------------------------------------------------------------------

    @Test
    fun downloadsNeverPushOutOpenedArticlesAndWhatDoesNotFitIsNotFetchedAgain() = runTest {
        val data = onWifi(TestData.articlePage("Long", repeat = 50)) // about 3.2 KB each; TestData's budget is 10,000 bytes
        data.insert(*listOf("opened1", "opened2").map { savedItem(it, addedAt = FIXTURE_NOW - 9.days) }.toTypedArray())
        listOf("opened1", "opened2").forEach { data.reader.article(ItemId(it)) }
        data.insertUnread("new3", "new2", "new1") // new3 is the newest, and like a UUIDv7 its id sorts last
        data.clock.advanceBy(1.days) // downloaded after the opens: still not an open
        // The newest finishes last, so it takes the room of one that was saved before it.
        val pages = data.network
        data.network = { request -> if (request.url.encodedPath == "/new3") delay(100.milliseconds); pages(request) }

        data.downloader.run()

        assertEquals(listOf("new3", "opened1", "opened2"), data.savedIds())
        val requests = data.requests.size
        data.downloader.run()
        assertEquals(requests, data.requests.size, "the ones without room wait")

        // Opening one more article costs the download, not an opened one.
        data.insert(savedItem("opened3", ItemLifecycle.Read, addedAt = FIXTURE_NOW - 9.days))
        data.reader.article(ItemId("opened3"))
        assertEquals(listOf("opened1", "opened2", "opened3"), data.savedIds())
    }

    @Test
    fun anArticleOpenedWhileItDownloadsStaysHoweverTheDownloadEnds() = runTest {
        val ends = mapOf(
            "saved" to page,
            "no article" to TestData.html("<p>Short.</p>"),
            "busy server" to TestData.status(HttpStatusCode.ServiceUnavailable),
        )
        for ((name, end) in ends) {
            val data = onWifi()
            data.insertUnread("a")
            val started = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            data.network = { started.complete(Unit); released.await(); end(it) }
            val run = async { data.downloader.run() }
            started.await()

            data.network = page
            assertIs<ReaderResult.Ready>(data.reader.article(ItemId("a")))
            released.complete(Unit)
            run.await()

            assertEquals(listOf("a"), data.savedIds(), name)
            assertEquals(FIXTURE_NOW, data.content("a")?.lastOpenedAt, name)
            data.close()
        }
    }

    // ---- the catch-up -----------------------------------------------------------------------------------------

    @Test
    fun theForegroundCatchUpDownloadsAfterTheMetadata() = runTest {
        val data = onWifi()
        data.insert(savedItem("a", fetchStatus = FetchStatus.Pending))
        var statusAtDownload: FetchStatus? = null
        data.network = { request ->
            if (data.requests.size == 2) statusAtDownload = data.item("a")?.fetchStatus
            page(request)
        }

        data.sync.onForeground()

        assertEquals(2, data.requests.size)
        assertEquals(FetchStatus.Fetched, statusAtDownload)
        assertEquals(listOf("a"), data.savedIds())
        assertTrue(data.settings.preferences.first().saveArticlesOffline, "on by default")
    }
}
