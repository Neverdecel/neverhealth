package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.LocalDateTime

class LogsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun oneFilePerDayAndTailAcrossMidnight() {
        var now = LocalDateTime.of(2026, 11, 9, 23, 59, 58)
        val log = DayLog(tmp.root) { now }
        log.append("app", "voor middernacht")
        now = now.plusSeconds(4)
        log.append("app", "na middernacht")
        assertEquals(listOf("23:59:58 voor middernacht"), log.lines("app", LocalDate.of(2026, 11, 9)))
        assertEquals(listOf(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 10)), log.dates("app"))
        assertEquals(listOf("00:00:02 na middernacht", "23:59:58 voor middernacht"), log.tail("app", 5))
        assertEquals(emptyList<LocalDate>(), log.dates("sdk"))
    }

    @Test
    fun capKeepsTheNewestLines() {
        val log = DayLog(tmp.root) { LocalDateTime.of(2026, 11, 9, 12, 0) }
        repeat(40) { log.append("sdk", "line $it " + "x".repeat(30), capBytes = 400) }
        val lines = log.lines("sdk", LocalDate.of(2026, 11, 9))
        assertTrue(lines.last().contains("line 39 "))
        assertTrue(lines.first().contains("weggelaten"))
        assertEquals(1, lines.count { it.contains("weggelaten") })
        assertTrue(log.file("sdk", LocalDate.of(2026, 11, 9)).length() < 400 + 60)
    }

    @Test
    fun pruneKeepsRecentDays() {
        var now = LocalDateTime.of(2026, 11, 1, 8, 0)
        val log = DayLog(tmp.root) { now }
        log.append("app", "oud")
        now = LocalDateTime.of(2026, 11, 20, 8, 0)
        log.append("app", "nieuw")
        log.prune(14)
        assertFalse(log.file("app", LocalDate.of(2026, 11, 1)).exists())
        assertTrue(log.file("app", LocalDate.of(2026, 11, 20)).exists())
    }
}
