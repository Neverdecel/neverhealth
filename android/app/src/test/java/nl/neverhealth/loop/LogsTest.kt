package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.io.File
import java.time.LocalDateTime
import java.time.LocalTime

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

    @Test
    fun equalLinesOfALoopDoNotFillTheLog() {
        var now = LocalDateTime.of(2026, 11, 9, 6, 0)
        val repeats = Repeats { now }
        val written = mutableListOf<String>()
        // Two lines in turn, 12 times each second for 20 minutes.
        repeat(14_400) {
            repeats.line("gestopt")?.let(written::add)
            repeats.line("alleen uploaden")?.let(written::add)
            now = now.plusNanos(83_000_000)
        }
        assertEquals(2 * (Repeats.FIRST + 4), written.size)
        assertEquals("gestopt (al 10000 keer, herhalingen weggelaten)", written.last { it.startsWith("gestopt") })
        // A line that comes back later is new again.
        now = now.plusMinutes(Repeats.QUIET_MIN + 1)
        assertEquals("gestopt", repeats.line("gestopt"))
    }

    @Test
    fun aKeyWithoutTheNumbersLimitsALineThatChanges() {
        var now = LocalDateTime.of(2026, 11, 9, 6, 0)
        val repeats = Repeats { now }
        val written = (1..200).mapNotNull { now = now.plusSeconds(20); repeats.line("gestopt, ${it / 3} min aan", "gestopt") }
        assertEquals(Repeats.FIRST + 2, written.size)
        assertEquals("gestopt, 33 min aan (al 100 keer, herhalingen weggelaten)", written.last())
    }

    /** The other lines of a read are no marks: the screen would count one read more than one time. */
    @Test
    fun aReadGivesOneMarkOnTheLoopScreen() {
        val worker = File("src/main/java/nl/neverhealth/loop/SyncWorker.kt").readText()
        for (start in listOf("Sync vanaf \$from: \$summary, ", "Scores bijgewerkt: ", "Upload: ")) assertTrue(start, "status.log(\"$start" in worker)
        val lines = listOf(
            "Tijden (achtergrond): verbinden 4.1 s, 24/7 ophalen 6.1 s; 1 van 15 24/7-bestanden, 402 kB, 15 zonder tijd in de lijst",
            "Scores bijgewerkt: 1 dag(en), 900 ms", "Opruimen: 80 s van deze uitlezing",
            "Sync vanaf 2026-11-09: ${SyncSummary(queued = 5, unchanged = 2)}, 22 s", "Upload: 9 bestand(en), 700 ms", "9 bestand(en) geüpload",
        )
        assertEquals(listOf(SyncMark(LocalTime.of(6, 0), true)), LoopState.syncs(lines.map { "06:00:00 $it" }))
        assertEquals(listOf(lines[3]), lines.filter(LoopState::isMark))
    }

    @Test
    fun theLogNeverHidesALineOfTheLoopScreen() {
        val repeats = Repeats { LocalDateTime.of(2026, 11, 9, 6, 0) }
        for (line in listOf("Uitlezen mislukt: LoopUnreachable Loop niet bereikbaar", "Sync vanaf 2026-11-09: 0 nieuw/gewijzigd, 1 ongewijzigd, 0 fouten, 4 s")) {
            val written = (1..9).mapNotNull { repeats.line(line) }
            assertEquals(9, LoopState.syncs(written.map { "06:00:00 $it" }).size)
        }
    }

    @Test
    fun theSharedLogHasNoDeviceAndNoValue() {
        val text = LogShare.text("neverhealth 1.2.3", listOf(
            "10:00:00 Gekoppeld als begeleidend apparaat (a0:9E:1a:00:00:01)", "10:00:01 Loop 0a1b2c3d",
            "10:00:02 Live-test: hartslag 61", "10:00:03 Sync vanaf 2026-11-10",
        ), "0A1B2C3D")
        assertEquals("neverhealth 1.2.3\n10:00:00 Gekoppeld als begeleidend apparaat (<address>)\n10:00:01 Loop <device>\n10:00:03 Sync vanaf 2026-11-10", text)
        assertTrue(LogShare.text("", List(9_000) { "10:00:00 a line of the log" }, null).length < 101_000)
    }
}
