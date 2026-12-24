package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The words under the scores (docs/scores.md, "Words on the screen"). Synthetic score rows only. */
class ReadingTest {
    private val day = "2026-11-10"

    @Test
    fun sleepGoodNightFromTheLimit() {
        assertEquals("Good night", Reading.sleep(ScoreRow(day, sleep = 85))?.text)
        assertNull(Reading.sleep(ScoreRow(day)))
    }

    @Test
    fun sleepNamesThePartThatLostTheMostPoints() {
        // Duration loses 0.45 × 30 = 13.5, continuity 0.20 × 60 = 12.
        val short = ScoreRow(day, sleep = 70, sleepDuration = 70.0, sleepContinuity = 40.0, sleepRestoration = 100.0, sleepRegularity = 100.0)
        assertEquals("Short night", Reading.sleep(short)?.text)
        val restless = short.copy(sleepDuration = 100.0)
        assertEquals("Restless night", Reading.sleep(restless)?.text)
        // A tie: the order of the method. Continuity and restoration both lose 0.20 × 50 = 10.
        val tie = ScoreRow(day, sleep = 80, sleepDuration = 100.0, sleepContinuity = 50.0, sleepRestoration = 50.0, sleepRegularity = 100.0)
        assertEquals("Restless night", Reading.sleep(tie)?.text)
        // Before 14 nights there is no regularity.
        val early = ScoreRow(day, sleep = 75, sleepDuration = 100.0, sleepContinuity = 100.0, sleepRestoration = 30.0)
        assertEquals("Light sleep", Reading.sleep(early)?.text)
        val late = ScoreRow(day, sleep = 80, sleepDuration = 100.0, sleepContinuity = 100.0, sleepRestoration = 100.0, sleepRegularity = 10.0)
        assertEquals("Off schedule", Reading.sleep(late)?.text)
        // Method version 5: Settle loses 0.20 × 80 = 16, continuity 0.20 × 40 = 8.
        val slow = ScoreRow(day, sleep = 75, sleepDuration = 100.0, sleepContinuity = 60.0, sleepRestoration = 90.0, sleepSettle = 20.0)
        assertEquals("Slow to settle", Reading.sleep(slow)?.text)
    }

    @Test
    fun readinessAgainstTheNormalOfFifty() {
        assertEquals("Above normal", Reading.readiness(ScoreRow(day, readiness = 70))?.text)
        assertEquals("Normal", Reading.readiness(ScoreRow(day, readiness = 69))?.text)
        assertEquals("Normal", Reading.readiness(ScoreRow(day, readiness = 31))?.text)
        val below = Reading.readiness(ScoreRow(day, readiness = 30))
        assertEquals("Below normal", below?.text)
        assertTrue(below!!.warn)
        // While the normal builds there is no score and no word.
        assertNull(Reading.readiness(ScoreRow(day, readinessNights = 5)))
    }

    @Test
    fun loadFromTheActivityClasses() {
        // PAL 1.7 = Load 50, PAL 2.0 = Load 71. The words need no arc, thus no history.
        val row = ScoreRow(day, load = 49)
        assertEquals("Light day", Reading.load(row, today = false)?.text)
        assertEquals("Light so far", Reading.load(row, today = true)?.text)
        assertEquals("Active day", Reading.load(row.copy(load = 50), today = false)?.text)
        assertEquals("Active so far", Reading.load(row.copy(load = 70), today = true)?.text)
        assertEquals("Hard day", Reading.load(row.copy(load = 71), today = true)?.text)
        assertNull(Reading.load(ScoreRow(day), today = false))
    }

    @Test
    fun energyFollowsTheBars() {
        // 5 bars of 20%: 4 or 5 bars Plenty, 2 or 3 Fair, 1 or none Low.
        assertEquals(listOf(0, 1, 1, 2, 3, 3, 4, 5), listOf(0, 1, 20, 21, 41, 60, 61, 100).map(Reading::bars))
        assertEquals("Plenty", Reading.energy(61)?.text)
        assertEquals("Fair", Reading.energy(60)?.text)
        assertEquals("Fair", Reading.energy(21)?.text)
        val low = Reading.energy(20)
        assertEquals("Low", low?.text)
        assertTrue(low!!.warn)
        assertNull(Reading.energy(null))
    }
}
