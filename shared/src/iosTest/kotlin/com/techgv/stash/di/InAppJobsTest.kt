package com.techgv.stash.di

import com.techgv.stash.core.data.APPLICATION_SCOPE
import com.techgv.stash.core.data.StashSync
import com.techgv.stash.core.database.StashDatabase
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.CommandBus
import com.techgv.stash.core.domain.DispatchResult
import com.techgv.stash.core.domain.LinkCapturePolicy
import com.techgv.stash.core.domain.ManualLink
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.network.createStashHttpClient
import com.techgv.stash.core.platform.BackgroundJob
import com.techgv.stash.core.platform.BackgroundJobs
import com.techgv.stash.core.platform.Connectivity
import com.techgv.stash.core.platform.NotificationScheduler
import com.techgv.stash.core.preferences.createStashDataStore
import com.techgv.stash.core.testing.FakeConnectivity
import com.techgv.stash.core.testing.FakeNotificationScheduler
import com.techgv.stash.navigation.inMemoryStashDatabase
import com.techgv.stash.platform.tempDirectory
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The iOS jobs that run at once in the app process (`FetchMetadata`, `DownloadArticles`), through the real platform
 * module and data layer, on storage of their own. The network, its metering and the notification scheduler are fakes.
 */
class InAppJobsTest {
    /** Paths requested, in order. */
    private val requested = MutableStateFlow(emptyList<String>())
    private val network = CompletableDeferred<Unit>()

    private fun requests(path: String) = requested.value.count { it == path }

    /** Runs [block] on a real dispatcher with the app graph; every page answers [body] once [network] completes. */
    private fun withApp(unmetered: Boolean, body: String, block: suspend (Koin) -> Unit) = runTest {
        val engine = MockEngine { request ->
            requested.update { it + request.url.encodedPath }
            network.await()
            respond(
                "<html><head><title>Fetched in the app</title></head><body>$body</body></html>",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "text/html; charset=utf-8"),
            )
        }
        val appJob = SupervisorJob()
        val app = koinApplication {
            modules(
                appModule,
                module {
                    single(APP_GROUP_DIRECTORY) { tempDirectory() }
                    single { inMemoryStashDatabase() }
                    // The app's own file may have one owner per process, and each test starts a graph.
                    single { createStashDataStore(tempDirectory() + "/settings.preferences_pb") }
                    single(WIDGET_RELOAD) { {} }
                    // The real scheduler needs an app bundle, which the test runner does not have.
                    single<NotificationScheduler> { FakeNotificationScheduler() }
                    single<Connectivity> { FakeConnectivity(unmetered = unmetered) }
                    single<HttpClient> { createStashHttpClient(engine) }
                    single(APPLICATION_SCOPE) { CoroutineScope(appJob + Dispatchers.Default) }
                },
            )
        }
        try {
            withContext(Dispatchers.Default) { block(app.koin) }
        } finally {
            appJob.cancelAndJoin()
            app.koin.getOrNull<StashDatabase>()?.close()
            app.close()
        }
    }

    /** Saving schedules both jobs through the real IosBackgroundJobs. */
    private suspend fun Koin.save(path: String): ItemId {
        val capture = (LinkCapturePolicy.validateManual("https://example.org$path") as ManualLink.Valid).capture
        return checkNotNull((get<CommandBus>().dispatch(Command.SaveLink(capture, null)) as DispatchResult.Done).itemId)
    }

    private suspend fun waitUntil(condition: suspend () -> Boolean) =
        withTimeout(20.seconds) { while (!condition()) delay(10.milliseconds) }

    @Test
    fun aSavedLinkIsFetchedOnceAndQuickRepeatsDoNotFetchAgain() = withApp(unmetered = false, body = "words") { koin ->
        val path = "/metadata"
        val id = koin.save(path)
        waitUntil { requests(path) > 0 }
        // While that fetch waits on the network, the same job twice more: the data layer's in-flight guard
        // answers retry-later without a second request.
        repeat(2) { koin.get<BackgroundJobs>().schedule(BackgroundJob.FetchMetadata(id)) }
        delay(300.milliseconds)
        network.complete(Unit)
        val items = koin.get<StashDatabase>().savedItemDao()
        waitUntil { items.get(id.value)?.fetchStatus == FetchStatus.Fetched }
        assertEquals("Fetched in the app", items.get(id.value)?.title)
        assertEquals(1, requests(path), "one metadata fetch, and no article on a metered network")
    }

    @Test
    fun linksSavedInTheAppAreDownloadedAtOnceAndEachOnlyOnce() {
        val article = "<article>" + List(6) {
            "<p>Paragraph $it is long enough to read like an article, with sentences, commas and enough words to pass the " +
                "extractor's threshold, and not like a navigation bar, a footer or other page chrome.</p>"
        }.joinToString("") + "</article>"
        withApp(unmetered = true, body = article) { koin ->
            val paths = List(3) { "/article-$it" }

            val first = koin.save(paths[0])
            // Its metadata fetch and its download both start while the network holds every answer: neither waits for the
            // other, and the save has already returned.
            waitUntil { requests(paths[0]) == 2 }

            // A burst of saves, repeated jobs and a foreground catch-up, all while that download runs.
            val ids = listOf(first) + paths.drop(1).map { koin.save(it) }
            repeat(3) { koin.get<BackgroundJobs>().schedule(BackgroundJob.DownloadArticles) }
            val catchUp = koin.get<CoroutineScope>(APPLICATION_SCOPE).launch { koin.get<StashSync>().onForeground() }
            delay(300.milliseconds)
            network.complete(Unit)

            val articles = koin.get<StashDatabase>().articleContentDao()
            waitUntil { ids.all { (articles.get(it.value)?.htmlBytes ?: 0) > 0 } }
            catchUp.join()
            // Waits for the jobs still queued behind the run that did the work.
            koin.get<StashSync>().downloadArticles()
            assertEquals(paths.associateWith { 2 }, paths.associateWith(::requests), "one metadata fetch and one download each")
        }
    }
}
