package com.techgv.stash.core.data

import com.techgv.stash.core.database.ArticleContentEntity
import com.techgv.stash.core.database.SavedItemEntity
import com.techgv.stash.core.database.StashDatabase
import com.techgv.stash.core.database.writeTransaction
import com.techgv.stash.core.domain.SettingsRepository
import com.techgv.stash.core.network.ExtractedArticle
import com.techgv.stash.core.network.FetchFailure
import com.techgv.stash.core.network.FetchFailureKind
import com.techgv.stash.core.network.ReaderExtractor
import com.techgv.stash.core.network.ReaderFetchResult
import com.techgv.stash.core.network.ReaderFetcher
import com.techgv.stash.core.platform.Connectivity
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** `lastOpenedAt` of an article nobody opened: eviction takes it before any opened one. */
internal val NEVER_OPENED = Instant.fromEpochMilliseconds(0)

/**
 * Saves the text of the newest unread links before anyone opens them, while the user's switch is on and the network is
 * unmetered. A download is not an open: it is evicted before every article the user opened.
 *
 * A page without an article, a dead link, and an article that does not fit in the cache beside the opened ones are
 * remembered as a row without text and tried again after [RETRY_AFTER]. A failure that may pass (a timeout, a busy
 * server, no connection) and a cancelled download are not remembered: the next run tries again.
 *
 * The extractor's guards are best effort (decision D23), so a page can still end the process (on iOS, by running out of
 * memory or stack; elsewhere the fetcher turns that into a page without an article). Every attempt is therefore
 * remembered before its fetch and taken back when it ends in a way worth repeating; one that never ended (a crash, or the
 * process killed meanwhile) is tried again after [RETRY_INTERRUPTED_AFTER].
 */
internal class ArticleDownloader(
    private val database: StashDatabase,
    private val fetcher: ReaderFetcher,
    private val clock: Clock,
    private val settings: SettingsRepository,
    private val connectivity: Connectivity,
    private val maxCacheBytes: Long = ARTICLE_CACHE_MAX_BYTES,
) {
    private val articles = database.articleContentDao()

    // One run at a time: a second one waits, then finds only what the first left.
    private val running = Mutex()

    /**
     * Downloads what is missing, or does nothing when the switch is off. Returns false when it could not start or
     * finish because the network is metered or the switch was turned off meanwhile: run it again later.
     */
    suspend fun run(): Boolean = running.withLock {
        if (!settings.preferences.first().saveArticlesOffline) return@withLock true
        if (!connectivity.isUnmetered()) return@withLock false
        coroutineScope {
            val downloads = launch { downloadAll() }
            val watch = launch {
                awaitStop()
                downloads.cancel()
            }
            downloads.join()
            watch.cancel()
            !downloads.isCancelled
        }
    }

    /** Returns when downloading is no longer allowed: the switch is off or the network became metered. */
    private suspend fun awaitStop() {
        val metered = flow {
            while (connectivity.isUnmetered()) delay(NETWORK_CHECK)
            emit(Unit)
        }
        merge(settings.preferences.filterNot { it.saveArticlesOffline }, metered).first()
    }

    private suspend fun downloadAll() {
        val attempted = HashSet<String>()
        val permits = Semaphore(CONCURRENCY)
        // Read again after each round, for links saved meanwhile; each item is tried once per run.
        while (true) {
            val items = missing().filter { attempted.add(it.id) }
            if (items.isEmpty()) return
            coroutineScope {
                items.forEach { item -> launch { permits.withPermit { isolated { download(item) } } } }
            }
        }
    }

    private suspend fun missing(): List<SavedItemEntity> {
        val unread = database.savedItemDao().newestUnread(MAX_ITEMS)
        val settled = articles.settledIds(unread.map { it.id }, ReaderExtractor.EXTRACTOR_VERSION, clock.now() - RETRY_AFTER).toSet()
        return unread.filter { it.id !in settled }
    }

    private suspend fun download(item: SavedItemEntity) {
        val attempt = withContext(NonCancellable) { begin(item.id) }
        try {
            val onlineBefore = connectivity.isOnline()
            when (val result = fetcher.fetch(item.url)) {
                is ReaderFetchResult.Extracted -> store(attempt, result.article)
                ReaderFetchResult.NotExtractable -> store(attempt, null)
                is FetchFailure -> {
                    // As in decision D20: a dead domain is reported as offline too, so it is one only on a device that was
                    // online before and after.
                    val dead = result.kind == FetchFailureKind.Offline && onlineBefore && connectivity.isOnline()
                    if (!result.retryable || dead) store(attempt, null) else takeBack(attempt)
                }
            }
        } catch (e: Throwable) {
            // Cancelled, or the database failed: not this page's doing. An Error the fetcher did not turn into a result
            // may be, so it leaves the attempt remembered, as a crash does. Not when this download was cancelled: Ktor then
            // rethrows the cause, which can be the Error of the page downloading beside it.
            if (e is Exception || !currentCoroutineContext().isActive) withContext(NonCancellable) { takeBack(attempt) }
            throw e
        }
    }

    /** The [row] written before the fetch, and what was there [before]. */
    private class Attempt(val before: ArticleContentEntity?, val row: ArticleContentEntity) {
        /** Whether [current] is still that row, not one the reader wrote meanwhile; opening it only moves `lastOpenedAt`. */
        fun wrote(current: ArticleContentEntity) = current.copy(lastOpenedAt = row.lastOpenedAt) == row
    }

    /**
     * Remembers the attempt before the page is fetched: a page that ends the process must not end it again at every
     * start. An older extractor's text is kept and marked current, which stops further attempts to replace it.
     */
    private suspend fun begin(id: String): Attempt = database.writeTransaction {
        val before = articles.get(id)
        val row = if (before != null && before.hasText) {
            before.copy(extractorVersion = ReaderExtractor.EXTRACTOR_VERSION)
        } else {
            // Back-dated, so an attempt that never ended is due again after RETRY_INTERRUPTED_AFTER.
            withoutText(id, clock.now() - RETRY_AFTER + RETRY_INTERRUPTED_AFTER)
        }
        articles.upsert(row)
        // Read back: the database keeps milliseconds, and [Attempt.wrote] compares with what it returns.
        Attempt(before, checkNotNull(articles.get(id)))
    }

    /** Ends [attempt] with its [article], or with none to save (null). */
    private suspend fun store(attempt: Attempt, article: ExtractedArticle?) = database.writeTransaction {
        val id = attempt.row.itemId
        val current = articles.get(id)
        // The user opened it in reader mode meanwhile: that copy is as new, and it counts as opened.
        if (current != null && current.hasText && !attempt.wrote(current)) return@writeTransaction
        when {
            article != null -> articles.upsert(article.toEntity(id, clock.now(), current?.lastOpenedAt ?: NEVER_OPENED))
            !attempt.row.hasText -> articles.upsert(withoutText(id, clock.now()))
        }
        // shortcut: ranks the whole cache once per download, as the reader does per open; trim once per round if a
        // nearly full cache makes this slow.
        articles.evictBeyond(maxCacheBytes)
    }

    /** Forgets [attempt], so the next run tries again. */
    private suspend fun takeBack(attempt: Attempt) = database.writeTransaction {
        val current = articles.get(attempt.row.itemId)
        when {
            current == null || !attempt.wrote(current) -> Unit
            attempt.before == null -> articles.delete(current.itemId)
            else -> articles.upsert(attempt.before.copy(lastOpenedAt = current.lastOpenedAt))
        }
    }

    private fun withoutText(id: String, at: Instant) =
        ArticleContentEntity(id, "", null, 0, at, ReaderExtractor.EXTRACTOR_VERSION, 0, NEVER_OPENED)

    companion object {
        const val MAX_ITEMS = 50
        const val CONCURRENCY = 2
        val RETRY_AFTER = 7.days
        val RETRY_INTERRUPTED_AFTER = 1.days
        val NETWORK_CHECK = 1.seconds
    }
}
