package nl.neverhealth.loop

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs

/**
 * What is unusual in the split of the battery, against the own earlier days (docs/phone-app.md, "The headline").
 * It uses the rule of the personal normal (docs/scores.md, "Common rules") and it is not a score.
 */
object EnergyUsual {
    /** The spread is at least 2 points, as for the range of a score (docs/scores.md, "The arc on the dial"). */
    const val FLOOR = 2.0
    /** The samples must cover this part of the time since the wake-up. A reading aid, without a source. */
    const val COVERED = 0.9
    /** 1 in 10: at most 10% of the days. */
    private const val RARE = 10
    private const val DAY_MIN = 1440
    private const val MET_S = 60.0
    private const val HR_S = 600.0

    enum class What { START, MOVEMENT, HEART }

    /**
     * One day, by the minute after the wake-up up to the end of its date: the points that the movement and the
     * raised heart rate used. NaN: too few samples up to that minute, or an input is missing.
     */
    class DayUse(
        /** The battery at the wake-up. Null when the day has none, or when the app had to start with a full battery. */
        val start: Double?,
        private val movement: DoubleArray,
        private val heart: DoubleArray,
    ) {
        /** [minutes] after the wake-up. After the end of the date, the last value of the date. */
        fun at(what: What, minutes: Int): Double? = when (what) {
            What.START -> start
            What.MOVEMENT -> movement.at(minutes)
            What.HEART -> heart.at(minutes)
        }

        private fun DoubleArray.at(m: Int) = if (isEmpty() || m < 0) null else this[minOf(m, lastIndex)].takeIf { !it.isNaN() }
    }

    /** The date of the screen and the days before it. */
    class Days(val today: DayUse?, val earlier: List<DayUse>)

    /**
     * One value against the [earlier] days, in points of the battery. For the parts: the points that the part used.
     * Unusual: outside the normal range, and rare. Thus a training is not unusual only because most days have none.
     */
    class Compared(val what: What, val value: Double, val usual: Scores.Base, private val earlier: List<Double>) {
        val more get() = value > usual.high && rare { it >= Scores.roundHalfUp(value) }
        val less get() = value < usual.low && rare { it <= Scores.roundHalfUp(value) }

        /** In whole points, as on the screen: an equal earlier day is a tie, and it counts. */
        private fun rare(asExtreme: (Int) -> Boolean) = isRare(earlier.count { asExtreme(Scores.roundHalfUp(it)) }, earlier.size)
        val distance get() = abs(value - usual.median)
    }

    /**
     * [unusual]: the values outside their normal range, the largest distance first. [complete]: all three values
     * have a normal. [days]: the smallest number of earlier days behind a value. [missing]: the first value
     * of the date itself that is not known.
     */
    class Result(val unusual: List<Compared>, val complete: Boolean, val days: Int, val missing: What?)

    /**
     * At most 1 in [RARE] of all days is as extreme as this day. The day itself is one of these days. Thus 14 to 18
     * earlier days permit no equal or more extreme day, and 19 to 28 earlier days permit one.
     */
    internal fun isRare(asExtreme: Int, earlier: Int) = (asExtreme + 1) * RARE <= earlier + 1

    fun compare(days: Days, minutes: Int): Result {
        val out = mutableListOf<Compared>()
        var least = Int.MAX_VALUE
        var missing: What? = null
        for (what in What.entries) {
            val value = days.today?.at(what, minutes)
            val earlier = days.earlier.mapNotNull { it.at(what, minutes) }
            least = minOf(least, earlier.size)
            if (value == null && missing == null) missing = what
            val usual = Scores.normal(earlier, FLOOR)
            if (value != null && usual != null) out.add(Compared(what, value, usual, earlier))
        }
        return Result(out.filter { it.more || it.less }.sortedByDescending { it.distance }, out.size == What.entries.size, least, missing)
    }

    /**
     * The use of the date [d], without the curve of the reservoir: that part is the same on each day at the same
     * time after the wake-up. [row]: the score row of the date, for its start value and its heart rate limits.
     */
    fun day(d: LocalDate, inp: Energy.Inputs, row: ScoreRow?, vo2max: Double?): DayUse? {
        val wake = inp.night(d)?.end ?: return null
        val midnight = d.atStartOfDay()
        var from = maxOf(wake, midnight).withSecond(0).withNano(0)
        if (from.isBefore(wake)) from = from.plusMinutes(1)
        // The first night of a run starts with a full battery: that is not a measurement.
        val start = row?.energy?.toDouble()?.takeIf { inp.night(d.minusDays(1)) != null }
        val none = DayUse(start, DoubleArray(0), DoubleArray(0))
        if (vo2max == null || vo2max <= 3.5) return none
        val hrMax = row?.hrMax
        val rest = row?.restDayHr
        val limit = row?.hrRaisedLimit
        val eff = Energy.efforts(d, inp, hrMax, rest, limit, vo2max)
        if (eff.isEmpty()) return none
        val all = Energy.Load(eff.filter { !it.ts.isBefore(wake) }, vo2max)
        val moved = EnergySplit.movementOnly(eff, wake, vo2max)
        val minutes = (DAY_MIN - Duration.between(midnight, from).toMinutes()).toInt()
        val metCovered = covered(eff.map { it.ts }, MET_S, from, minutes)
        val hrCovered = covered(inp.samples(d).map { it.ts }, HR_S, from, minutes)
        val heartKnown = hrMax != null && rest != null && limit != null && hrMax > rest
        val scale = Energy.D * 100 / (100 - Energy.E_EMPTY)
        val m0 = moved.at(from)
        val a0 = all.at(from)
        val movement = DoubleArray(minutes) { Double.NaN }
        val heart = DoubleArray(minutes) { Double.NaN }
        for (k in 0 until minutes) {
            if (!metCovered[k]) continue
            val t = from.plusMinutes(k.toLong())
            val m = moved.at(t) - m0
            movement[k] = m * scale
            if (heartKnown && hrCovered[k]) heart[k] = maxOf(0.0, all.at(t) - a0 - m) * scale
        }
        return DayUse(start, movement, heart)
    }

    /**
     * For each minute k: do the samples cover [COVERED] of the time from [from] to k? A sample covers the time to the
     * next one, at most [longest] seconds, as in the calculation of the effort.
     */
    private fun covered(ts: List<LocalDateTime>, longest: Double, from: LocalDateTime, minutes: Int): BooleanArray {
        val out = BooleanArray(minutes)
        var i = 0
        var full = 0.0 // the seconds of the samples before i
        fun s(t: LocalDateTime) = Duration.between(from, t).toMillis() / 1000.0
        fun length(j: Int) = if (j < ts.lastIndex) minOf(s(ts[j + 1]) - s(ts[j]), longest) else longest
        for (k in 0 until minutes) {
            val t = k * 60.0
            while (i < ts.size && s(ts[i]) + length(i) <= t) {
                full += maxOf(0.0, s(ts[i]) + length(i) - maxOf(0.0, s(ts[i])))
                i++
            }
            val part = if (i < ts.size) maxOf(0.0, t - maxOf(0.0, s(ts[i]))) else 0.0
            out[k] = full + part >= COVERED * t
        }
        return out
    }

    /** Reads up to 28 earlier days of the local copy; call off the main thread, after the screen has its own data. */
    fun load(store: LocalStore, scores: ScoreStore, date: LocalDate, ftu: Ftu?): Days {
        val rows = scores.all()
        val inp = Energy.inputs(store) { null } // the readiness is not necessary here
        val vo2max = ScoreRows.vo2max(ftu)
        fun use(d: LocalDate) = runCatching { day(d, inp, rows[d], vo2max) }.getOrNull()
        return days(date, ::use)
    }

    /** The date and the 28 days before it. The date itself is not one of its earlier days. */
    internal fun days(date: LocalDate, use: (LocalDate) -> DayUse?) =
        Days(use(date), (1..Scores.WINDOW_DAYS).mapNotNull { use(date.minusDays(it)) })
}
