package com.techgv.stash.core.data

import androidx.paging.testing.asSnapshot
import com.techgv.stash.core.database.toEntity
import com.techgv.stash.core.database.toModel
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportLink
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.domain.LinkCapturePolicy
import com.techgv.stash.core.domain.SearchFilter
import com.techgv.stash.core.domain.ShelfRow
import com.techgv.stash.core.domain.StreakEngine
import com.techgv.stash.core.model.AppIcon
import com.techgv.stash.core.model.AutoArchivePeriod
import com.techgv.stash.core.model.ContentType
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.StreakDay
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.model.UserPreferences
import com.techgv.stash.core.platform.BackgroundJob
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.FakePickedFile
import com.techgv.stash.core.testing.SequenceIdGenerator
import com.techgv.stash.core.testing.savedItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Waits for work on other threads: the fetchers keep their real dispatcher, which virtual time does not move. */
private suspend fun <T> realTime(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(20.seconds) { block() } }

/** Export, check and import against the real database, settings file and side effects. */
class StashShelfTransferTest {
    private val TestData.importer get() = LinkImporter(database, SequenceIdGenerator("imported"), clock, zones)
    private val TestData.transfer get() = StashShelfTransfer(database, settings, importer, clock, zones, effects, sync, appScope)

    private suspend fun TestData.export(): ByteArray {
        val pieces = mutableListOf<ByteArray>()
        transfer.export("1.1.0") { pieces += it }
        return pieces.fold(ByteArray(0), ByteArray::plus)
    }

    private suspend fun TestData.check(text: String) = transfer.check(FakePickedFile(text.encodeToByteArray()))

    private suspend fun TestData.import(file: ByteArray): ImportResult =
        transfer.import(assertIs<ImportCheck.Ready>(transfer.check(FakePickedFile(file))).content)

    /** Imports [links] as another app's file would hand them over. */
    private suspend fun TestData.import(vararg links: ImportLink): ImportResult =
        transfer.import(ImportContent(ImportSource.Stash, links.size, links.asList().asFlow()))

    private suspend fun TestData.allItems(): List<SavedItem> = itemIds().map { item(it)!! }

    /** Every state an item can be in, with and without optional fields. */
    private val shelf = listOf(
        savedItem("unread", addedAt = FIXTURE_NOW - 1.days, description = "हिंदी, “quotes”\n\"and\" \\ 📚", imageUrl = "https://img/1.jpg", faviconUrl = "https://f/1.ico", sourceApp = "com.android.chrome"),
        savedItem("pending", addedAt = FIXTURE_NOW - 2.days, readingMinutes = null, fetchStatus = FetchStatus.Pending),
        savedItem("failed", addedAt = FIXTURE_NOW - 2.days, fetchStatus = FetchStatus.Failed, contentType = ContentType.Video),
        savedItem("read", ItemLifecycle.Read, addedAt = FIXTURE_NOW - 3.days, readProgress = 0.4f),
        savedItem("archived", ItemLifecycle.Archived, addedAt = FIXTURE_NOW - 9.days, contentType = ContentType.Repository),
        savedItem("deleted", ItemLifecycle.Deleted, addedAt = FIXTURE_NOW - 9.days),
    )

    // ---- a new phone ---------------------------------------------------------------------------------------------

    @Test
    fun aNewPhoneGetsEverythingBack() = runTest {
        val old = TestData(this)
        old.insert(*shelf.toTypedArray())
        for (back in 3 downTo 1) {
            old.clock.now = FIXTURE_NOW - back.days
            old.open("read")
        }
        old.clock.now = FIXTURE_NOW
        old.recentSearches.add("kotlin")
        old.bus.dispatch(Command.ChangeSetting { it.copy(theme = ThemeMode.Night, autoArchive = AutoArchivePeriod.Off, appIcon = AppIcon.Ink) })
        val file = old.export()

        val new = TestData(this)
        assertEquals(ImportResult.Done(imported = 5, alreadyThere = 0), new.import(file))
        new.settle()

        assertEquals(old.allItems(), new.allItems())
        assertEquals(old.streak.observeStreak().first(), new.streak.observeStreak().first())
        assertEquals(3, new.streak.observeStreak().first().count)
        assertEquals(old.recentSearches.observe().first(), new.recentSearches.observe().first())
        assertEquals(UserPreferences(theme = ThemeMode.Night, autoArchive = AutoArchivePeriod.Off), new.settings.preferences.first(), "not the icon: it belongs to the old phone")
    }

    @Test
    fun theCheckCountsTheLinksAndReadsTheDateWithoutWriting() = runTest {
        val old = TestData(this)
        old.insert(*shelf.toTypedArray())
        val file = old.export()

        val new = TestData(this)
        val content = assertIs<ImportCheck.Ready>(new.transfer.check(FakePickedFile(file))).content

        assertEquals(ImportSource.Stash, content.source)
        assertEquals(5, content.linkCount, "the deleted one is no link the user would count")
        assertEquals(FIXTURE_NOW, content.exportedAt)
        assertEquals(emptyList(), new.itemIds())
        assertEquals(UserPreferences(), new.settings.preferences.first())
    }

    @Test
    fun theExportIsTheDocumentedCompactJson() = runTest {
        val data = TestData(this)
        data.insert(savedItem("a", readingMinutes = null))
        assertEquals(
            """{"format":"stash-export","version":1,"exportedAt":"2026-11-12T10:00:00Z","appVersion":"1.1.0","settings":{""",
            data.export().decodeToString().substringBefore("\"theme\""),
        )
        assertEquals(
            """"streak":{"days":[]},"recentSearches":[],"items":[{"id":"a","url":"https://example.com/a","title":"Title a",""" +
                """"siteName":"example.com","domain":"example.com","sourceKey":"example.com","contentType":"Article",""" +
                """"addedAt":"2026-11-12T10:00:00Z","fetchStatus":"Fetched","updatedAt":"2026-11-12T10:00:00Z"}]}""",
            data.export().decodeToString().substringAfter("},"),
        )
    }

    @Test
    fun anEmptyShelfExportsAndImportsToo() = runTest {
        val file = TestData(this).export()
        assertEquals(ImportResult.Done(0, 0), TestData(this).import(file))
    }

    // ---- the streak (decision D13) -------------------------------------------------------------------------------

    /** Read on Nov 9 with nothing left unread: the days since are rest days that no row holds yet. */
    private suspend fun TestScope.readUp(): TestData = TestData(this).also {
        it.insert(savedItem("a", addedAt = FIXTURE_NOW - 9.days))
        it.clock.now = FIXTURE_NOW - 3.days
        it.markRead("a")
        it.clock.now = FIXTURE_NOW
        assertEquals(1, it.streak.observeStreak().first().count)
    }

    @Test
    fun aStreakKeptByAnEmptyShelfGoesOnOnTheNewPhone() = runTest {
        val old = readUp()
        val new = TestData(this)
        new.import(old.export())

        assertEquals(old.streak.observeStreak().first(), new.streak.observeStreak().first())
        old.clock.now += 5.days
        new.clock.now += 5.days
        new.sync.onTimeChanged()
        old.sync.onTimeChanged()
        assertEquals(1, new.streak.observeStreak().first().count, "still nothing unread")
        assertEquals(old.streak.observeStreak().first(), new.streak.observeStreak().first())
    }

    @Test
    fun restDaysOfTheFileSurviveOnAShelfWithUnreadLinks() = runTest {
        val file = readUp().export()
        val here = TestData(this)
        here.insert(savedItem("unread", addedAt = FIXTURE_NOW - 1.hours))

        here.import(file)

        assertNull(here.database.appStateDao().unreadZeroSince(), "something is unread here")
        assertEquals(1, here.streak.observeStreak().first().count)
        assertEquals(
            listOf(StreakDay(LocalDate(2026, 11, 9), FIXTURE_NOW - 3.days), StreakDay(LocalDate(2026, 11, 10), null), StreakDay(LocalDate(2026, 11, 11), null)),
            here.database.streakDayDao().all(),
        )
    }

    @Test
    fun unreadLinksArrivingOnAReadUpShelfStoreItsRestDays() = runTest {
        val here = readUp()
        here.import(ImportLink.Partial("https://example.com/new"))
        assertNull(here.database.appStateDao().unreadZeroSince())
        assertEquals(3, here.database.streakDayDao().all().size, "the read day and the two rest days since")
        assertEquals(1, here.streak.observeStreak().first().count)
    }

    @Test
    fun importedReadItemsAddNoStreakDays() = runTest {
        val here = TestData(this)
        here.import(ImportLink.Partial("https://example.com/a", archived = true), ImportLink.Full(savedItem("r", ItemLifecycle.Read)))
        assertEquals(emptyList(), here.database.streakDayDao().all())
        assertEquals(0, here.streak.observeStreak().first().count)
    }

    // ---- a shelf that already has items --------------------------------------------------------------------------

    @Test
    fun importingTheSameFileAgainChangesNothing() = runTest {
        val data = TestData(this)
        data.insert(*shelf.toTypedArray())
        val file = data.export()
        val before = data.allItems()

        assertEquals(ImportResult.Done(imported = 0, alreadyThere = 5), data.import(file))

        assertEquals(before, data.allItems())
        assertEquals(emptyList(), data.operations(), "an import writes no operations")
    }

    @Test
    fun aShelfWithItemsKeepsItsSettingsAndMergesTheRest() = runTest {
        val old = TestData(this)
        old.insert(*shelf.toTypedArray())
        old.bus.dispatch(Command.ChangeSetting { it.copy(theme = ThemeMode.Night) })
        old.recentSearches.add("from the file")
        val file = old.export()

        val here = TestData(this)
        here.insert(savedItem("mine", addedAt = FIXTURE_NOW - 1.hours))
        here.clock.now += 1.hours
        here.recentSearches.add("mine")
        assertEquals(ImportResult.Done(imported = 5, alreadyThere = 0), here.import(file))

        assertEquals(ThemeMode.Auto, here.settings.preferences.first().theme)
        assertEquals(listOf("mine", "from the file"), here.recentSearches.observe().first().map { it.query })
        assertEquals(shelf.size + 1, here.itemIds().size)
    }

    @Test
    fun aShelfWithOnlyRemovedLinksCountsAsEmpty() = runTest {
        val old = TestData(this)
        old.bus.dispatch(Command.ChangeSetting { it.copy(theme = ThemeMode.Night) })
        val here = TestData(this)
        here.insert(savedItem("gone", ItemLifecycle.Deleted))
        here.import(old.export())
        assertEquals(ThemeMode.Night, here.settings.preferences.first().theme)
    }

    @Test
    fun theSameLinkUnderAnotherIdIsOneItemAndATakenIdGetsANewOne() = runTest {
        val here = TestData(this)
        here.insert(
            savedItem("here", url = "https://example.com/same", addedAt = FIXTURE_NOW - 2.days),
            savedItem("taken", url = "https://example.com/other", addedAt = FIXTURE_NOW - 2.days),
        )
        val result = here.import(
            ImportLink.Full(savedItem("there", url = "https://example.com/same", title = "Newer title", addedAt = FIXTURE_NOW - 1.days)),
            ImportLink.Full(savedItem("taken", url = "https://example.com/third", addedAt = FIXTURE_NOW - 1.days)),
        )
        assertEquals(ImportResult.Done(imported = 1, alreadyThere = 1), result)
        assertEquals(listOf("here", "imported-1", "taken"), here.itemIds())
        assertEquals("Newer title", here.item("here")?.title)
        assertEquals("https://example.com/other", here.item("taken")?.url, "the link that had the id keeps it")
        assertEquals("https://example.com/third", here.item("imported-1")?.url)
    }

    @Test
    fun tombstonesRemoveAndAreCountedAsNeither() = runTest {
        val here = TestData(this)
        here.insert(savedItem("a", addedAt = FIXTURE_NOW - 5.days), savedItem("removed", ItemLifecycle.Deleted, addedAt = FIXTURE_NOW - 1.days))
        val result = here.import(
            ImportLink.Full(savedItem("a", addedAt = FIXTURE_NOW - 5.days, deletedAt = FIXTURE_NOW - 1.days)),
            ImportLink.Full(savedItem("removed", addedAt = FIXTURE_NOW - 3.days)),
            ImportLink.Full(savedItem("never here", ItemLifecycle.Deleted, addedAt = FIXTURE_NOW - 3.days)),
        )
        assertEquals(ImportResult.Done(imported = 0, alreadyThere = 0), result)
        assertTrue(here.allItems().all { it.lifecycle == ItemLifecycle.Deleted })
        assertEquals(3, here.itemIds().size)
        assertEquals(FIXTURE_NOW, here.database.appStateDao().unreadZeroSince(), "the last unread link left the shelf")
    }

    @Test
    fun aLinkListedTwiceInOneFileIsOneItem() = runTest {
        val here = TestData(this)
        val result = here.import(
            ImportLink.Partial("https://example.com/a?utm_source=x", "First"),
            ImportLink.Partial("https://EXAMPLE.com/a/", "Second", archived = true),
            ImportLink.Partial("javascript:void(0)"),
        )
        assertEquals(ImportResult.Done(imported = 1, alreadyThere = 1), result)
        val item = here.allItems().single()
        assertEquals("First", item.title)
        assertEquals(ItemLifecycle.Unread, item.lifecycle, "the first listing counts")
    }

    @Test
    fun anUnreadLinkStaysOnTheShelfWhenAnotherAppArchivedItLongAgo() = runTest {
        val here = TestData(this)
        val unread = savedItem("a", addedAt = FIXTURE_NOW - 1.days)
        here.insert(unread)

        val result = here.import(ImportLink.Partial(unread.url, "Pocket title", FIXTURE_NOW - 400.days, archived = true))
        here.bus.dispatch(Command.ApplyAutoArchive(AutoArchivePeriod.Days30))

        assertEquals(ImportResult.Done(imported = 0, alreadyThere = 1), result)
        assertEquals(listOf(unread), here.allItems())
    }

    @Test
    fun aReadInAnotherStashStillMarksTheLinkRead() = runTest {
        val here = TestData(this)
        val readAt = FIXTURE_NOW - 2.days
        here.insert(savedItem("a", addedAt = FIXTURE_NOW - 3.days, updatedAt = FIXTURE_NOW - 1.days))
        here.import(ImportLink.Full(savedItem("a", addedAt = FIXTURE_NOW - 3.days, readAt = readAt)))
        assertEquals(readAt, here.item("a")?.readAt)
    }

    // ---- side effects --------------------------------------------------------------------------------------------

    @Test
    fun anImportOfManyChunksRefreshesOnceSchedulesNoJobsAndSearchFindsIt() = runTest {
        val here = TestData(this)
        val links = List(1_234) { ImportLink.Partial("https://example.com/$it", title = "Zebracorn number $it", addedAt = FIXTURE_NOW - it.hours) }

        assertEquals(ImportResult.Done(imported = 1_234, alreadyThere = 0), here.import(*links.toTypedArray()))
        here.settle()

        assertEquals(1, here.scheduler.applyCount, "one re-plan")
        assertEquals(1, here.widget.published.size, "one widget update")
        assertEquals(1_234, here.widget.published.single().unreadCount)
        assertEquals(emptyList<BackgroundJob>(), here.jobs.scheduled)
        assertEquals(50, here.database.metadataAttemptDao().pendingIds(50).size, "left for the foreground catch-up")
        assertEquals(1_234, here.items.observeSearchChips("zebra").first().all)
        assertEquals("Zebracorn number 77", here.items.observeShelfSearch("number 77", SearchFilter.All).asSnapshot().first().item.title)
        // Room's triggers kept the external-content index equal to the table.
        here.strings("SELECT count(*) FROM saved_item_fts WHERE saved_item_fts MATCH '\"zebracorn\"'").let { assertEquals(listOf("1234"), it) }
    }

    // ---- fetching what was imported ------------------------------------------------------------------------------

    /** A network that answers every request with a page once [open] completes, and logs what it was asked for. */
    private class GatedNetwork(data: TestData) {
        val open = CompletableDeferred<Unit>()
        private val log = MutableStateFlow(emptyList<String>())
        val requests: List<String> get() = log.value

        init {
            data.network = { request ->
                log.update { it + request.url.toString() }
                open.await()
                TestData.html("<p>Body</p>", head = "<title>Fetched title</title>")(request)
            }
        }

        suspend fun awaitRequests(count: Int) = realTime { log.first { it.size >= count } }
    }

    private suspend fun TestData.awaitFetched(url: String) =
        realTime { items.observe(ItemId(strings("SELECT id FROM saved_item WHERE url = '$url'").single())).first { it?.fetchStatus == FetchStatus.Fetched } }

    @Test
    fun pendingLinksAreFetchedAfterTheResultWithNoForegroundInBetween() = runTest {
        val here = TestData(this)
        val network = GatedNetwork(here)
        val url = "https://example.com/pending"

        // Returns although no request can be answered yet.
        assertEquals(ImportResult.Done(imported = 1, alreadyThere = 0), here.import(ImportLink.Partial(url)))
        network.awaitRequests(1)
        assertEquals(FetchStatus.Pending, here.allItems().single().fetchStatus)

        network.open.complete(Unit)
        assertEquals("Fetched title", here.awaitFetched(url)?.title)
        assertEquals(listOf(url), network.requests)
        assertEquals(emptyList<BackgroundJob>(), here.jobs.scheduled, "no job per link, nor the daily one a foreground schedules")
    }

    @Test
    fun aSecondImportDuringTheFetchesFetchesNoLinkTwice() = runTest {
        val here = TestData(this)
        val network = GatedNetwork(here)
        val first = List(3) { "https://example.com/first$it" }
        val second = List(3) { "https://example.com/second$it" }

        here.import(*first.map { ImportLink.Partial(it) }.toTypedArray())
        network.awaitRequests(3)
        assertEquals(ImportResult.Done(imported = 3, alreadyThere = 3), here.import(*(first + second).map { ImportLink.Partial(it) }.toTypedArray()))

        network.open.complete(Unit)
        (first + second).forEach { here.awaitFetched(it) }
        assertEquals((first + second).sorted(), network.requests.sorted())
    }

    @Test
    fun whatWasImportedBeforeAFailureIsFetchedToo() = runTest {
        val here = TestData(this)
        val network = GatedNetwork(here).apply { open.complete(Unit) }
        val failing = flow {
            repeat(LinkImporter.CHUNK) { emit(ImportLink.Partial("https://example.com/$it", addedAt = FIXTURE_NOW - it.hours)) }
            throw IOException("the card was pulled out")
        }
        assertEquals(ImportResult.Failed, here.transfer.import(ImportContent(ImportSource.Stash, 800, failing)))
        here.awaitFetched("https://example.com/0")
        network.awaitRequests(50)
    }

    @Test
    fun aLinkReadLongAgoStaysOnTheShelfUntilTheNextForeground() = runTest {
        val here = TestData(this)
        val network = GatedNetwork(here).apply { open.complete(Unit) }
        here.import(
            ImportLink.Full(savedItem("old", addedAt = FIXTURE_NOW - 60.days, readAt = FIXTURE_NOW - 50.days)),
            ImportLink.Partial("https://example.com/pending"),
        )
        network.awaitRequests(1)
        here.awaitFetched("https://example.com/pending")
        assertEquals(ItemLifecycle.Read, here.item("old")?.lifecycle)

        here.sync.onForeground()
        assertEquals(ItemLifecycle.Archived, here.item("old")?.lifecycle)
    }

    @Test
    fun aReplacedTitleIsFoundUnderItsNewWordsOnly() = runTest {
        val here = TestData(this)
        here.insert(savedItem("a", title = "Swift notes", addedAt = FIXTURE_NOW - 2.days))
        here.import(ImportLink.Full(savedItem("a", title = "Kotlin notes", addedAt = FIXTURE_NOW - 1.days)))
        assertEquals(0, here.items.observeSearchChips("swift").first().all)
        assertEquals(1, here.items.observeSearchChips("kotlin").first().all)
    }

    // ---- files that cannot be imported ---------------------------------------------------------------------------

    @Test
    fun otherFilesAreNotExports() = runTest {
        val data = TestData(this)
        val others = listOf(
            "", "hello", "url,title\nnot a link,A", "<!DOCTYPE NETSCAPE-Bookmark-file-1>", "[]", "{}", """{"items":[{"title":"feed"}]}""",
            """{"format":"other","version":1}""", """{"version":9,"data":[1]}""", """{"format":7}""", "\u0000\u0001\u0002",
        )
        for (text in others) assertEquals(ImportCheck.NotAnExport, data.check(text), text)
    }

    @Test
    fun aNewerVersionIsRefusedWhateverElseItHolds() = runTest {
        val data = TestData(this)
        assertEquals(ImportCheck.NewerVersion, data.check("""{"format":"stash-export","version":2,"items":{"new":"shape"}}"""))
        assertEquals(ImportCheck.NewerVersion, data.check("""{"version":2,"format":"stash-export"}"""))
    }

    @Test
    fun aCutOffOrDamagedExportIsRefusedBeforeAnythingIsWritten() = runTest {
        val old = TestData(this)
        old.insert(*shelf.toTypedArray())
        val whole = old.export().decodeToString()
        val here = TestData(this)
        val damaged = listOf(
            whole.dropLast(1), whole.take(whole.length / 2), whole.replace("\"updatedAt\"", "\"changed\""), whole.replace("https://example.com/read", "file:///read"),
            whole.replace("2026-11-12T10:00:00Z", "yesterday"), whole.replace("\"version\":1,", ""), whole.replace("\"id\":\"read\"", "\"id\":\"\""),
        )
        for ((n, text) in damaged.withIndex()) assertEquals(ImportCheck.Unreadable, here.check(text), "case $n")
        assertEquals(emptyList(), here.itemIds())
    }

    @Test
    fun membersInAnotherOrderAndUnknownOnesAreFine() = runTest {
        val item = """{"id":"a","url":"https://example.com/a","title":"A","siteName":"s","domain":"d","sourceKey":"k","contentType":"Podcast","addedAt":"2026-11-10T00:00:00Z","updatedAt":"2026-11-10T00:00:00Z","tags":["x"]}"""
        val data = TestData(this)
        val content = assertIs<ImportCheck.Ready>(
            data.check("""{ "items": [$item], "later": {"a": [1]}, "exportedAt": "2026-11-11T00:00:00Z", "version": 1, "format": "stash-export" }"""),
        ).content
        assertEquals(ImportResult.Done(1, 0), data.transfer.import(content))
        assertEquals(ContentType.Article, data.item("a")?.contentType, "an unknown type reads like one in the database")
        assertEquals(FetchStatus.Pending, data.item("a")?.fetchStatus)
    }

    @Test
    fun aFileThatCannotBeReadIsUnreadable() = runTest {
        val broken = object : PickedFile {
            override val name = null
            override suspend fun read(onBytes: suspend (ByteArray) -> Unit) = throw IOException("the provider is gone")
        }
        assertEquals(ImportCheck.Unreadable, TestData(this).transfer.check(broken))
    }

    // ---- files that are not to be trusted ------------------------------------------------------------------------

    /** An export with these members; the clock of the phone that wrote it need not be right. */
    private fun exportText(items: String = "", streak: String = """{"days":[]}""", exportedAt: String = "2026-11-11T00:00:00Z") =
        """{"format":"stash-export","version":1,"exportedAt":"$exportedAt","streak":$streak,"items":[$items]}"""

    private fun itemText(id: String = "a", more: String = "", title: String = "A", name: String = "s") =
        """{"id":"$id","url":"https://example.com/a","title":"$title","siteName":"$name","domain":"$name","sourceKey":"$name",""" +
            """"addedAt":"2026-11-10T00:00:00Z","updatedAt":"2026-11-10T00:00:00Z"$more}"""

    @Test
    fun anItemCarriesNoMoreThanASaveWouldStore() = runTest {
        val here = TestData(this)
        val long = "x".repeat(100_000)
        val file = exportText(
            itemText(title = long, name = long, more = ""","description":"$long","sourceApp":"$long","imageUrl":"https://$long","faviconUrl":"http://f/1.ico","readingMinutes":-3"""),
        )
        assertEquals(ImportResult.Done(1, 0), here.import(file.encodeToByteArray()))

        val item = here.allItems().single()
        val byASave = checkNotNull(LinkCapturePolicy.captureUrl("https://example.com/a", long)).title
        assertEquals(byASave, item.title)
        assertEquals(300, item.description?.length)
        assertEquals(listOf(255, 255, 255, 255), listOf(item.siteName, item.domain, item.sourceKey, item.sourceApp.orEmpty()).map { it.length })
        assertNull(item.imageUrl, "too long")
        assertNull(item.faviconUrl, "not https")
        assertNull(item.readingMinutes)
    }

    @Test
    fun whatFitsIsKeptAsItIs() = runTest {
        val here = TestData(this)
        val image = "https://img.example/" + "x".repeat(2_048 - 20)
        here.import(exportText(itemText(title = "t".repeat(500), more = ""","imageUrl":"$image","faviconUrl":"$image","readingMinutes":0""")).encodeToByteArray())
        val item = here.allItems().single()
        assertEquals(500, item.title.length)
        assertEquals(listOf<String?>(image, image), listOf(item.imageUrl, item.faviconUrl))
        assertEquals(0, item.readingMinutes)
    }

    @Test
    fun anIdTheAppDoesNotMakeIsRefused() = runTest {
        val here = TestData(this)
        for (id in listOf("", "a/b", "../x", "a b", "a?b", "é", "x".repeat(65))) assertEquals(ImportCheck.Unreadable, here.check(exportText(itemText(id))), id)
        for (id in listOf("a", "id-1", "0192f0c1-7a3e-7cc0-b1f2-3d4e5f60718a", "x".repeat(64))) assertIs<ImportCheck.Ready>(here.check(exportText(itemText(id))), id)
    }

    @Test
    fun aFileFromAPhoneWithAWrongClockHoldsNothingInTheFuture() = runTest {
        val old = TestData(this)
        old.clock.now = FIXTURE_NOW + 400.days
        old.insert(savedItem("a", addedAt = FIXTURE_NOW + 399.days))
        old.markRead("a")

        val here = TestData(this)
        val content = assertIs<ImportCheck.Ready>(here.transfer.check(FakePickedFile(old.export()))).content
        assertEquals(FIXTURE_NOW, content.exportedAt)
        here.transfer.import(content)

        val item = here.item("a")!!
        assertEquals(listOf<Instant?>(FIXTURE_NOW, FIXTURE_NOW, FIXTURE_NOW), listOf(item.addedAt, item.readAt, item.updatedAt))
        assertEquals(emptyList(), here.database.streakDayDao().all())
        assertEquals(FIXTURE_NOW, here.database.appStateDao().unreadZeroSince())
    }

    @Test
    fun theOldestInstantsNeitherCrashNorMakeTheStreakWalkMillionsOfDays() = runTest {
        val here = TestData(this)
        for (time in listOf("-1000000000-01-01T00:00:00Z", "+1000000000-12-31T23:59:59Z")) {
            val file = exportText(streak = """{"days":[],"unreadZeroSince":"$time"}""", exportedAt = time)
            val content = assertIs<ImportCheck.Ready>(here.check(file), time).content
            StreakEngine.dayOf(content.exportedAt!!, here.zone) // what the confirmation shows
        }
        here.import(exportText(streak = """{"days":[],"unreadZeroSince":"-1000000000-01-01T00:00:00Z"}""").encodeToByteArray())
        assertEquals(Instant.fromEpochMilliseconds(0), here.database.appStateDao().unreadZeroSince())
        assertEquals(0, here.streak.observeStreak().first().count)
    }

    // ---- reading progress ----------------------------------------------------------------------------------------

    @Test
    fun theProgressIsANumberInTheFileAndLeftOutWhenThereIsNone() = runTest {
        val data = TestData(this)
        data.insert(savedItem("half", readProgress = 0.4f), savedItem("new"))
        val text = data.export().decodeToString()
        assertTrue(""""updatedAt":"2026-11-12T10:00:00Z","readProgress":0.4}""" in text, text)
        assertEquals(1, text.split("readProgress").size - 1, "only on the item that has one")
        assertTrue(""""version":1,""" in text, "an older app can still read the file")
    }

    @Test
    fun onlyANumberFromTheMiddleOfAnArticleIsTakenAsProgress() = runTest {
        val cases = mapOf(
            "0.4" to 0.4f, "4e-1" to 0.4f, "0.03" to 0.03f,
            // The top and the end of the page, like in the app.
            "0" to null, "1" to null,
            "-0.4" to null, "40" to null, "1e999" to null, "\"0.4\"" to null, "\"half\"" to null, "true" to null, "null" to null,
            "[0.4]" to null, "{\"share\":0.4}" to null,
        )
        for ((json, expected) in cases) {
            val here = TestData(this)
            assertEquals(ImportResult.Done(1, 0), here.import(exportText(itemText(more = ""","readProgress":$json""")).encodeToByteArray()), json)
            assertEquals(expected, here.item("a")!!.readProgress, json)
            here.close()
        }
    }

    @Test
    fun anOlderFileWithoutProgressKeepsTheProgressThisPhoneHas() = runTest {
        val here = TestData(this)
        here.insert(savedItem("a", addedAt = FIXTURE_NOW - 5.days, readProgress = 0.4f))
        // Without the member, and changed later than the copy here.
        assertEquals(ImportResult.Done(imported = 0, alreadyThere = 1), here.import(exportText(itemText()).encodeToByteArray()))
        assertEquals("A", here.item("a")!!.title)
        assertEquals(0.4f, here.item("a")!!.readProgress)
    }

    // ---- what the file tells about the user ----------------------------------------------------------------------

    @Test
    fun onlyLinksDeletedInTheLastThirtyDaysAreInTheFile() = runTest {
        val old = TestData(this)
        // More than a page of old ones first, so an export page can hold nothing but them.
        old.insert(*Array(600) { savedItem("a$it", ItemLifecycle.Deleted, addedAt = FIXTURE_NOW - 90.days) })
        old.insert(
            savedItem("edge", addedAt = FIXTURE_NOW - 60.days, deletedAt = FIXTURE_NOW - 30.days),
            savedItem("gone", addedAt = FIXTURE_NOW - 60.days, deletedAt = FIXTURE_NOW - 30.days - 1.hours),
            savedItem("here", addedAt = FIXTURE_NOW - 60.days),
        )
        val new = TestData(this)
        assertEquals(ImportResult.Done(1, 0), new.import(old.export()))
        assertEquals(listOf("edge", "here"), new.itemIds())
    }

    @Test
    fun anotherAppsArchiveKeepsItsOrderAndAges() = runTest {
        val here = TestData(this)
        val added = mapOf("old" to 900.days, "newest" to 3.days, "middle" to 40.days)
        here.import(*added.map { (name, ago) -> ImportLink.Partial("https://example.com/$name", name, FIXTURE_NOW - ago, archived = true) }.toTypedArray())
        val archive = here.items.observeArchive("").asSnapshot().filterIsInstance<ShelfRow.Card>().map { it.item }
        assertEquals(listOf("newest", "middle", "old"), archive.map { it.title })
        assertEquals(listOf<Instant?>(FIXTURE_NOW - 3.days, FIXTURE_NOW - 40.days, FIXTURE_NOW - 900.days), archive.map { it.archivedAt })
    }

    // ---- failures ------------------------------------------------------------------------------------------------

    @Test
    fun aFailureHalfwayKeepsWholeChunksAndASecondImportCompletesThem() = runTest {
        val here = TestData(this)
        val links = List(800) { ImportLink.Full(savedItem("i$it", addedAt = FIXTURE_NOW - it.hours)) }
        val failing = flow {
            links.take(700).forEach { emit(it) }
            throw IOException("the card was pulled out")
        }
        assertEquals(ImportResult.Failed, here.transfer.import(ImportContent(ImportSource.Stash, 800, failing)))
        here.settle()
        assertEquals(LinkImporter.CHUNK, here.itemIds().size)
        assertEquals(LinkImporter.CHUNK, here.widget.published.last().unreadCount, "what was merged shows")

        assertEquals(ImportResult.Done(imported = 300, alreadyThere = 500), here.import(*links.toTypedArray()))
        assertEquals(800, here.itemIds().size)
    }

    @Test
    fun aSinkThatFailsEndsTheExportAndTheShelfStillWorks() = runTest {
        val data = TestData(this)
        data.insert(*shelf.toTypedArray())
        assertFailsWith<IOException> { data.transfer.export("1") { throw IOException("disk full") } }
        assertIs<com.techgv.stash.core.domain.DispatchResult.Done>(data.bus.dispatch(Command.MarkRead(ItemId("unread"))))
    }
}
