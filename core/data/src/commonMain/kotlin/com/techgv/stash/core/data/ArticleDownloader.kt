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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
 * server, no connection) is not remembered: the next run tries again.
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
        val onlineBefore = connectivity.isOnline()
        when (val result = fetcher.fetch(item.url)) {
            is ReaderFetchResult.Extracted -> store(item.id, result.article)
            ReaderFetchResult.NotExtractable -> store(item.id, null)
            is FetchFailure -> {
                // As in decision D20: a dead domain is reported as offline too, so it is one only on a device that was
                // online before and after.
                val dead = result.kind == FetchFailureKind.Offline && onlineBefore && connectivity.isOnline()
                if (!result.retryable || dead) store(item.id, null)
            }
        }
    }

    /** Null [article]: there is none to save. */
    private suspend fun store(id: String, article: ExtractedArticle?) = database.writeTransaction {
        val now = clock.now()
        val saved = articles.get(id)?.takeIf { it.hasText }
        when {
            // The user opened it in reader mode meanwhile: that copy is as new, and it counts as opened.
            saved != null && saved.extractorVersion >= ReaderExtractor.EXTRACTOR_VERSION -> return@writeTransaction
            article != null -> articles.upsert(article.toEntity(id, now, saved?.lastOpenedAt ?: NEVER_OPENED))
            // An older extractor's text is still the best there is: keep it, and stop trying to replace it.
            saved != null -> articles.upsert(saved.copy(extractorVersion = ReaderExtractor.EXTRACTOR_VERSION))
            else -> articles.upsert(ArticleContentEntity(id, "", null, 0, now, ReaderExtractor.EXTRACTOR_VERSION, 0, NEVER_OPENED))
        }
        // shortcut: ranks the whole cache once per download, as the reader does per open; trim once per round if a
        // nearly full cache makes this slow.
        articles.evictBeyond(maxCacheBytes)
    }

    companion object {
        const val MAX_ITEMS = 50
        const val CONCURRENCY = 2
        val RETRY_AFTER = 7.days
        val NETWORK_CHECK = 1.seconds
    }
}
