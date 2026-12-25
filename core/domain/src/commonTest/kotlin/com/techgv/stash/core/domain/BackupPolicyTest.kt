package com.techgv.stash.core.domain

import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupFailure
import com.techgv.stash.core.model.BackupFrequency
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.BackupSuccess
import com.techgv.stash.core.model.StoredBackup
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

    private fun backup(last: Instant?, frequency: BackupFrequency = BackupFrequency.Daily, on: Boolean = true, wifiOnly: Boolean = true) =
        BackupPreferences(on = on, frequency = frequency, wifiOnly = wifiOnly, lastSuccess = last?.let { BackupSuccess(it, 1, 1, "") })

    private fun due(
        backup: BackupPreferences,
        now: Instant = this.now,
        zone: TimeZone = TimeZone.UTC,
        online: Boolean = true,
        unmetered: Boolean = true,
        changed: Boolean = true,
    ) = BackupPolicy.due(backup, online, unmetered, now, zone) { changed }

    // ---- when one is due ---------------------------------------------------------------------------------------

    @Test
    fun offOrByHandIsNeverDue() {
        assertEquals(BackupDue.No, due(backup(last = null, on = false)))
        assertEquals(BackupDue.No, due(backup(last = now - 90.days, on = false)))
        assertEquals(BackupDue.No, due(backup(last = null, frequency = BackupFrequency.ByHand)))
        assertEquals(BackupDue.No, due(backup(last = now - 90.days, frequency = BackupFrequency.ByHand)))
    }

    @Test
    fun theFirstBackupIsDueAtOnce() {
        for (frequency in listOf(BackupFrequency.Daily, BackupFrequency.Weekly)) assertEquals(BackupDue.Yes, due(backup(last = null, frequency)))
    }

    @Test
    fun aDailyBackupIsDueOnTheNextLocalDayHoweverFewHoursAgoTheLastWas() {
        val lateAtNight = Instant.parse("2026-11-11T23:50:00Z")
        assertEquals(BackupDue.No, due(backup(lateAtNight), now = Instant.parse("2026-11-11T23:59:59Z")))
        assertEquals(BackupDue.Yes, due(backup(lateAtNight), now = Instant.parse("2026-11-12T00:00:00Z")))
        // A daily job that starts five minutes earlier than yesterday.
        assertEquals(BackupDue.Yes, due(backup(now - 1.days + 5.minutes)))
        assertEquals(BackupDue.No, due(backup(now - 9.hours)))
    }

    @Test
    fun aWeeklyBackupIsDueOnTheSeventhDay() {
        assertEquals(BackupDue.No, due(backup(now - 6.days, BackupFrequency.Weekly)))
        assertEquals(BackupDue.No, due(backup(Instant.parse("2026-11-06T00:00:00Z"), BackupFrequency.Weekly)))
        assertEquals(BackupDue.Yes, due(backup(Instant.parse("2026-11-05T23:59:59Z"), BackupFrequency.Weekly)))
        assertEquals(BackupDue.Yes, due(backup(now - 30.days, BackupFrequency.Weekly)))
    }

    @Test
    fun theDayIsTheUsersOwn() {
        val last = Instant.parse("2026-11-12T03:00:00Z")
        // 08:30 and 15:30 in Kolkata; 22:00 the evening before and 05:00 in New York.
        assertEquals(BackupDue.No, due(backup(last), zone = TimeZone.of("Asia/Kolkata")))
        assertEquals(BackupDue.Yes, due(backup(last), zone = TimeZone.of("America/New_York")))
    }

    @Test
    fun travellingWestHoldsTheNextBackupBackByNoMoreThanItsDay() {
        // Made on the 13th in Kiritimati (UTC+14), then the user lands in Honolulu (UTC-10), where it is still the 12th.
        val last = Instant.parse("2026-11-12T10:30:00Z")
        val honolulu = TimeZone.of("Pacific/Honolulu")
        assertEquals(BackupDue.No, due(backup(last), now = Instant.parse("2026-11-12T20:00:00Z"), zone = honolulu))
        assertEquals(BackupDue.Yes, due(backup(last), now = Instant.parse("2026-11-13T10:00:00Z"), zone = honolulu))
    }

    @Test
    fun aDayOfTwentyThreeOrTwentyFiveHoursIsOneDay() {
        val berlin = TimeZone.of("Europe/Berlin")
        // Clocks go back on 25 October 2026: 00:30 to 23:30 local is 24 hours, on one date.
        assertEquals(BackupDue.No, due(backup(Instant.parse("2026-10-24T22:30:00Z")), now = Instant.parse("2026-10-25T22:30:00Z"), zone = berlin))
        // And forward on 29 March: noon to noon is 23 hours.
        assertEquals(BackupDue.Yes, due(backup(Instant.parse("2026-03-28T11:00:00Z")), now = Instant.parse("2026-03-29T10:00:00Z"), zone = berlin))
    }

    @Test
    fun aClockSetBackHoldsNoBackupUp() {
        // The last one was made while the clock was a year ahead: waiting for its next day would take that year.
        assertEquals(BackupDue.Yes, due(backup(now + 365.days)))
        assertEquals(BackupDue.Yes, due(backup(now + 365.days, BackupFrequency.Weekly)))
        assertEquals(BackupDue.Yes, due(backup(now + 1.milliseconds)))
    }

    @Test
    fun nothingNewIsNotDue() {
        assertEquals(BackupDue.No, due(backup(now - 30.days), changed = false))
        assertEquals(BackupDue.No, due(backup(now - 30.days), changed = false, online = false, unmetered = false))
    }

    @Test
    fun whetherAnythingChangedIsAskedOnlyWhenTheAnswerMatters() {
        for (backup in listOf(backup(null, on = false), backup(null, BackupFrequency.ByHand), backup(now - 1.hours))) {
            BackupPolicy.due(backup, online = true, unmetered = true, now, TimeZone.UTC) { error("asked for $backup") }
        }
    }

    @Test
    fun theNetworkChoiceDecidesWhereItMayRun() {
        assertEquals(BackupDue.NoNetwork, due(backup(null, wifiOnly = true), unmetered = false))
        assertEquals(BackupDue.Yes, due(backup(null, wifiOnly = false), unmetered = false))
        assertEquals(BackupDue.NoNetwork, due(backup(null, wifiOnly = false), online = false, unmetered = false))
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
    fun whatOnlyTheUserCanSolveIsToldAtOnceTheRestAfterThreeDays() {
        for (problem in BackupProblem.entries) {
            val atOnce = problem == BackupProblem.AccessLost || problem == BackupProblem.StorageFull
            assertEquals(problem.takeIf { atOnce }, BackupPolicy.problemToTell(BackupFailure(problem, since = now, at = now), now), "$problem")
            val almost = BackupFailure(problem, since = now - 3.days + 1.milliseconds, at = now)
            assertEquals(problem.takeIf { atOnce }, BackupPolicy.problemToTell(almost, now), "$problem")
            assertEquals(problem, BackupPolicy.problemToTell(BackupFailure(problem, since = now - 3.days, at = now), now), "$problem")
        }
        assertNull(BackupPolicy.problemToTell(null, now))
    }
}
