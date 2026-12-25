package nl.neverhealth.loop

import java.time.LocalDateTime
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * What used the battery between the wake-up and one minute of the day (docs/phone-app.md, "The split of the
 * battery"). This is only a view of [Energy]: it adds no rule and no constant. The points can go below 0. The
 * battery on the screen stops at 0.
 */
class EnergySplit(
    /** The minute of the start value: the first minute at or after the wake-up, as `energy` in the score row. */
    val from: LocalDateTime,
    /** The battery at [from] and at the shown minute, in whole points. Not limited to 0. */
    val start: Int,
    val end: Int,
    val parts: List<Part>,
    /** Minutes awake and asleep after [from]. Asleep: the start of the next night. */
    val awakeMin: Int,
    val asleepMin: Int,
    /** The time of the last movement sample of the day. */
    val readTo: LocalDateTime?,
) {
    enum class Kind { AWAKE, ASLEEP, MOVEMENT, HEART }

    /** [exact] is less than 0 when the part used battery. Null: an input is missing, thus the battery does not count it. */
    class Part(val kind: Kind, val exact: Double?, val points: Int?)

    /** The value on the screen. */
    val shown: Int get() = end.coerceIn(0, 100)

    fun part(kind: Kind): Part = parts.first { it.kind == kind }

    companion object {
        /** The battery scale of [Energy.battery], without its limits. */
        private fun percent(v: Double) = (v - Energy.E_EMPTY) / (100 - Energy.E_EMPTY) * 100

        /** The physical load from [wake] with the MET as the effort: without the heart rate. */
        internal fun movementOnly(eff: List<Energy.Effort>, wake: LocalDateTime, vo2max: Double) =
            Energy.Load(eff.filter { !it.ts.isBefore(wake) }.map { Energy.Effort(it.ts, it.dt, it.met, it.met) }, vo2max)

        /** [hrMax] and [vo2max]: the same values as for [Energy.day]. Null without a night or before the wake-up. */
        fun of(e: Energy.Result, point: Energy.Point, hrMax: Double?, vo2max: Double?): EnergySplit? {
            val wake = e.night?.end ?: return null
            val a = e.curve.firstOrNull { !it.ts.isBefore(wake) } ?: return null
            if (point.ts.isBefore(a.ts)) return null

            var asleep = 0.0
            var asleepMin = 0
            var awakeMin = 0
            var last = a
            for (p in e.curve) {
                if (!p.ts.isAfter(a.ts)) continue
                if (p.ts.isAfter(point.ts)) break
                if (p.awake) awakeMin++ else {
                    asleepMin++
                    asleep += p.reservoir - last.reservoir
                }
                last = p
            }
            val awake = point.reservoir - a.reservoir - asleep

            // The load with the effort of the movement only. The heart rate can only make an effort larger, thus the
            // remaining part of the load comes from the heart rate.
            val loadKnown = vo2max != null && vo2max > 3.5 && e.efforts.isNotEmpty()
            val heartKnown = loadKnown && e.restDayHr != null && e.hrRaisedLimit != null && hrMax != null && hrMax > e.restDayHr
            var moved = 0.0
            if (loadKnown) {
                val load = movementOnly(e.efforts, wake, vo2max!!)
                moved = Energy.D * (load.at(point.ts) - load.at(a.ts))
            }
            val heart = point.load - a.load - moved

            val scale = 100 / (100 - Energy.E_EMPTY)
            val exact = listOf(
                Kind.AWAKE to awake * scale,
                Kind.ASLEEP to asleep * scale,
                Kind.MOVEMENT to if (loadKnown) -moved * scale else null,
                Kind.HEART to if (heartKnown) -heart * scale else null,
            )
            val start = Scores.roundHalfUp(percent(a.reservoir - a.load))
            val end = Scores.roundHalfUp(percent(point.reservoir - point.load))
            val points = whole(exact.map { it.second ?: 0.0 }, end - start)
            val parts = exact.mapIndexed { i, (kind, x) -> Part(kind, x, if (x == null) null else points[i]) }
            return EnergySplit(a.ts, start, end, parts, awakeMin, asleepMin, e.efforts.lastOrNull()?.ts)
        }

        /**
         * Whole numbers with the sum [total], each less than 1 from its value (largest remainder). A value that is
         * already whole stays the same: [total] is the sum of the values, or the difference of two rounded values,
         * thus it is never more than 1 from their sum.
         */
        internal fun whole(values: List<Double>, total: Int): List<Int> {
            val xs = values.map { (it * 1e6).roundToLong() / 1e6 } // without the noise of the sums
            val out = xs.map { floor(it).toInt() }.toMutableList()
            val up = xs.indices.filter { xs[it] > out[it] }.sortedByDescending { xs[it] - out[it] }
            for (i in up.take((total - out.sum()).coerceAtLeast(0))) out[i]++
            return out
        }
    }
}
