package nl.neverhealth.loop

import nl.neverhealth.loop.EnergyUsual.What
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.LocalDateTime

/** The headline of the Energy screen: the day against the own earlier days. */
class EnergyUsualTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val date = LocalDate.of(2026, 11, 10)
    private val row = ScoreRow("$date", energy = 80, hrMax = 190.0, restDayHr = 60.0, hrRaisedLimit = 90.0)

    /** A day with a constant use from the first minute on. */
    private fun use(start: Double?, movement: Double?, heart: Double?) =
        EnergyUsual.DayUse(start, DoubleArray(600) { movement ?: Double.NaN }, DoubleArray(600) { heart ?: Double.NaN })

    private fun compare(today: EnergyUsual.DayUse?, earlier: List<EnergyUsual.DayUse>) = EnergyUsual.compare(EnergyUsual.Days(today, earlier), 300)

    private fun split(start: Int = 80, end: Int = 40) = EnergySplit(date.atTime(7, 0), start, end, emptyList(), 600, 0, null)

    private val usual = List(14) { use(80.0 + it % 3, 3.0, 0.0) }

    @Test
    fun aUsualDay() {
        val r = compare(use(81.0, 6.9, 3.9), usual)
        assertEquals(emptyList<What>(), r.unusual.map { it.what })
        assertTrue(r.complete)
        assertEquals("A usual day so far", headline(split(), r, now = true).first)
        assertEquals("A usual day", headline(split(), r, now = false).first)
        assertTrue(headline(split(), r, now = true).second.contains("14 earlier days"))
    }

    /** The normal range is the median ± 2 spreads, and a spread is at least 2 points: 4 points here. */
    @Test
    fun theLargestDifferenceIsTheHeadline() {
        assertEquals(listOf(What.MOVEMENT), compare(use(81.0, 7.1, 0.0), usual).unusual.map { it.what })
        val r = compare(use(70.0, 9.0, 20.0), usual)
        assertEquals(listOf(What.HEART, What.START, What.MOVEMENT), r.unusual.map { it.what })
        val (title, text) = headline(split(), r, now = true)
        assertEquals("Raised heart rate used more than usual", title)
        assertEquals("Your usual start: 81%. Your usual by now: raised heart rate 0, movement −3.", text)
        assertEquals("Started lower than usual", headline(split(), compare(use(60.0, 3.0, 0.0), usual), true).first)
        assertEquals("Started higher than usual", headline(split(), compare(use(99.0, 3.0, 0.0), usual), true).first)
        val active = List(20) { use(80.0, 15.0, 0.0) }
        assertEquals("Movement used less than usual", headline(split(), compare(use(80.0, 1.0, 0.0), active), true).first)
    }

    /** A person with a large variation has a wide range. */
    @Test
    fun theRangeFollowsTheOwnVariation() {
        val varied = List(20) { use(80.0, if (it % 2 == 0) 5.0 else 25.0, 0.0) }
        assertTrue(compare(use(80.0, 30.0, 0.0), varied).unusual.isEmpty())
    }

    @Test
    fun fewDaysGiveNoComparison() {
        val r = compare(use(20.0, 60.0, 60.0), usual.take(13))
        assertTrue(r.unusual.isEmpty())
        val (title, text) = headline(split(), r, now = true)
        assertEquals("80% at the start, 40% now", title)
        assertEquals("Compares with your own days after 14 complete days. Now: 13.", text)
    }

    @Test
    fun missingInputsDoNotCount() {
        // 13 days with a heart rate and 5 without: movement has a normal, the heart rate does not.
        val earlier = usual.take(13) + List(5) { use(80.0, 3.0, null) }
        val calm = compare(use(80.0, 3.0, 0.0), earlier)
        assertEquals(13, calm.days)
        assertEquals("80% at the start, 40% now", headline(split(), calm, now = true).first)
        // A known part can still be unusual.
        assertEquals("Movement used more than usual", headline(split(), compare(use(80.0, 20.0, null), earlier), now = true).first)
        // A part of the day itself is missing: never "a usual day".
        val missing = headline(split(), compare(use(80.0, 3.0, null), usual), now = true)
        assertEquals("80% at the start, 40% now", missing.first)
        assertTrue(missing.second.startsWith("Not compared"))
        assertEquals("Not compared with earlier days: the start is not measured.",
            headline(split(), compare(use(null, 3.0, 0.0), usual), now = true).second)
        assertTrue(headline(split(), compare(null, usual), now = true).second.startsWith("Not compared"))
    }

    // ── The use of one day ──────────────────────────────────────────────────

    private fun inputs(
        metUntil: LocalDateTime = date.plusDays(1).atStartOfDay(),
        hrUntil: LocalDateTime = metUntil,
        nightBefore: Boolean = true,
    ): Energy.Inputs {
        val nights = listOfNotNull(date, date.minusDays(1).takeIf { nightBefore }).associateWith {
            Energy.Night(it, it.atTime(0, 0), it.atTime(7, 0), listOf(it.atTime(0, 0) to it.atTime(7, 0)))
        }
        val hours = { t: LocalDateTime -> t.hour + t.minute / 60.0 }
        val met = (0 until 2880).map { date.atStartOfDay().plusSeconds(30L * it) }.filter { it.isBefore(metUntil) }
            .map { MetSample(it, if (hours(it) in 9.0..<10.0) 8.0 else 1.2) }
        val hr = (0 until 288).map { date.atTime(0, 2).plusMinutes(5L * it) }.filter { it.isBefore(hrUntil) }
            .map { HrPoint(it, if (hours(it) in 12.0..<13.0) 150f else 65f) }
        return Energy.Inputs({ nights[it] }, { emptyList() }, { if (it == date) hr else emptyList() }, { emptyList() }, metOf = { if (it == date) met else emptyList() })
    }

    /** The points are those of the split of the screen, at each minute. */
    @Test
    fun theUseOfADayIsItsSplit() {
        val inp = inputs()
        val use = EnergyUsual.day(date, inp, row, 45.0)!!
        val e = Energy.day(date, inp, 190.0, until = date.atTime(23, 59), restHr = 60.0, raisedLimit = 90.0, vo2max = 45.0)
        for (k in 0..1019 step 7) {
            val s = EnergySplit.of(e, e.curve.first { it.ts == date.atTime(7, 0).plusMinutes(k.toLong()) }, 190.0, 45.0)!!
            assertEquals("movement $k", -s.part(EnergySplit.Kind.MOVEMENT).exact!!, use.at(What.MOVEMENT, k)!!, 1e-9)
            assertEquals("heart $k", -s.part(EnergySplit.Kind.HEART).exact!!, use.at(What.HEART, k)!!, 1e-9)
        }
        assertTrue(use.at(What.HEART, 600)!! > 4)
        // Later than the end of the date: the last value.
        assertEquals(use.at(What.MOVEMENT, 1019)!!, use.at(What.MOVEMENT, 1400)!!, 0.0)
    }

    @Test
    fun aDayWithAGapDoesNotCountAfterTheGap() {
        val use = EnergyUsual.day(date, inputs(metUntil = date.atTime(12, 0)), row, 45.0)!!
        assertNotNull(use.at(What.MOVEMENT, 300))
        assertNull(use.at(What.MOVEMENT, 600))
        val noHr = EnergyUsual.day(date, inputs(hrUntil = date.atTime(12, 0)), row, 45.0)!!
        assertNotNull(noHr.at(What.MOVEMENT, 600))
        assertNotNull(noHr.at(What.HEART, 300))
        assertNull(noHr.at(What.HEART, 600))
    }

    @Test
    fun missingInputsOfADay() {
        assertEquals(80.0, EnergyUsual.day(date, inputs(), row, 45.0)!!.start!!, 0.0)
        // The battery started full only because there was no earlier night.
        assertNull(EnergyUsual.day(date, inputs(nightBefore = false), row, 45.0)!!.start)
        assertNull(EnergyUsual.day(date, inputs(), row.copy(restDayHr = null), 45.0)!!.at(What.HEART, 60))
        assertNull(EnergyUsual.day(date, inputs(), row, null)!!.at(What.MOVEMENT, 60))
        assertNull(EnergyUsual.day(date.plusDays(1), inputs(), row, 45.0))
    }

    /** From the local copy, with 28 earlier days. The time is for the log: a laptop is faster than a phone. */
    @Test
    fun fromTheLocalCopy() {
        val store = LocalStore(tmp.newFolder())
        store.energyDay(EnergyDay.WALK, date, date.atTime(20, 0), history = 28)
        val scores = ScoreStore(tmp.newFolder())
        val ftu = Ftu("MALE", "1990-01-01", 180f, 75f, maxHr = 190, restingHr = 60, vo2Max = 45,
            trainingBackground = 20, typicalDay = "MOSTLY_SITTING", sleepGoalMinutes = 480)
        ScoreRows.update(store, scores, null, ftu, date, date)
        val times = List(3) {
            val t = System.nanoTime()
            Detail.load(store, scores, date, ftu, date)
            val u = System.nanoTime()
            EnergyUsual.load(store, scores, date, ftu)
            (u - t) / 1_000_000 to (System.nanoTime() - u) / 1_000_000
        }
        println("Detail.load and EnergyUsual.load in ms: $times")
        val r = EnergyUsual.compare(EnergyUsual.load(store, scores, date, ftu), 12 * 60)
        assertTrue("${r.days}", r.days >= 14)
        assertEquals(What.MOVEMENT, r.unusual.first().what)
    }
}
