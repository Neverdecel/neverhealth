package nl.neverhealth.loop

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln

/**
 * Own scores: Sleep, Readiness and Load (method version 7). The method is in docs/scores.md.
 *
 * A line-by-line copy of src/neverhealth/scores.py on the laptop. Both implementations run the synthetic test
 * cases in tests/fixtures/scores/. Keep this file free of Android and Polar SDK classes.
 */
object Scores {
    const val METHOD_VERSION = 7
    const val WINDOW_DAYS = 28L
    const val MIN_DAYS = 14
    private const val RANGE_SPREADS = 2.0
    private const val Z_LIMIT = 3.0
    private const val SCORE_SPREAD_FLOOR = 2.0

    /** Half up (64.5 -> 65), as round_half_up in scores.py. */
    fun roundHalfUp(x: Double): Int = floor(x + 0.5).toInt()

    private fun clamp(x: Double, lo: Double, hi: Double) = x.coerceIn(lo, hi)

    private fun median(xs: List<Double>): Double {
        val s = xs.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    /** The personal normal: median and robust spread of the previous 28 days. */
    data class Base(val median: Double, val spread: Double, val n: Int) {
        val low get() = median - RANGE_SPREADS * spread
        val high get() = median + RANGE_SPREADS * spread
    }

    fun normal(values: List<Double?>, floor: Double): Base? {
        val vs = values.filterNotNull()
        if (vs.size < MIN_DAYS) return null
        val m = median(vs)
        return Base(m, maxOf(1.4826 * median(vs.map { abs(it - m) }), floor), vs.size)
    }

    fun z(value: Double, b: Base): Double = clamp((value - b.median) / b.spread, -Z_LIMIT, Z_LIMIT)

    /** The values of the [WINDOW_DAYS] days before [d] (d itself not included). */
    fun <T> window(byDate: Map<LocalDate, T>, d: LocalDate): List<T> =
        (1..WINDOW_DAYS).mapNotNull { byDate[d.minusDays(it)] }

    // ── Nights ──────────────────────────────────────────────────────────────

    /** One night, on the date the user woke up. */
    data class NightIn(
        val date: LocalDate,
        val hrvRmssdMs: Double? = null,
        val hrAvg: Double? = null,
        val breathingRate: Double? = null,
        val skinTempC: Double? = null,
        val sleepStart: LocalDateTime? = null,
        val sleepEnd: LocalDateTime? = null,
        val asleepS: Double? = null,
        val deepS: Double? = null,
        val remS: Double? = null,
        val awakeS: Double? = null,
        /** The settle time T of the night heart rate in minutes (method version 5), from Energy.Night. */
        val settleMin: Double? = null,
    ) {
        /** Midpoint of the sleep in minutes after noon of the day before the wake-up date. */
        val midpointMin: Double?
            get() {
                val s = sleepStart ?: return null
                val e = sleepEnd ?: return null
                val noon = date.minusDays(1).atTime(LocalTime.NOON)
                return (seconds(noon, s) + seconds(s, e) / 2) / 60
            }
    }

    fun nightIn(n: Night) = NightIn(
        date = n.date, hrvRmssdMs = n.hrvMs?.toDouble(), hrAvg = n.hrBpm?.toDouble(), breathingRate = n.breathing,
        skinTempC = n.skinTempC, sleepStart = n.start, sleepEnd = n.end, asleepS = n.sleepS.toDouble(),
        deepS = n.deepS.toDouble(), remS = n.remS.toDouble(), awakeS = n.wakeS.toDouble(),
    )

    // ── Readiness ───────────────────────────────────────────────────────────

    enum class Kind { UP, DOWN, RISE }

    /** One input of Readiness. [get] gives the value as the formula uses it (HRV: ln of RMSSD). */
    class Input(val name: String, val weight: Double, val floor: Double, val kind: Kind, val get: (NightIn) -> Double?)

    private fun lnOf(v: Double?): Double? = if (v != null && v > 0) ln(v) else null

    val READINESS_INPUTS = listOf(
        Input("hrv", 0.50, 0.05, Kind.UP) { lnOf(it.hrvRmssdMs) },
        Input("rhr", 0.25, 1.5, Kind.DOWN) { it.hrAvg },
        Input("skin", 0.15, 0.15, Kind.RISE) { it.skinTempC },
        Input("resp", 0.10, 0.4, Kind.RISE) { it.breathingRate },
    )
    private const val DEAD_ZONE = 1.0

    /**
     * Early Readiness (method version 3): with 3 to 13 earlier nights, HRV and RHR only. Method version 5: the spread
     * is the published day-to-day variation (Bellenger et al. 2022) × the normal value, at least the floor.
     */
    const val EARLY_MIN_NIGHTS = 3
    val EARLY_VARIATION = mapOf("hrv" to 0.054, "rhr" to 0.076)

    fun earlyNormal(values: List<Double?>, floor: Double, variation: Double): Base? {
        val vs = values.filterNotNull()
        if (vs.size < EARLY_MIN_NIGHTS) return null
        val m = median(vs)
        return Base(m, maxOf(floor, variation * abs(m)), vs.size)
    }

    data class InputResult(val name: String, val weight: Double, val z: Double, val points: Double)

    data class Readiness(
        /** Null: no HRV, or the normal is still building. */
        val score: Int?,
        /** Nights with HRV in the window, for "building, n of 14". */
        val nights: Int,
        val r: Double? = null,
        val inputs: List<InputResult> = emptyList(),
        /** Fewer than 14 nights: HRV and RHR with a published minimum spread. */
        val early: Boolean = false,
    )

    fun readiness(night: NightIn, history: List<NightIn>): Readiness {
        val hrv = READINESS_INPUTS[0]
        val nights = history.count { hrv.get(it) != null }
        if (hrv.get(night) == null) return Readiness(null, nights)
        val early = nights < MIN_DAYS
        if (early && nights < EARLY_MIN_NIGHTS) return Readiness(null, nights)
        val results = mutableListOf<InputResult>()
        for (inp in READINESS_INPUTS) {
            val variation = EARLY_VARIATION[inp.name]
            if (early && variation == null) continue
            val v = inp.get(night)
            val values = history.map(inp.get)
            val b = if (early) earlyNormal(values, inp.floor, variation!!) else normal(values, inp.floor)
            if (v == null || b == null) {
                if (inp === hrv) return Readiness(null, nights)
                continue
            }
            val z = z(v, b)
            val p = when (inp.kind) {
                Kind.UP -> z
                Kind.DOWN -> -z
                Kind.RISE -> -maxOf(0.0, z - DEAD_ZONE)
            }
            results.add(InputResult(inp.name, inp.weight, z, p))
        }
        val r = results.sumOf { it.weight * it.points } / results.sumOf { it.weight }
        return Readiness(roundHalfUp(50 + 20 * r).coerceIn(0, 100), nights, r, results, early)
    }

    // ── Sleep ───────────────────────────────────────────────────────────────

    private const val SLEEP_NEED_FLOOR_S = 7 * 3600.0
    private const val SLEEP_DURATION_FLOOR_S = 0.4 * 3600
    private val SLEEP_WEIGHTS = mapOf("duration" to 0.45, "continuity" to 0.20, "restoration" to 0.20, "regularity" to 0.15, "settle" to 0.20)
    /** Settle 100: the start of the night window of Firstbeat. */
    private const val SETTLE_FULL_MIN = 30.0
    /** Settle 0 at 30 + 240 = 270 min: the end of that window. */
    private const val SETTLE_SPAN_MIN = 240.0

    data class Sleep(
        val score: Int?,
        val needS: Double? = null,
        val duration: Double? = null,
        val continuity: Double? = null,
        val restoration: Double? = null,
        val regularity: Double? = null,
        val settle: Double? = null,
    )

    fun sleep(night: NightIn, history: List<NightIn>): Sleep {
        val a = night.asleepS
        if (a == null || a <= 0) return Sleep(null)
        val nA = normal(history.map { it.asleepS }, SLEEP_DURATION_FLOOR_S)
        val need = if (nA != null) maxOf(SLEEP_NEED_FLOOR_S, nA.median) else SLEEP_NEED_FLOOR_S
        val duration = 100 * clamp((a / need - 0.5) / 0.5, 0.0, 1.0)
        val continuity = night.awakeS?.let { 100 * clamp(1 - (it / 60 - 10) / 80, 0.0, 1.0) }
        val restoration = if (night.deepS != null && night.remS != null) {
            100 * clamp((night.deepS + night.remS) / a / 0.40, 0.0, 1.0)
        } else null
        val mid = night.midpointMin
        val nMid = normal(history.map { it.midpointMin }, 0.0)
        val regularity = if (mid != null && nMid != null) 100 * clamp(1 - abs(mid - nMid.median) / 120, 0.0, 1.0) else null
        val settle = night.settleMin?.let { 100 * clamp(1 - (it - SETTLE_FULL_MIN) / SETTLE_SPAN_MIN, 0.0, 1.0) }
        val used = mapOf("duration" to duration, "continuity" to continuity, "restoration" to restoration, "regularity" to regularity,
            "settle" to settle).filterValues { it != null }.mapValues { it.value!! }
        val score = used.entries.sumOf { SLEEP_WEIGHTS.getValue(it.key) * it.value } / used.keys.sumOf { SLEEP_WEIGHTS.getValue(it) }
        return Sleep(roundHalfUp(score), need, duration, continuity, restoration, regularity, settle)
    }

    // ── Load ────────────────────────────────────────────────────────────────

    private const val HRR_MIN = 0.30
    private const val MAX_GAP_S = 600.0

    data class Physical(val rest: Double, val max: Double, val female: Boolean = false)

    /** The 24/7 samples outside the trainings, plus the training samples, sorted by time. */
    fun daySamples(hr247: List<HrPoint>, trainings: List<Training>): List<HrPoint> {
        val outside = hr247.filter { s -> trainings.none { !s.ts.isBefore(it.start) && s.ts.isBefore(it.end) } }
        return (outside + trainings.flatMap { it.hr }).sortedBy { it.ts }
    }

    /** One sample that counts for the Load: its time, its duration, its heart rate reserve fraction and its TRIMP. */
    data class Step(val ts: LocalDateTime, val minutes: Double, val hrr: Double, val trimp: Double)

    /** The samples of one calendar day that count. A sample counts until the next sample (at most 10 min). */
    fun trimpSteps(samples: List<HrPoint>, day: LocalDate, phys: Physical): List<Step> {
        val s = samples.filter { it.ts.toLocalDate() == day }.sortedBy { it.ts }
        val (a, b) = if (phys.female) 0.86 to 1.67 else 0.64 to 1.92
        val out = mutableListOf<Step>()
        for (i in s.indices) {
            val hrr = clamp((s[i].bpm - phys.rest) / (phys.max - phys.rest), 0.0, 1.0)
            if (hrr < HRR_MIN || i + 1 == s.size) continue
            val dtMin = minOf(seconds(s[i].ts, s[i + 1].ts), MAX_GAP_S) / 60
            out.add(Step(s[i].ts, dtMin, hrr, dtMin * hrr * a * exp(b * hrr)))
        }
        return out
    }

    /** Banister TRIMP of one calendar day: the sum of [trimpSteps], in time order. */
    fun trimp(samples: List<HrPoint>, day: LocalDate, phys: Physical): Double {
        var total = 0.0
        for (step in trimpSteps(samples, day, phys)) total += step.trimp
        return total
    }

    // ── The arc: the normal range of a score ────────────────────────────────

    fun scoreRange(history: List<Int?>): Pair<Double, Double>? {
        val b = normal(history.map { it?.toDouble() }, SCORE_SPREAD_FLOOR) ?: return null
        return clamp(b.low, 0.0, 100.0) to clamp(b.high, 0.0, 100.0)
    }

    private fun seconds(from: LocalDateTime, to: LocalDateTime) = Duration.between(from, to).toNanos() / 1e9
}
