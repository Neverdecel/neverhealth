package nl.neverhealth.loop

import com.google.gson.FieldNamingPolicy
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

/** The unusual periods. test_periods.py on the laptop runs the same cases. Invented values. */
class PeriodsTest {
    private val gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

    @Test
    fun sharedCases() {
        val cases = JsonParser.parseString(File(System.getProperty("nh.scoreCases"), "../periods/cases.json").readText()).asJsonArray
        assertTrue(cases.size() > 10)
        for (case in cases.map { it.asJsonObject }) {
            val name = case["name"].asString
            val rows = case["rows"].asJsonArray.map { gson.fromJson(it, ScoreRow::class.java) }.associateBy { LocalDate.parse(it.date) }
            val expected = case["periods"].asJsonArray.map { it.asJsonObject }
            val found = Periods.of(rows)
            assertEquals(name, expected.map { it["start"].asString to it["end"].asString }, found.map { "${it.start}" to "${it.end}" })
            for ((period, e) in found.zip(expected)) {
                val worst = e["worst"].asJsonArray.map { it.asJsonObject }.associateBy { it["metric"].asString }
                assertEquals(name, worst.keys, period.worst.map { it.sign.key }.toSet())
                for (f in period.worst) {
                    val w = worst.getValue(f.sign.key)
                    assertEquals(name, w["value"].asDouble, f.value, 1e-6)
                    assertEquals(name, w["normal"].asDouble, f.normal, 1e-6)
                    assertEquals(name, w["z"].asDouble, f.z, 1e-6)
                }
            }
        }
    }

    @Test
    fun theLineOnTheTrendsTabNeverAsks() {
        val today = LocalDate.of(2026, 11, 10)
        fun state(vararg p: Periods.Period, nights: Int = 40) = PeriodsState(today, p.toList(), emptyList(), nights)
        assertEquals("Your normal range needs 14 nights.", periodsLine(state(nights = 13)))
        assertEquals("None so far", periodsLine(state()))
        val old = Periods.Period(LocalDate.of(2025, 12, 31), LocalDate.of(2026, 1, 2), emptyList())
        val last = Periods.Period(LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 3), emptyList())
        assertEquals("Last: Wed 31 Dec 2025 – Fri 2 Jan", periodsLine(state(old)))
        assertEquals("Last: Sat 3 Oct", periodsLine(state(old, last)))
        assertEquals(3, old.days)
    }

    /** The typed note stays when Android makes the activity again, and when a sync makes the period longer. */
    @Test
    fun theDraft() {
        val p = Periods.Period(LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 5), emptyList())
        val d = NoteDraft.of(p, listOf(PhoneNote("a", p.start, p.start, "A cold", listOf("ziek")), PhoneNote("b", p.end, p.end, "", listOf("laat", "ziek"))))
        assertEquals(NoteDraft(p.start, p.end, "A cold", setOf("ziek", "laat"), existing = true), d)
        assertEquals(d, NoteDraft.of(d.toList()))
        assertEquals(NoteDraft(p.start, p.end), NoteDraft.of(NoteDraft.of(p, emptyList()).toList()))
        assertTrue(d.isFor(p.copy(end = p.end.plusDays(2))))
        assertTrue(!d.isFor(p.copy(start = p.end.plusDays(3), end = p.end.plusDays(4))))
    }
}
