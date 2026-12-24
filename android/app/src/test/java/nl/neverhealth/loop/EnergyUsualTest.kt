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

    /** Rare: the day itself counts, at most 10% of all days, and an equal value in whole points is a tie. */
    @Test
    fun anUnusualValueIsAlsoRare() {
        for (n in 14..18) { assertTrue("$n", EnergyUsual.isRare(0, n)); assertTrue("$n", !EnergyUsual.isRare(1, n)) }
        for (n in 19..28) { assertTrue("$n", EnergyUsual.isRare(1, n)); assertTrue("$n", !EnergyUsual.isRare(2, n)) }
        fun unusual(value: Double, trainings: List<Double>, days: Int) =
            compare(use(80.0, value, 0.0), List(days - trainings.size) { use(80.0, 0.0, 0.0) } + trainings.map { use(80.0, it, 0.0) }).unusual.isNotEmpty()
        // 28 days: one equal or larger training is permitted, two are not.
        assertTrue(unusual(20.0, listOf(25.0, 10.0, 10.0), 28))
        assertTrue(!unusual(20.0, listOf(25.0, 22.0, 10.0), 28))
        // 19.6 and 20.4 are both 20 points on the screen: a tie counts, also when it is a little smaller.
        assertTrue(!unusual(20.4, listOf(19.6, 25.0), 28))
        assertTrue(unusual(20.6, listOf(20.4, 25.0), 28))
        // 14 days: no equal or larger training.
        assertTrue(unusual(20.0, listOf(10.0), 14))
        assertTrue(!unusual(20.0, listOf(20.0), 14))
        // The same rule for a low value.
        fun low(starts: List<Double>) = compare(use(50.0, 0.0, 0.0), List(28 - starts.size) { use(80.0, 0.0, 0.0) } + starts.map { use(it, 0.0, 0.0) }).unusual
        assertEquals(listOf(What.START), low(listOf(50.0, 55.0)).map { it.what })
        assertTrue(low(listOf(50.0, 40.0)).isEmpty())
    }

    /** One to three trainings each week with a random size, for 10 years: most training days are not unusual. */
    @Test
    fun mostTrainingDaysOfARegularPersonAreNotUnusual() {
        val rnd = kotlin.random.Random(5)
        for (weekdays in listOf(listOf(2), listOf(1, 4), listOf(0, 2, 5))) {
            val points = List(3650) { if (it % 7 in weekdays) rnd.nextDouble(8.0, 40.0) else rnd.nextDouble(0.0, 1.0) }
            val trainings = (28 until 3650).filter { it % 7 in weekdays }
            val found = trainings.count { d ->
                compare(use(80.0, points[d], 0.0), (1..28).map { use(80.0, points[d - it], 0.0) }).unusual.isNotEmpty()
            }
            val part = found.toDouble() / trainings.size
            println("Trainings each week: ${weekdays.size}, unusual training days: $part")
            assertTrue("${weekdays.size}: $part", part in 0.05..0.45)
        }
    }

    /** The effort is known up to the last read, thus the earlier days count up to the same minute. */
    @Test
    fun theComparisonIsAtTheLastRead() {
        fun at(readTo: LocalDateTime?) = EnergySplit(date.atTime(7, 0), 80, 40, emptyList(), 600, 0, readTo)
        assertEquals(480, comparedMinutes(at(date.atTime(15, 0)), date.atTime(20, 0)))
        assertEquals(780, comparedMinutes(at(date.atTime(23, 59)), date.atTime(20, 0)))
        assertEquals(780, comparedMinutes(at(null), date.atTime(20, 0)))
        // Each earlier day has its movement after 15:00. A read at 15:00 cannot show it yet for today.
        val late = List(20) { EnergyUsual.DayUse(80.0, DoubleArray(1000) { k -> if (k > 480) 30.0 else 0.0 }, DoubleArray(1000)) }
        val today = EnergyUsual.DayUse(80.0, DoubleArray(1000), DoubleArray(1000))
        val split = at(date.atTime(15, 0))
        val r = EnergyUsual.compare(EnergyUsual.Days(today, late), comparedMinutes(split, date.atTime(20, 0)))
        assertEquals("A usual day so far", headline(split, r, now = true).first)
    }

    @Test
    fun theDateIsNotOneOfItsEarlierDays() {
        val asked = mutableListOf<LocalDate>()
        val days = EnergyUsual.days(date) { asked.add(it); use(it.dayOfMonth.toDouble(), 0.0, 0.0) }
        assertEquals(10.0, days.today!!.start!!, 0.0)
        assertEquals((0L..28L).map { date.minusDays(it) }, asked)
        assertEquals((1L..28L).map { date.minusDays(it).dayOfMonth.toDouble() }, days.earlier.map { it.start })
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
