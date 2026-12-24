package nl.neverhealth.loop

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor

/** A period from start to end. */
typealias Interval = Pair<LocalDateTime, LocalDateTime>

/**
 * Energy: the SAFTE sleep reservoir less the physical load of the day (docs/scores.md, "Energy"). Same rules,
 * names and order of operations as energy.py on the laptop. Both run the cases in tests/fixtures/scores/energy/.
 */
object Energy {
    // SAFTE (Hursh et al. 2004)
    const val RC = 2880.0
    private const val K = 0.5
    private const val F = 0.0026564
    private const val A_S = 0.55
    private const val SI_MAX = 4.4
    /** Asleep minutes without recovery after the sleep onset and after a long wake period. */
    private const val DELAY_MIN = 5
    /** Provisional: a wake period up to this length does not start the delay again (method version 7). */
    private const val SHORT_WAKE_S = 60.0
    private const val P = 18.0
    private const val P2 = 3.0
    private const val BETA = 0.5
    private const val A1 = 7.0
    private const val A2 = 5.0
    private const val I_MAX = 5.0
    private const val I_RATE = 0.04
    const val I_MIN = 120L
    const val RUN_NIGHTS = 7

    // Method version 3 (docs/scores.md, "The fill factor q" and "The battery scale")
    /** Provisional: the fill factor q = 1 + K_FILL × min(0, R). */
    const val K_FILL = 1.0 / 6
    /** 0% on the battery scale: R% − D × L = 70. */
    const val E_EMPTY = 70.0

    // Load (method version 4)
    /** The longest duration of one MET sample. */
    private const val MET_GAP_S = 60.0
    /** Load 100: PAL 2.4 = 1 + 33.6 / 24 (FAO/WHO/UNU 2004). */
    const val LOAD_FULL_MET_H = 33.6

    // The settle time of the night heart rate (method version 5, docs/scores.md, "The settle time")
    /** The trailing window of the median, and the earliest settle point. */
    private const val SETTLE_WINDOW_MIN = 30L
    /** Provisional: bpm above the settled level. */
    const val SETTLE_MARGIN = 3.0
    private const val SETTLE_MIN_SAMPLES = 12
    /** Samples from the midpoint of the night. */
    private const val SETTLE_MIN_LATE = 6
    /** Provisional: the fill before the settle point is 0.5 × q. */
    const val PRE_SETTLE_FILL = 0.5

    // Physical load (Wu and Wang 2002)
    private const val MAWT_A = 26.12
    private const val MAWT_B = 4.81
    const val X_MIN = 0.24
    /** Provisional: points for one full acceptable workload (L = 1). */
    const val D = 10.0
    private const val MAX_GAP_S = 600.0

    // Nights from the activity classes
    private const val SPAN_MIN = 10L
    private const val JOIN_MIN = 30L
    private const val NIGHT_MIN = 180L

    // Daytime resting heart rate and raised heart rate at rest
    const val WINDOW_DAYS = 28L
    private const val REST_MIN_SAMPLES = 100
    private const val SLOT_MIN = 5
    private const val RAISED_SPREAD_FLOOR = 3.0

    /**
     * A night by the date of the wake-up. [asleep]: the stages that are not "wake". [settle]: the settle point of
     * the night heart rate (method version 5). Inputs.night sets it.
     */
    data class Night(
        val date: LocalDate,
        val start: LocalDateTime,
        val end: LocalDateTime,
        val asleep: List<Interval>,
        val settle: LocalDateTime? = null,
    ) {
        /** The settle time T in minutes. */
        val settleMin: Double? get() = settle?.let { seconds(start, it) / 60 }
    }

    /** The settle point of a night (docs/scores.md, "The settle time"). [samples]: sorted by time. */
    fun settlePoint(start: LocalDateTime, end: LocalDateTime, samples: List<HrPoint>): LocalDateTime? {
        val s = samples.filter { !it.ts.isBefore(start) && !it.ts.isAfter(end) }
        val mid = start.plus(Duration.between(start, end).dividedBy(2))
        val late = s.filter { !it.ts.isBefore(mid) }.map { it.bpm.toDouble() }
        if (s.size < SETTLE_MIN_SAMPLES || late.size < SETTLE_MIN_LATE) return null
        val level = median(late)
        var lo = 0
        for (i in s.indices) {
            val t = s[i].ts
            while (!s[lo].ts.isAfter(t.minusMinutes(SETTLE_WINDOW_MIN))) lo++
            if (t.isBefore(start.plusMinutes(SETTLE_WINDOW_MIN))) continue
            if (median(s.subList(lo, i + 1).map { it.bpm.toDouble() }) <= level + SETTLE_MARGIN) return t
        }
        return end
    }

    /** The Energy of one minute and its parts. [load] is D × L. [energy] is the battery. */
    class Point(
        val ts: LocalDateTime,
        var energy: Double,
        val reservoir: Double,
        val bodyClock: Double,
        val waking: Double,
        var load: Double,
        val awake: Boolean,
    )

    /** The battery: v = R% − D × L. 70 is 0%, 100 is 100%. */
    fun battery(v: Double): Double = clamp((v - E_EMPTY) / (100 - E_EMPTY) * 100, 0.0, 100.0)

    /** One MET sample of Load: its duration in seconds, the MET of the band and the effort e. */
    class Effort(val ts: LocalDateTime, val dt: Double, val met: Double, val e: Double)

    /** The effort of each MET sample of the date (docs/scores.md, "Load", steps 1 to 5). */
    fun efforts(d: LocalDate, inp: Inputs, hrMax: Double?, rest: Double?, limit: Double?, vo2max: Double?): List<Effort> {
        val mets = inp.met(d)
        val hrs = inp.samples(d)
        val useHr = rest != null && limit != null && vo2max != null && hrMax != null && hrMax > rest
        val out = ArrayList<Effort>(mets.size)
        var j = -1 // the last heart rate sample at or before the MET sample
        for (i in mets.indices) {
            val ts = mets[i].ts
            val m = mets[i].met
            val dt = if (i + 1 < mets.size) minOf(seconds(ts, mets[i + 1].ts), MET_GAP_S) else 0.0
            var e = m
            if (useHr) {
                while (j + 1 < hrs.size && !hrs[j + 1].ts.isAfter(ts)) j++
                if (j >= 0 && seconds(hrs[j].ts, ts) <= MAX_GAP_S && hrs[j].bpm.toDouble() > limit!!) {
                    val x = clamp((hrs[j].bpm.toDouble() - rest!!) / (hrMax!! - rest), 0.0, 1.0)
                    e = maxOf(m, 1 + x * (vo2max!! / 3.5 - 1))
                }
            }
            out.add(Effort(ts, dt, m, e))
        }
        return out
    }

    /** Load, A and H of the date (docs/scores.md, "Load", steps 6 to 9). Null without MET samples. */
    class DayLoad(val load: Int, val activeMetH: Double, val hrMetH: Double)

    fun dayLoad(eff: List<Effort>): DayLoad? {
        if (eff.isEmpty()) return null
        var a = 0.0
        var h = 0.0
        for (f in eff) {
            a += maxOf(0.0, f.e - 1) * f.dt
            h += (maxOf(0.0, f.e - 1) - maxOf(0.0, f.met - 1)) * f.dt
        }
        a /= 3600
        h /= 3600
        return DayLoad(roundHalfUp(100 * a / LOAD_FULL_MET_H).coerceIn(0, 100), a, h)
    }

    /** q of a night from its Readiness value R. Without R, SAFTE does not change. */
    fun fillFactor(r: Double?): Double = if (r == null) 1.0 else clamp(1 + K_FILL * minOf(0.0, r), 0.0, 1.0)

    class Result(
        val energy: Int? = null,
        val energyLow: Int? = null,
        val physicalLoad: Double? = null,
        val raisedHrMin: Double? = null,
        val restDayHr: Double? = null,
        val hrRaisedLimit: Double? = null,
        val load: DayLoad? = null,
        val efforts: List<Effort> = emptyList(),
        val curve: List<Point> = emptyList(),
        /** The night of the date: the sleep record, or the night from the activity classes. */
        val night: Night? = null,
    )

    private fun roundHalfUp(x: Double): Int = floor(x + 0.5).toInt()

    private fun clamp(x: Double, lo: Double, hi: Double) = maxOf(lo, minOf(hi, x))

    private fun median(xs: List<Double>): Double {
        val s = xs.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }

    private fun seconds(a: LocalDateTime, b: LocalDateTime): Double = Duration.between(a, b).toNanos() / 1e9

    fun bodyClock(t: LocalDateTime): Double {
        val h = t.hour + t.minute / 60.0
        return cos(2 * PI * (h - P) / 24) + BETA * cos(4 * PI * (h - P - P2) / 24)
    }

    /** Maximum acceptable work time in hours at the heart rate reserve fraction [x]. */
    fun mawt(x: Double): Double = MAWT_A * exp(-MAWT_B * x)

    /**
     * The night to [d] from the SLEEP spans, for a date without a sleep record. [activity]: spans sorted by
     * start that touch the period from 18:00 on the day before to 14:00 (more spans are not a problem).
     */
    fun nightFromActivity(d: LocalDate, activity: List<Span<Activity>>): Night? {
        val lo = d.atStartOfDay().minusHours(6)
        val hi = d.atStartOfDay().plusHours(14)
        val periods = mutableListOf<MutableList<Interval>>()
        for (span in activity) {
            if (span.value != Activity.SLEEP || !span.end.isAfter(lo) || !span.start.isBefore(hi)) continue
            val s = maxOf(span.start, lo)
            val e = minOf(span.end, hi)
            if (seconds(s, e) < SPAN_MIN * 60) continue
            val last = periods.lastOrNull()
            if (last != null && seconds(last.last().second, s) <= JOIN_MIN * 60) last.add(s to e) else periods.add(mutableListOf(s to e))
        }
        var best: List<Interval>? = null
        var bestS = 0.0
        for (p in periods) {
            var asleep = 0.0
            for ((s, e) in p) asleep += seconds(s, e)
            if (asleep > bestS) {
                best = p
                bestS = asleep
            }
        }
        if (best == null || bestS < NIGHT_MIN * 60) return null
        return Night(d, best.first().first, best.last().second, best.toList())
    }

    /**
     * The data for Energy, by date. Each date is calculated one time. [activityOf]: the activity spans of the
     * record of a date. [samplesOf]: the heart rate samples of Load on a date (training samples during a
     * training, 24/7 samples at the other times). [trainingsOf]: the trainings that touch a date.
     */
    class Inputs(
        private val recorded: (LocalDate) -> Night?,
        private val activityOf: (LocalDate) -> List<Span<Activity>>,
        private val samplesOf: (LocalDate) -> List<HrPoint>,
        private val trainingsOf: (LocalDate) -> List<Interval>,
        /** The Readiness value R of the night of a date, for the fill factor (method version 3). */
        private val readinessOf: (LocalDate) -> Double? = { null },
        /** The MET samples of a date, sorted by time and then by value (method version 4). */
        private val metOf: (LocalDate) -> List<MetSample> = { emptyList() },
    ) {
        private val mets = HashMap<LocalDate, List<MetSample>>()

        fun met(x: LocalDate): List<MetSample> = mets.getOrPut(x) { metOf(x) }

        private val readiness = HashMap<LocalDate, Double?>()

        fun readinessR(x: LocalDate): Double? = readiness.getOrPut(x) { readinessOf(x) }

        private val nights = HashMap<LocalDate, Night?>()
        private val activity = HashMap<LocalDate, List<Span<Activity>>>()
        private val samples = HashMap<LocalDate, List<HrPoint>>()
        private val trainings = HashMap<LocalDate, List<Interval>>()
        private val rest = HashMap<LocalDate, List<HrPoint>>()

        private fun activity(x: LocalDate) = activity.getOrPut(x) { activityOf(x).sortedBy { it.start } }

        fun night(x: LocalDate): Night? = nights.getOrPut(x) {
            val n = recorded(x) ?: nightFromActivity(x, (activity(x.minusDays(1)) + activity(x)).sortedBy { it.start })
            n?.copy(settle = settlePoint(n.start, n.end, samples(x.minusDays(1)) + samples(x)))
        }

        fun samples(x: LocalDate): List<HrPoint> = samples.getOrPut(x) { samplesOf(x) }

        /** The class of the span with the latest start at or before [t], when [t] is before its end. */
        fun activityClass(t: LocalDateTime): Activity? {
            val d = t.toLocalDate()
            val span = (activity(d.minusDays(1)) + activity(d)).lastOrNull { !it.start.isAfter(t) } ?: return null
            return span.value.takeIf { t.isBefore(span.end) }
        }

        /** Awake (outside each night), in class SEDENTARY and outside a training. */
        fun isRest(ts: LocalDateTime): Boolean {
            val d = ts.toLocalDate()
            for (n in listOf(night(d), night(d.plusDays(1)))) {
                if (n != null && !ts.isBefore(n.start) && ts.isBefore(n.end)) return false
            }
            if (trainings.getOrPut(d) { trainingsOf(d) }.any { !ts.isBefore(it.first) && ts.isBefore(it.second) }) return false
            return activityClass(ts) == Activity.SEDENTARY
        }

        fun rest(x: LocalDate): List<HrPoint> = rest.getOrPut(x) { samples(x).filter { isRest(it.ts) } }
    }

    /** The first sample of each 5-minute slot of the clock. */
    fun onePerSlot(samples: List<HrPoint>): List<Double> {
        val seen = HashSet<LocalDateTime>()
        val out = mutableListOf<Double>()
        for (s in samples) {
            val slot = s.ts.withMinute(s.ts.minute - s.ts.minute % SLOT_MIN).withSecond(0).withNano(0)
            if (seen.add(slot)) out.add(s.bpm.toDouble())
        }
        return out
    }

    /** The daytime resting heart rate, and the heart rates of all samples that it used. */
    fun restDay(d: LocalDate, inp: Inputs): Pair<Double, List<Double>>? {
        val days = (WINDOW_DAYS downTo 1).map { d.minusDays(it) }
        for (window in listOf(days, days + d)) {
            val used = window.flatMap { inp.rest(it) }
            val thin = onePerSlot(used)
            if (thin.size >= REST_MIN_SAMPLES) return median(thin) to used.map { it.bpm.toDouble() }
        }
        return null
    }

    /** The Δt of each sample in seconds: the time to the next sample, at most 10 minutes. The last: 0. */
    fun durations(samples: List<HrPoint>): List<Double> =
        samples.indices.map { i -> if (i + 1 < samples.size) minOf(seconds(samples[i].ts, samples[i + 1].ts), MAX_GAP_S) else 0.0 }

    /**
     * L at a time t: the full Δt of each sample before t, but only the part before t of the last sample. The sums
     * run in the order of the samples, as in energy.py.
     */
    class Load(eff: List<Effort>, vo2max: Double) {
        private val ts = eff.map { it.ts }
        private val dts = eff.map { it.dt }
        private val mawt: List<Double?> = eff.map {
            val x = clamp((it.e - 1) / (vo2max / 3.5 - 1), 0.0, 1.0)
            if (x >= X_MIN) mawt(x) else null
        }
        private val full = DoubleArray(eff.size + 1).also { f ->
            for (i in eff.indices) f[i + 1] = f[i] + (mawt[i]?.let { dts[i] / 3600 / it } ?: 0.0)
        }

        fun at(t: LocalDateTime): Double {
            // The samples before t: 0 until j.
            var j = ts.binarySearch(t).let { if (it < 0) -it - 1 else it }
            while (j > 0 && ts[j - 1] == t) j--
            if (j == 0) return 0.0
            val m = mawt[j - 1] ?: return full[j - 1]
            val part = minOf(dts[j - 1], seconds(ts[j - 1], t))
            return full[j - 1] + part / 3600 / m
        }
    }

    /** The first night of the run of nights without a missing date that ends at [d], at most 7 nights. */
    fun firstNight(d: LocalDate, inp: Inputs): Night? {
        if (inp.night(d) == null) return null
        var k = 0L
        while (k + 1 < RUN_NIGHTS && inp.night(d.minusDays(k + 1)) != null) k++
        return inp.night(d.minusDays(k))
    }

    /**
     * Energy of the date [d]. [hrMax]: the max of Load. [until]: the end of the curve, for the screen. Without
     * it, the curve ends at the last sample of the date. [restHr]: a known daytime resting heart rate, for the
     * screen. Then the raised heart rate is not calculated.
     */
    fun day(
        d: LocalDate,
        inp: Inputs,
        hrMax: Double?,
        until: LocalDateTime? = null,
        restHr: Double? = null,
        raisedLimit: Double? = null,
        vo2max: Double? = null,
    ): Result {
        val night = inp.night(d)
        val day = inp.samples(d)
        val lastSample = day.lastOrNull()?.ts
        val loadFrom = night?.end ?: d.atStartOfDay()

        var rest = restHr
        var limit = raisedLimit
        var raisedMin: Double? = null
        if (rest == null) {
            restDay(d, inp)?.let { (hr, used) ->
                rest = hr
                val med = median(used)
                val spread = maxOf(1.4826 * median(used.map { kotlin.math.abs(it - med) }), RAISED_SPREAD_FLOOR)
                val high = med + 2 * spread
                limit = high
                val loadSamples = day.filter { !it.ts.isBefore(loadFrom) }
                val dts = durations(loadSamples)
                var raised = 0.0
                for (i in loadSamples.indices) {
                    if (loadSamples[i].bpm.toDouble() > high && inp.isRest(loadSamples[i].ts)) raised += dts[i]
                }
                raisedMin = raised / 60
            }
        }
        val restHrUsed = rest
        val limitUsed = if (restHrUsed != null) limit else null
        val eff = efforts(d, inp, hrMax, restHrUsed, limitUsed, vo2max)
        val dayLoad = dayLoad(eff)
        val load = if (vo2max != null && vo2max > 3.5 && eff.isNotEmpty()) Load(eff.filter { !it.ts.isBefore(loadFrom) }, vo2max) else null
        val physicalLoad = if (load != null && lastSample != null) load.at(lastSample) else null

        val first = firstNight(d, inp)
        val end = until ?: lastSample
        if (first == null || end == null) {
            return Result(physicalLoad = physicalLoad, raisedHrMin = raisedMin, restDayHr = restHrUsed, hrRaisedLimit = limitUsed,
                load = dayLoad, efforts = eff, night = night)
        }
        val nights = (0..java.time.temporal.ChronoUnit.DAYS.between(first.date, d) + 1).mapNotNull { inp.night(first.date.plusDays(it)) }
        val points = mutableListOf<Point>()
        val fill = nights.associate { it.date to fillFactor(inp.readinessR(it.date)) }
        for (p in curve(first.end, nights, end, fill)) {
            if (p.ts.toLocalDate() != d) continue
            if (load != null && !p.ts.isBefore(loadFrom)) p.load = D * load.at(p.ts)
            // Method version 4: no body clock and no inertia in the battery.
            p.energy = battery(p.reservoir - p.load)
            points.add(p)
        }

        var energy: Int? = null
        var low: Int? = null
        if (lastSample != null && night != null) {
            val target = night.end // the charge of the night
            val at = points.firstOrNull { !it.ts.isBefore(target) }
            if (at != null && !target.isAfter(lastSample)) energy = roundHalfUp(at.energy)
            low = points.filter { it.awake && !it.ts.isBefore(loadFrom) && !it.ts.isAfter(lastSample) }
                .minOfOrNull { it.energy }?.let(::roundHalfUp)
        }
        return Result(energy, low, physicalLoad, raisedMin, restHrUsed, limitUsed, dayLoad, eff, points, night)
    }

    /** The minutes whose start is in a stage that is not "wake", with the date of their night. */
    fun asleepMinutes(nights: List<Night>): Map<LocalDateTime, LocalDate> {
        val out = HashMap<LocalDateTime, LocalDate>()
        for (n in nights) {
            for ((s, e) in n.asleep) {
                var m = s.withSecond(0).withNano(0)
                if (m.isBefore(s)) m = m.plusMinutes(1)
                while (m.isBefore(e)) {
                    out[m] = n.date
                    m = m.plusMinutes(1)
                }
            }
        }
        return out
    }

    /**
     * The minutes that start in a short wake period (docs/scores.md, "Short wake periods"): a time of 60 s or less
     * between two stages of sleep.
     */
    fun shortWakeMinutes(nights: List<Night>): Set<LocalDateTime> {
        val out = HashSet<LocalDateTime>()
        var end: LocalDateTime? = null // the end of the sleep up to now
        for ((s, e) in nights.flatMap { it.asleep }.sortedBy { it.first }) {
            val last = end
            if (last != null && s.isAfter(last) && seconds(last, s) <= SHORT_WAKE_S) {
                var m = last.withSecond(0).withNano(0)
                if (m.isBefore(last)) m = m.plusMinutes(1)
                if (m.isBefore(s)) out.add(m)
            }
            end = if (last == null) e else maxOf(last, e)
        }
        return out
    }

    /**
     * The SAFTE values of each minute from [start] to [end]. At [start] the reservoir is full. [fill]: the fill
     * factor q of each night, by date. A night that is not in it has q = 1. Before the settle point of a night, the
     * fill is PRE_SETTLE_FILL × q (method version 5). A short wake period does not start the delay again (method
     * version 7).
     */
    fun curve(start: LocalDateTime, nights: List<Night>, end: LocalDateTime, fill: Map<LocalDate, Double> = emptyMap()): List<Point> {
        val asleep = asleepMinutes(nights)
        val settles = nights.associate { it.date to it.settle }
        val short = shortWakeMinutes(nights)
        var r = RC
        var bout = 0 // asleep minutes since the sleep onset or the last long wake period
        var siEnd = 0.0 // the SI of the last asleep minute
        var since: Int? = null // awake minutes since the last asleep minute
        val out = mutableListOf<Point>()
        var m = start.withSecond(0).withNano(0)
        if (m.isBefore(start)) m = m.plusMinutes(1)
        while (!m.isAfter(end)) {
            val c = bodyClock(m)
            var waking = 0.0
            val nightOf = asleep[m]
            val sleeping = nightOf != null
            if (nightOf != null) {
                bout += 1
                val si = clamp(-A_S * c + F * (RC - r), 0.0, SI_MAX)
                if (bout > DELAY_MIN) {
                    var q = fill[nightOf] ?: 1.0
                    val settle = settles[nightOf]
                    if (settle != null && m.isBefore(settle)) q = q * PRE_SETTLE_FILL
                    r = minOf(RC, r + q * si)
                }
                siEnd = si
                since = 0
            } else {
                if (m !in short) bout = 0
                r = maxOf(0.0, r - K)
                val t = since
                if (t != null) {
                    if (t <= I_MIN && siEnd > 0) waking = -I_MAX * exp(-I_RATE * t / siEnd)
                    since = t + 1
                }
            }
            out.add(Point(m, 0.0, 100 * r / RC, c * (A1 + A2 * (RC - r) / RC), waking, 0.0, !sleeping))
            m = m.plusMinutes(1)
        }
        return out
    }

    // ── The phone's data ────────────────────────────────────────────────────

    /**
     * Inputs from the local band copy, with the same rules as scores.compute on the laptop. [readiness]: the
     * Readiness value R of a night.
     */
    fun inputs(store: LocalStore, readiness: (LocalDate) -> Double? = readinessOf(store)): Inputs = Inputs(
        recorded = { x ->
            Days.night(store, x, withHr = false)?.let { n ->
                Night(n.date, n.start, n.end, n.stages.filter { it.value != Stage.WAKE }.map { it.start to it.end })
            }
        },
        activityOf = { x -> Days.activity(store, x) },
        samplesOf = { x ->
            Scores.daySamples(Days.hr247(store, x), ScoreRows.trainings(store, x)).filter { it.ts.toLocalDate() == x }
        },
        trainingsOf = { x -> ScoreRows.trainings(store, x).map { it.start to it.end } },
        readinessOf = readiness,
        metOf = { x -> Days.met(store, x) },
    )

    /**
     * The Readiness value R of each night from the local copy, with the rule of ScoreRows: a night needs a sleep
     * record. The nights are read one time for all dates.
     */
    private fun readinessOf(store: LocalStore): (LocalDate) -> Double? {
        val ins = HashMap<LocalDate, Scores.NightIn?>()
        fun nightIn(x: LocalDate) = ins.getOrPut(x) { Days.night(store, x, withHr = false)?.let(Scores::nightIn) }
        return { x ->
            nightIn(x)?.let { n ->
                val hist = (1..Scores.WINDOW_DAYS).mapNotNull { nightIn(x.minusDays(it)) }
                Scores.readiness(n, hist).r
            }
        }
    }
}
