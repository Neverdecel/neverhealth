package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime

class ReadPlanTest {
    private val today = LocalDate.of(2026, 11, 11)
    private fun at(h: Int, m: Int = 0, day: LocalDate = today) = day.atTime(h, m)

    @Test
    fun yesterdayIsReadAgainOnlyUntilACompleteReadAfterSixInTheMorning() {
        val yesterday = today.minusDays(1)
        // The last complete read was yesterday evening: yesterday is still open.
        assertEquals(yesterday, ReadPlan.from(at(21, 0, yesterday), at(0, 30), localEmpty = false))
        // A complete read at 05:59 does not close yesterday, a read at 06:00 does.
        assertEquals(yesterday, ReadPlan.from(at(5, 59), at(8, 0), localEmpty = false))
        assertEquals(today, ReadPlan.from(at(6, 0), at(8, 0), localEmpty = false))
    }

    @Test
    fun aGapIsReadBackToTheLastCompleteRead() {
        assertEquals(LocalDate.of(2026, 11, 3), ReadPlan.from(LocalDateTime.of(2026, 11, 4, 2, 0), at(12), localEmpty = false))
        // Not further back than the limit.
        assertEquals(today.minusDays(ReadPlan.MAX_READ_DAYS), ReadPlan.from(LocalDateTime.of(2025, 1, 1, 12, 0), at(12), localEmpty = false))
        // A clock that went back gives today, not a day in the future.
        assertEquals(today, ReadPlan.from(LocalDateTime.of(2026, 11, 20, 12, 0), at(12), localEmpty = false))
    }

    @Test
    fun anEmptyLocalCopyReadsAMonth() {
        assertEquals(today.minusDays(30), ReadPlan.from(null, at(12), localEmpty = true))
        assertEquals(today.minusDays(30), ReadPlan.from(at(11), at(12), localEmpty = true))
        assertEquals(today.minusDays(30), ReadPlan.from(null, at(12), localEmpty = false))
    }

    @Test
    fun chunksCoverEachDayOnce() {
        val parts = ReadPlan.chunks(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10))
        assertEquals(
            listOf(
                LocalDate.of(2026, 11, 1) to LocalDate.of(2026, 11, 4),
                LocalDate.of(2026, 11, 5) to LocalDate.of(2026, 11, 8),
                LocalDate.of(2026, 11, 9) to LocalDate.of(2026, 11, 10),
            ),
            parts,
        )
        assertEquals(listOf(today to today), ReadPlan.chunks(today, today))
        assertEquals(emptyList<Pair<LocalDate, LocalDate>>(), ReadPlan.chunks(today, today.minusDays(1)))
    }

    @Test
    fun aRecentReadIsEnough() {
        val now = Instant.parse("2026-11-11T12:00:00Z")
        assertTrue(ReadPlan.recentEnough(now.minusSeconds(59 * 60), now, 60))
        assertFalse(ReadPlan.recentEnough(now.minusSeconds(60 * 60), now, 60))
        assertFalse(ReadPlan.recentEnough(now.minusSeconds(10), now, 0))
        assertFalse(ReadPlan.recentEnough(null, now, 60))
    }

    @Test
    fun flappingPresenceStartsNoRead() {
        // Near the phone: "disappeared" and "appeared" every ~10 seconds.
        var appeared: Instant? = null
        var disappeared: Instant? = null
        var t = Instant.parse("2026-11-11T12:00:00Z")
        var reads = 0
        repeat(500) {
            disappeared = Presence.disappearedAt(appeared, disappeared, t)
            t = t.plusSeconds(10)
            if (Presence.readOnReturn(appeared, disappeared, null, t)) reads++
            appeared = t
            t = t.plusSeconds(1)
        }
        assertEquals(0, reads)
        assertFalse(Presence.skipWhileAway(appeared, disappeared, t))
    }

    @Test
    fun aReturnAfterAnAbsenceStartsARead() {
        val left = Instant.parse("2026-11-11T08:00:00Z")
        var appeared: Instant? = left.minusSeconds(5)
        var disappeared: Instant? = Presence.disappearedAt(appeared, null, left)
        // A second "disappeared" event of the same absence keeps the first time.
        disappeared = Presence.disappearedAt(appeared, disappeared, left.plusSeconds(60))
        assertEquals(left, disappeared)

        val back = left.plusSeconds(3 * 3600)
        assertTrue(Presence.skipWhileAway(appeared, disappeared, back))
        assertTrue(Presence.readOnReturn(appeared, disappeared, left.minusSeconds(600), back))
        // Not when a read started less than 30 minutes ago.
        assertFalse(Presence.readOnReturn(appeared, disappeared, back.minusSeconds(29 * 60), back))
        // The duplicate "appeared" event of the same return starts no second read.
        appeared = back
        assertFalse(Presence.readOnReturn(appeared, disappeared, null, back.plusSeconds(1)))
        // Away too long: the periodic job tries the band again.
        assertFalse(Presence.skipWhileAway(left.minusSeconds(5), left, left.plusSeconds(13 * 3600)))
        // Away for less than 10 minutes is no absence.
        assertFalse(Presence.away(left.minusSeconds(5), left, left.plusSeconds(9 * 60)))
    }

    private fun span(from: LocalDateTime, to: LocalDateTime, a: Activity) = Span(from, to, a)

    /** An example morning: asleep until 06:30, then awake. The band writes the sleep file later. */
    private fun morning(until: LocalDateTime) = listOf(
        span(at(0), at(0, 40), Activity.SLEEP),
        span(at(0, 40), at(0, 41), Activity.LIGHT),
        span(at(0, 41), at(6, 30), Activity.SLEEP),
        span(at(6, 30), until, Activity.LIGHT),
    )

    @Test
    fun awakeWithoutASleepFileWaitsForTheNight() {
        val wake = NightWait.wake(morning(at(6, 40)), hasNight = false)
        assertEquals(at(6, 30), wake)
        assertEquals(at(7, 10), NightWait.next(wake, at(6, 40)))
        // The read at 07:10 still has no night: again 30 minutes later.
        assertEquals(at(7, 40), NightWait.next(NightWait.wake(morning(at(7, 10)), hasNight = false), at(7, 10)))
    }

    @Test
    fun noWaitWithTheNightInOrDuringTheSleep() {
        assertNull(NightWait.wake(morning(at(7, 40)), hasNight = true))
        // Still asleep: the band makes the file after the wake-up.
        assertNull(NightWait.wake(morning(at(6, 30)).take(3), hasNight = false))
        // A short wake-up early in the night is not the end of the night.
        assertNull(NightWait.wake(morning(at(0, 41)).take(2), hasNight = false))
        // No data of today.
        assertNull(NightWait.wake(emptyList(), hasNight = false))
        // A day without sleep: nothing to wait for.
        assertNull(NightWait.wake(listOf(span(at(0), at(9), Activity.SEDENTARY)), hasNight = false))
    }

    @Test
    fun theSleepAtTheStartOfABlockDoesNotMoveTheWakeUp() {
        // After the read at 06:40, the band marked the first 6 minutes of the new block as sleep.
        val classes = morning(at(6, 40)) + span(at(6, 40), at(6, 46), Activity.SLEEP) + span(at(6, 46), at(9, 10), Activity.LIGHT)
        assertEquals(at(6, 30), NightWait.wake(classes, hasNight = false))
        // Thus the wait ends 3 hours after the real wake-up.
        assertNull(NightWait.next(NightWait.wake(classes, hasNight = false), at(9, 10)))
        // A read just after the previous read: the short sleep at the end is not a new night.
        assertEquals(at(6, 30), NightWait.wake(morning(at(6, 40)) + span(at(6, 40), at(6, 44), Activity.SLEEP), hasNight = false))
    }

    @Test
    fun theWaitEndsThreeHoursAfterTheWakeUp() {
        val wake = at(6, 30)
        assertEquals(at(9, 30), NightWait.next(wake, at(9)))
        assertNull(NightWait.next(wake, at(9, 1)))
        assertNull(NightWait.next(null, at(6, 50)))
    }
}
