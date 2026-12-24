package nl.neverhealth.loop

import nl.neverhealth.loop.EnergySplit.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.random.Random

/** The split of the battery adds up to the value of [Energy] for each minute, exact and in whole points. */
class EnergySplitTest {
    @get:Rule
    val tmp = TemporaryFolder()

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

    /** The part with the largest remainder gets the point, not the first or the smallest one. */
    @Test
    fun theNearestPartGetsThePoint() {
        // The floors are -2, -3 and -4: two points remain.
        assertEquals(listOf(-1, -3, -3), EnergySplit.whole(listOf(-1.2, -2.9, -3.4), -7))
        assertEquals(listOf(-2, -2, -3), EnergySplit.whole(listOf(-1.9, -2.2, -3.4), -7))
        assertEquals(listOf(-2, 0, -4), EnergySplit.whole(listOf(-1.6, 0.0, -4.4), -6))
        // The start and the end get their rounding first, then the parts share the difference: 77.4 - 53.0 - 10.8 = 13.6.
        assertEquals(listOf(-53, -10), EnergySplit.whole(listOf(-53.0, -10.8), Scores.roundHalfUp(13.6) - Scores.roundHalfUp(77.4)))
    }

    /** A past day ends before the sleep of the next night: the number, the split, the graph and the lowest value. */
    @Test
    fun aPastDayEndsAtBedtime() {
        val bed = day.atTime(21, 30)
        val end = day.plusDays(1).atTime(6, 0)
        val next = Energy.Night(day.plusDays(1), bed, end, listOf(bed to day.atTime(23, 15), day.atTime(23, 40) to end))
        val e = energy(next = next)
        val s = energyShown(e, day, null)!!
        assertEquals(day.atTime(21, 29), s.point.ts)
        val split = EnergySplit.of(e, s.point, 190.0, vo2)!!
        assertEquals(0, split.asleepMin)
        assertEquals(s.value, split.shown)
        assertEquals(s.point, s.curve.last())
        assertEquals(s.value, s.low)
        // The wake period from 23:15 is after the end of the day.
        assertTrue(s.value < Scores.roundHalfUp(e.curve.first { it.ts == day.atTime(23, 39) }.energy))
        // Today shows this minute, also in the next night.
        assertEquals(day.atTime(23, 20), energyShown(e, day, day.atTime(23, 20))!!.point.ts)
        // Without a next night before midnight, the day ends at the end of the curve.
        assertEquals(day.atTime(23, 59), energyShown(energy(), day, null)!!.point.ts)
    }

    /**
     * Random past days: naps, short wake moments, long wake periods, a sleep after midnight, and nights from the
     * activity classes. The shown values agree, and the shown lowest value is compared with `energy_low` of the row.
     */
    @Test
    fun theShownLowestAgainstTheStoredOne() {
        val rnd = Random(9)
        val differences = sortedMapOf<String, MutableList<Int>>()
        val kinds = listOf("no wake moments", "short wake moments", "awake again soon after the sleep onset", "after midnight")
        val next = day.plusDays(1)
        repeat(2_000) { n ->
            val kind = kinds[n % kinds.size]
            val bed = if (kind == "after midnight") next.atStartOfDay().plusMinutes(rnd.nextLong(0, 90)) else day.atTime(20, 0).plusMinutes(rnd.nextLong(0, 200))
            val asleep = mutableListOf<Interval>()
            var t = bed
            val stop = next.atTime(8, 0)
            if (kind == "awake again soon after the sleep onset") {
                asleep.add(t to t.plusMinutes(rnd.nextLong(3, 40)))
                t = asleep.last().second.plusMinutes(rnd.nextLong(20, 150))
            }
            while (t.isBefore(stop)) {
                val e = if (kind == "no wake moments") stop else minOf(stop, t.plusMinutes(rnd.nextLong(20, 120)))
                asleep.add(t to e)
                t = e.plusSeconds(30L * rnd.nextInt(1, 10))
            }
            // A third of the nights has no sleep record: the night comes from the activity classes. Each day has a nap.
            val record = n % 3 != 0
            val nap = day.atTime(14, 0) to day.atTime(14, 0).plusMinutes(rnd.nextLong(15, 90))
            val spans = (listOf(nap) + if (record) emptyList() else asleep).map { Span(it.first, it.second, Activity.SLEEP) }
            val last = day.atTime(7, 0)
            val nights = mapOf(day to Energy.Night(day, last.minusHours(7), last, listOf(last.minusHours(7) to last))) +
                if (record) mapOf(next to Energy.Night(next, bed, stop, asleep)) else emptyMap()
            val run = rnd.nextInt(8, 23)
            val times = (0 until 1440).map { day.atStartOfDay().plusMinutes(it.toLong()) }
            val inp = Energy.Inputs(
                recorded = { nights[it] },
                activityOf = { d -> spans.filter { it.start.toLocalDate() == d } },
                samplesOf = { d -> if (d == day) times.map { HrPoint(it, 65f) } else emptyList() },
                trainingsOf = { emptyList() },
                metOf = { d -> if (d == day) times.map { MetSample(it, if (it.hour == run) 6.0 else 1.2) } else emptyList() },
            )
            // As ScoreRows and as the screen of a past day: both end at the last sample of the date.
            val e = Energy.day(day, inp, 190.0, restHr = 60.0, raisedLimit = 90.0, vo2max = vo2)
            val s = energyShown(e, day, null)!!
            val split = EnergySplit.of(e, s.point, 190.0, vo2)!!
            assertEquals("$n $kind number and split", s.value, split.shown)
            assertEquals("$n $kind graph and number", s.value, Scores.roundHalfUp(s.curve.last().energy))
            assertEquals("$n $kind", 0, split.asleepMin)
            assertTrue("$n $kind graph awake", s.curve.all { it.awake })
            val stored = e.energyLow!!
            val shown = s.low!!
            assertTrue("$n $kind $stored $shown", stored <= shown)
            // The difference is at most what the later awake minutes and their effort use, and the rounding.
            val later = e.curve.filter { it.ts.isAfter(s.point.ts) }
            val most = if (later.isEmpty()) 0.0 else (later.count { it.awake } * 100 * 0.5 / Energy.RC + later.last().load - s.point.load) / 30 * 100
            assertTrue("$n $kind $stored $shown $most", shown - stored <= most + 1)
            if (kind == "no wake moments" || kind == "after midnight") assertEquals("$n $kind", stored, shown)
            // Without an effort after the end of the day, only the time awake makes the difference.
            val effort = later.isNotEmpty() && later.last().load > s.point.load
            if (kind == "short wake moments" && !effort) assertTrue("$n $stored $shown", shown - stored <= 1)
            differences.getOrPut(kind + if (effort) ", effort after it" else "") { mutableListOf() }.add(shown - stored)
        }
        for ((kind, d) in differences) println("Lowest, $kind: ${d.count { it > 0 }} of ${d.size} days differ, at most ${d.max()} points; ${d.groupingBy { it }.eachCount().toSortedMap()}")
        assertTrue(differences.getValue("awake again soon after the sleep onset").any { it > 1 })
    }

    /** The last heart rate sample is in the night, after a wake moment: the band was off when the user woke up. */
    @Test
    fun aPastDayWithoutDataAfterTheWakeUpHasNoValue() {
        val end = day.atTime(7, 0)
        val from = end.minusHours(8)
        val night = Energy.Night(day, from, end, listOf(from to day.atTime(3, 0), day.atTime(3, 20) to end))
        // The curve starts at the end of the first night, thus the wake moment needs a night before it.
        val before = Energy.Night(day.minusDays(1), from.minusDays(1), end.minusDays(1), listOf(from.minusDays(1) to end.minusDays(1)))
        fun shown(last: LocalDateTime): Pair<Energy.Result, EnergyShown?> {
            val inp = Energy.Inputs(recorded = { mapOf(day to night, day.minusDays(1) to before)[it] }, activityOf = { emptyList() },
                samplesOf = { d -> if (d == day) generateSequence(day.atStartOfDay()) { it.plusMinutes(1) }.takeWhile { !it.isAfter(last) }.map { HrPoint(it, 65f) }.toList() else emptyList() },
                trainingsOf = { emptyList() }, metOf = { emptyList() })
            val e = Energy.day(day, inp, 190.0, restHr = 60.0, raisedLimit = 90.0, vo2max = vo2)
            return e to energyShown(e, day, null)
        }
        for (last in listOf(day.atTime(3, 10), day.atTime(5, 0), day.atTime(6, 59))) {
            val (e, s) = shown(last)
            assertTrue("$last", e.curve.any { it.awake }) // the wake moment that the screen showed before
            assertNull("$last", s)
            assertNull("$last", e.energy)
            assertNull("$last", e.energyLow)
        }
        // From the minute of the wake-up, there is a value and a split.
        val (e, s) = shown(end)
        assertEquals(end, s!!.point.ts)
        assertEquals(e.energy, s.value)
        assertNotNull(EnergySplit.of(e, s.point, 190.0, vo2))
    }

    @Test
    fun longWakeMoments() {
        val t = day.atTime(0, 0)
        fun night(vararg gaps: Long): Energy.Night {
            val spans = mutableListOf<Interval>()
            var at = t
            for (g in gaps) { spans.add(at to at.plusMinutes(30)); at = at.plusMinutes(30).plusSeconds(g) }
            spans.add(at to at.plusMinutes(30))
            return Energy.Night(day, t, at.plusMinutes(30), spans)
        }
        assertEquals(0, longWakes(night()))
        assertEquals(0, longWakes(night(0, 30, 60)))
        assertEquals(2, longWakes(night(61, 60, 600)))
        // The same moments stop the charge in Energy: 5 minutes for the sleep onset, and 5 after each long moment.
        val n = night(90, 60, 600)
        val points = Energy.curve(t.minusHours(8), listOf(n), n.end.minusMinutes(1))
        val stopped = points.zipWithNext().count { (a, b) -> !b.awake && b.reservoir == a.reservoir }
        assertEquals(5 * (1 + longWakes(n)), stopped)
    }

    private val row = ScoreRow("$day", hrMax = 190.0, restDayHr = 60.0, hrRaisedLimit = 78.0)

    private fun detail(night: Energy.Night, first: Boolean) = Detail(day, row, emptyList(), null, emptyList(), emptyList(), null, emptyList(), emptyList(),
        emptyList(), null, null, Energy.Result(night = night), vo2, first)

    @Test
    fun theFactsOfTheNight() {
        val from = day.atTime(0, 0)
        val to = day.atTime(6, 0)
        val asleep = listOf(from to day.atTime(2, 0), day.atTime(2, 10) to to)
        fun facts(settle: LocalDateTime?) = startFacts(detail(Energy.Night(day, from, to, asleep, settle), first = false))!!.toMap()
        assertEquals("5:50", facts(null)["Asleep"])
        assertEquals("1 time for over 1 minute. The charge then waits 5 minutes", facts(null)["Awake in the night"])
        assertNull(facts(null)["Heart rate calm"])
        assertEquals("At 01:15. Half charge speed until then", facts(day.atTime(1, 15))["Heart rate calm"])
        // The settle point at the end of the night: the heart rate did not settle.
        assertEquals("It did not settle in the night. Half charge speed all night", facts(to)["Heart rate calm"])
        // The first night of a run has no facts: the battery starts full.
        assertNull(startFacts(detail(Energy.Night(day, from, to, asleep), first = true)))
    }

    /** The first night of a run, from the local copy. */
    @Test
    fun theFirstNightStartsFull() {
        fun load(before: Boolean): Detail {
            val store = LocalStore(tmp.newFolder())
            store.energyDay(EnergyDay.BAD_NIGHT, day, day.atTime(20, 0))
            if (!before) for (kind in listOf("ble_sleep", "ble_activity_samples")) java.io.File(store.dir, "$kind/${day.minusDays(1)}.json").delete()
            return Detail.load(store, ScoreStore(tmp.newFolder()), day, null, day)
        }
        load(before = true).let { assertTrue(!it.firstNight); assertNotNull(startFacts(it)) }
        load(before = false).let { assertTrue(it.firstNight); assertNull(startFacts(it)) }
    }

    /** An effort needs the raised limit and 24% of the reserve. */
    @Test
    fun theHeartRateFromWhichAnEffortCounts() {
        assertEquals(60 + 0.24 * 130, heartFrom(row)!!, 1e-9)
        assertEquals(98.0, heartFrom(row.copy(hrRaisedLimit = 98.0))!!, 1e-9)
        assertNull(heartFrom(row.copy(restDayHr = null)))
        // Below it, the heart rate uses nothing; above it, it does. The test limit is 90 bpm.
        assertEquals(0.0, energy(bpm = { 91f }).split(12)!!.part(Kind.HEART).exact!!, 1e-9)
        assertTrue(energy(bpm = { 92f }).split(12)!!.part(Kind.HEART).exact!! < -1)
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
