package nl.neverhealth.loop

import nl.neverhealth.loop.EnergySplit.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.random.Random

/** The split of the battery adds up to the value of [Energy] for each minute, exact and in whole points. */
class EnergySplitTest {
    private val day = LocalDate.of(2026, 11, 10)
    private val vo2 = 45.0

    /**
     * [nights] nights that end on [day] at 07:00, with a sample of MET and heart rate each 30 seconds of the day.
     * Class SEDENTARY is not necessary: the test gives the resting heart rate.
     */
    private fun energy(
        asleepH: Long = 8,
        nights: Int = 7,
        met: (Double) -> Double = { 1.2 },
        bpm: (Double) -> Float = { 65f },
        withMet: Boolean = true,
        rest: Double? = 60.0,
        vo2max: Double? = vo2,
        next: Energy.Night? = null,
        until: LocalDateTime = day.atTime(23, 59),
    ): Energy.Result {
        val all = (0 until nights).map { day.minusDays(it.toLong()) }.associateWith {
            val end = it.atTime(7, 0)
            Energy.Night(it, end.minusHours(asleepH), end, listOf(end.minusHours(asleepH) to end))
        } + listOfNotNull(next).associateBy { it.date }
        val times = (0 until 2880).map { day.atStartOfDay().plusSeconds(30L * it) }
        fun h(t: LocalDateTime) = t.hour + t.minute / 60.0
        val inp = Energy.Inputs(
            recorded = { all[it] },
            activityOf = { emptyList() },
            samplesOf = { d -> if (d == day) times.map { HrPoint(it, bpm(h(it))) } else emptyList() },
            trainingsOf = { emptyList() },
            metOf = { d -> if (d == day && withMet) times.map { MetSample(it, met(h(it))) } else emptyList() },
        )
        return Energy.day(day, inp, 190.0, until = until, restHr = rest, raisedLimit = rest?.plus(30), vo2max = vo2max)
    }

    private fun Energy.Result.split(h: Int, m: Int = 0, vo2max: Double? = vo2): EnergySplit? =
        EnergySplit.of(this, curve.first { it.ts == day.atTime(h, m) }, 190.0, vo2max)

    /** Each minute of the day: the exact parts and the whole points give the battery of [Energy]. */
    private fun check(e: Energy.Result, vo2max: Double? = vo2) {
        for (p in e.curve.filter { !it.ts.isBefore(e.night!!.end) }) {
            val s = EnergySplit.of(e, p, 190.0, vo2max)!!
            val raw = (p.reservoir - p.load - 70) / 30 * 100
            val start = (e.curve.first { it.ts == s.from }.let { it.reservoir - it.load } - 70) / 30 * 100
            assertEquals("${p.ts} exact", raw, start + s.parts.sumOf { it.exact ?: 0.0 }, 1e-6)
            assertEquals("${p.ts} whole", s.end, s.start + s.parts.sumOf { it.points ?: 0 })
            assertEquals("${p.ts} shown", Scores.roundHalfUp(p.energy), s.shown)
            for (x in s.parts) if (x.exact != null) assertTrue("${p.ts} ${x.kind} ${x.exact} ${x.points}", abs(x.exact!! - x.points!!) < 1)
            assertTrue(s.part(Kind.AWAKE).exact!! <= 0)
            assertTrue(s.part(Kind.ASLEEP).exact!! >= 0)
            assertTrue((s.part(Kind.MOVEMENT).exact ?: 0.0) <= 0)
            assertTrue((s.part(Kind.HEART).exact ?: 0.0) <= 1e-9)
        }
    }

    @Test
    fun atTheWakeUpNothingIsUsed() {
        val e = energy(asleepH = 6)
        val s = e.split(7)!!
        assertEquals(e.energy, s.start)
        assertEquals(s.start, s.end)
        assertEquals(listOf(0, 0, 0, 0), s.parts.map { it.points })
        assertNull(s.most)
    }

    @Test
    fun calmDayIsOnlyTimeAwake() {
        val e = energy()
        check(e)
        val s = e.split(17)!!
        assertEquals(600, s.awakeMin)
        // docs/scores.md, "The battery scale": 3.5% each hour awake.
        assertEquals(-34.7, s.part(Kind.AWAKE).exact!!, 0.05)
        assertEquals(0, s.part(Kind.MOVEMENT).points)
        assertEquals(0, s.part(Kind.HEART).points)
        assertEquals(Kind.AWAKE, s.most)
    }

    /** One hour of movement, then one hour of the same effort that only the heart rate shows. */
    @Test
    fun movementAndHeartRateAreSeparate() {
        val run = energy(met = { if (it in 9.0..<10.0) 8.0 else 1.2 })
        val x = 7 / (vo2 / 3.5 - 1)
        val want = -Energy.D / Energy.mawt(x) / 30 * 100
        run.split(12)!!.let {
            assertEquals(want, it.part(Kind.MOVEMENT).exact!!, 1e-6)
            assertEquals(0.0, it.part(Kind.HEART).exact!!, 1e-9)
        }
        val bike = energy(bpm = { if (it in 9.0..<10.0) (60 + x * 130).toFloat() else 65f })
        bike.split(12)!!.let {
            assertEquals(0.0, it.part(Kind.MOVEMENT).exact!!, 1e-9)
            assertEquals(want, it.part(Kind.HEART).exact!!, 0.01)
        }
        // Both: the movement counts first, the heart rate only for what it adds.
        val both = energy(met = { if (it in 9.0..<10.0) 6.0 else 1.2 }, bpm = { if (it in 9.0..<10.0) 160f else 65f })
        listOf(run, bike, both).forEach(::check)
        both.split(12)!!.let {
            assertTrue(it.part(Kind.MOVEMENT).points!! < 0)
            assertTrue(it.part(Kind.HEART).points!! < 0)
        }
    }

    @Test
    fun belowZeroShowsZeroAndStillAddsUp() {
        val e = energy(asleepH = 5, met = { if (it in 9.0..<12.0) 9.0 else 1.2 })
        check(e)
        val s = e.split(22)!!
        assertTrue("${s.end}", s.end < 0)
        assertEquals(0, s.shown)
        assertEquals(Kind.MOVEMENT, s.most)
    }

    @Test
    fun startBelowZero() {
        // Nights of 2 hours: the reservoir is below 70% at the wake-up.
        val e = energy(asleepH = 2)
        check(e)
        val s = e.split(12)!!
        assertTrue("${s.start}", s.start < 0)
        assertEquals(0, e.energy)
        assertEquals(0, s.shown)
    }

    @Test
    fun missingInputsAreNotZero() {
        val noMet = energy(withMet = false)
        val noVo2 = energy(vo2max = null)
        for ((e, v) in listOf(noMet to vo2, noVo2 to null)) {
            check(e, v)
            val s = e.split(15, vo2max = v)!!
            assertNull(s.part(Kind.MOVEMENT).points)
            assertNull(s.part(Kind.HEART).points)
        }
        assertNull(noMet.split(15)!!.readTo)
        // Without the daytime resting heart rate, only the movement counts.
        val noRest = energy(rest = null, met = { if (it in 9.0..<10.0) 8.0 else 1.2 }, bpm = { 150f })
        check(noRest)
        val s = noRest.split(15)!!
        assertTrue(s.part(Kind.MOVEMENT).points!! < 0)
        assertNull(s.part(Kind.HEART).points)
    }

    @Test
    fun sleepInTheEveningIsItsOwnPart() {
        val start = day.atTime(21, 0)
        val end = day.plusDays(1).atTime(6, 0)
        // Asleep from 21:00 to 22:30, then awake for 30 minutes.
        val next = Energy.Night(day.plusDays(1), start, end, listOf(start to day.atTime(22, 30), day.atTime(23, 0) to end))
        val e = energy(next = next)
        check(e)
        val s = e.split(22, 45)!!
        assertEquals(90, s.asleepMin)
        assertEquals(14 * 60 + 15, s.awakeMin)
        assertTrue(s.part(Kind.ASLEEP).points!! > 0)
        assertTrue(s.part(Kind.AWAKE).points!! < 0)
    }

    @Test
    fun withoutANightOrBeforeTheWakeUpThereIsNoSplit() {
        assertNull(energyShown(energy(nights = 0), day, day.atTime(12, 0)))
        val e = energy()
        assertNull(e.split(6, 59))
        assertNotNull(e.split(7))
    }

    /** The rounding: the sum is exact, each number is less than 1 away, and a zero stays 0. */
    @Test
    fun wholePointsAddUp() {
        val rnd = Random(3)
        repeat(20_000) {
            val start = rnd.nextDouble(-60.0, 100.0)
            val parts = List(4) { if (rnd.nextInt(4) == 0) 0.0 else -rnd.nextDouble(0.0, 40.0) }
            val total = Scores.roundHalfUp(start + parts.sum()) - Scores.roundHalfUp(start)
            val got = EnergySplit.whole(parts, total)
            assertEquals(total, got.sum())
            for ((x, n) in parts.zip(got)) assertTrue("$x $n", abs(x - n) < 1 && (x != 0.0 || n == 0))
        }
    }
}
