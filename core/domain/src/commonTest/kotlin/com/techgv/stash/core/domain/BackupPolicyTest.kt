package com.techgv.stash.core.domain

import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupFailure
import com.techgv.stash.core.model.BackupFrequency
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.BackupSuccess
import com.techgv.stash.core.model.StoredBackup
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class BackupPolicyTest {
    private val now = Instant.parse("2026-11-12T10:00:00Z")

    private fun backup(last: Instant?, frequency: BackupFrequency = BackupFrequency.Daily, on: Boolean = true) =
        BackupPreferences(on = on, frequency = frequency, lastSuccess = last?.let { BackupSuccess(it, 1, 1, "") })

    private suspend fun isDue(backup: BackupPreferences, now: Instant = this.now, zone: TimeZone = TimeZone.UTC, changed: Boolean = true) =
        BackupPolicy.isDue(backup, now, zone) { changed }

    // ---- when one is due ---------------------------------------------------------------------------------------

    @Test
    fun offOrByHandIsNeverDue() = runTest {
        assertFalse(isDue(backup(last = null, on = false)))
        assertFalse(isDue(backup(last = now - 90.days, on = false)))
        assertFalse(isDue(backup(last = null, frequency = BackupFrequency.ByHand)))
        assertFalse(isDue(backup(last = now - 90.days, frequency = BackupFrequency.ByHand)))
    }

    @Test
    fun theFirstBackupIsDueAtOnce() = runTest {
        for (frequency in listOf(BackupFrequency.Daily, BackupFrequency.Weekly)) assertTrue(isDue(backup(last = null, frequency)))
    }

    @Test
    fun aDailyBackupIsDueOnTheNextLocalDayHoweverFewHoursAgoTheLastWas() = runTest {
        val lateAtNight = Instant.parse("2026-11-11T23:50:00Z")
        assertFalse(isDue(backup(lateAtNight), now = Instant.parse("2026-11-11T23:59:59Z")))
        assertTrue(isDue(backup(lateAtNight), now = Instant.parse("2026-11-12T00:00:00Z")))
        // A daily job that starts five minutes earlier than yesterday.
        assertTrue(isDue(backup(now - 1.days + 5.minutes)))
        assertFalse(isDue(backup(now - 9.hours)))
    }

    @Test
    fun aWeeklyBackupIsDueOnTheSeventhDay() = runTest {
        assertFalse(isDue(backup(now - 6.days, BackupFrequency.Weekly)))
        assertFalse(isDue(backup(Instant.parse("2026-11-06T00:00:00Z"), BackupFrequency.Weekly)))
        assertTrue(isDue(backup(Instant.parse("2026-11-05T23:59:59Z"), BackupFrequency.Weekly)))
        assertTrue(isDue(backup(now - 30.days, BackupFrequency.Weekly)))
    }

    @Test
    fun theDayIsTheUsersOwn() = runTest {
        val last = Instant.parse("2026-11-12T03:00:00Z")
        // 08:30 and 15:30 in Kolkata; 22:00 the evening before and 05:00 in New York.
        assertFalse(isDue(backup(last), zone = TimeZone.of("Asia/Kolkata")))
        assertTrue(isDue(backup(last), zone = TimeZone.of("America/New_York")))
    }

    @Test
    fun travellingWestHoldsTheNextBackupBackByNoMoreThanItsDay() = runTest {
        // Made on the 13th in Kiritimati (UTC+14), then the user lands in Honolulu (UTC-10), where it is still the 12th.
        val last = Instant.parse("2026-11-12T10:30:00Z")
        val honolulu = TimeZone.of("Pacific/Honolulu")
        assertFalse(isDue(backup(last), now = Instant.parse("2026-11-12T20:00:00Z"), zone = honolulu))
        assertTrue(isDue(backup(last), now = Instant.parse("2026-11-13T10:00:00Z"), zone = honolulu))
    }

    @Test
    fun aDayOfTwentyThreeOrTwentyFiveHoursIsOneDay() = runTest {
        val berlin = TimeZone.of("Europe/Berlin")
        // Clocks go back on 25 October 2026: 00:30 to 23:30 local is 24 hours, on one date.
        assertFalse(isDue(backup(Instant.parse("2026-10-24T22:30:00Z")), now = Instant.parse("2026-10-25T22:30:00Z"), zone = berlin))
        // And forward on 29 March: noon to noon is 23 hours.
        assertTrue(isDue(backup(Instant.parse("2026-03-28T11:00:00Z")), now = Instant.parse("2026-03-29T10:00:00Z"), zone = berlin))
    }

    @Test
    fun aClockSetBackHoldsNoBackupUp() = runTest {
        // The last one was made while the clock was a year ahead: waiting for its next day would take that year.
        assertTrue(isDue(backup(now + 365.days)))
        assertTrue(isDue(backup(now + 365.days, BackupFrequency.Weekly)))
        assertTrue(isDue(backup(now + 1.milliseconds)))
    }

    @Test
    fun nothingNewIsNotDue() = runTest {
        assertFalse(isDue(backup(now - 30.days), changed = false))
    }

    @Test
    fun whetherAnythingChangedIsAskedOnlyWhenTheAnswerMatters() = runTest {
        for (backup in listOf(backup(null, on = false), backup(null, BackupFrequency.ByHand), backup(now - 1.hours))) {
            BackupPolicy.isDue(backup, now, TimeZone.UTC) { error("asked for $backup") }
        }
    }

    @Test
    fun theNetworkChoiceDecidesWhereItMayRun() {
        val wifiOnly = BackupPreferences(wifiOnly = true)
        val anyNetwork = BackupPreferences(wifiOnly = false)
        assertNull(BackupPolicy.networkProblem(wifiOnly, online = true, unmetered = true))
        assertEquals(BackupProblem.NoWifi, BackupPolicy.networkProblem(wifiOnly, online = true, unmetered = false))
        assertNull(BackupPolicy.networkProblem(anyNetwork, online = true, unmetered = false))
        for (backup in listOf(wifiOnly, anyNetwork)) {
            assertEquals(BackupProblem.Offline, BackupPolicy.networkProblem(backup, online = false, unmetered = false))
        }
    }

    // ---- which ones are kept -------------------------------------------------------------------------------------

    private fun stored(id: String, installation: String) = StoredBackup(id, BackupFacts(installation, "Phone", 1, now, 1))

    @Test
    fun aNewBackupMakesTheEighthOfItsInstallationGo() {
        val mine = List(9) { stored("mine-$it", "me") }
        assertEquals(emptyList(), BackupPolicy.expired(mine.take(6), "me"), "seven with the new one")
        assertEquals(listOf("mine-6"), BackupPolicy.expired(mine.take(7), "me").map { it.id })
        assertEquals(listOf("mine-6", "mine-7", "mine-8"), BackupPolicy.expired(mine, "me").map { it.id })
    }

    @Test
    fun backupsOfOtherInstallationsNeverGoAndDoNotCount() {
        val others = List(20) { stored("other-$it", "installation-${it % 2}") }
        assertEquals(emptyList(), BackupPolicy.expired(others, "me"))
        val mixed = others.flatMapIndexed { n, other -> listOf(other, stored("mine-$n", "me")) }
        assertEquals((6 until 20).map { "mine-$it" }, BackupPolicy.expired(mixed, "me").map { it.id })
    }

    @Test
    fun anEmptyShelfIsOfferedTheNewestBackupUnlessItIsItsOwn() {
        assertNull(BackupPolicy.offer(emptyList(), "me"))
        assertEquals("theirs", BackupPolicy.offer(listOf(stored("theirs", "old phone"), stored("mine", "me")), "me")?.id)
        // The links in it were removed here afterwards, and stay removed.
        assertNull(BackupPolicy.offer(listOf(stored("mine", "me"), stored("theirs", "old phone")), "me"))
    }

    // ---- failures ------------------------------------------------------------------------------------------------

    @Test
    fun aRunThatJustFailedIsNotRepeatedByOpeningTheApp() {
        fun failed(at: Instant) = BackupFailure(BackupProblem.Offline, since = at - 1.days, at = at)
        assertFalse(BackupPolicy.justFailed(null, now))
        assertTrue(BackupPolicy.justFailed(failed(now), now))
        assertTrue(BackupPolicy.justFailed(failed(now - BackupPolicy.RETRY_AFTER + 1.milliseconds), now))
        assertFalse(BackupPolicy.justFailed(failed(now - BackupPolicy.RETRY_AFTER), now))
        assertFalse(BackupPolicy.justFailed(failed(now + 365.days), now), "a clock set back")
    }

    @Test
    fun aFailureKeepsItsStartAndTakesTheLatestProblem() {
        val first = BackupPolicy.failureAfter(null, BackupProblem.NoWifi, now - 2.days)
        assertEquals(BackupFailure(BackupProblem.NoWifi, since = now - 2.days, at = now - 2.days), first)
        assertEquals(BackupFailure(BackupProblem.Other, since = now - 2.days, at = now), BackupPolicy.failureAfter(first, BackupProblem.Other, now))
        // The clock was a year ahead at the first failure: three days from then would take that year.
        val ahead = BackupFailure(BackupProblem.Other, since = now + 365.days, at = now + 365.days)
        assertEquals(now, BackupPolicy.failureAfter(ahead, BackupProblem.Other, now).since)
    }

    @Test
    fun aMissingNetworkDoesNotHideWhatOnlyTheUserCanSolve() {
        for (known in listOf(BackupProblem.AccessLost, BackupProblem.StorageFull)) {
            val last = BackupFailure(known, since = now - 1.days, at = now - 1.days)
            for (network in listOf(BackupProblem.Offline, BackupProblem.NoWifi)) assertEquals(known, BackupPolicy.failureAfter(last, network, now).problem)
            assertEquals(BackupProblem.Other, BackupPolicy.failureAfter(last, BackupProblem.Other, now).problem, "the storage answered: that is news")
        }
    }

    @Test
    fun whatOnlyTheUserCanSolveIsToldAtOnceTheRestAfterThreeDays() {
        for (problem in BackupProblem.entries) {
            val atOnce = problem == BackupProblem.AccessLost || problem == BackupProblem.StorageFull
            assertEquals(problem.takeIf { atOnce }, BackupPolicy.problemToTell(BackupFailure(problem, since = now, at = now)), "$problem")
            val almost = BackupFailure(problem, since = now - 3.days + 1.milliseconds, at = now)
            assertEquals(problem.takeIf { atOnce }, BackupPolicy.problemToTell(almost), "$problem")
            assertEquals(problem, BackupPolicy.problemToTell(BackupFailure(problem, since = now - 3.days, at = now)), "$problem")
        }
        assertNull(BackupPolicy.problemToTell(null))
    }
}
