package nl.neverhealth.loop

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * The unusual periods: nights that differ from the normal of the user in the unfavourable direction (docs/scores.md,
 * "Unusual periods"). A copy of flags.py on the laptop. Both run tests/fixtures/periods/cases.json. Keep this file free
 * of Android classes. It uses only the score rows: they stay for all time, and the laptop has the same columns.
 */
object Periods {
    private const val THRESHOLD = 2.0
    private const val STRONG = 3.0
    private const val MIN_SIGNS = 2
    private const val MAX_GAP_DAYS = 2L
    /** A value exactly on a limit counts, also when the last digit of a calculation differs from the laptop. */
    private const val EPS = 1e-9

    /** [key]: the metric name of the laptop. [direction]: +1 when a higher value is worse. [floor]: the smallest spread. */
    enum class Sign(val key: String, val direction: Int, val floor: Double, val get: (ScoreRow) -> Double?) {
        HRV("night_hrv", -1, 3.0, { it.hrvMs }),
        HEART_RATE("night_hr", +1, 1.5, { it.rhrBpm }),
        BREATHING("night_breathing", +1, 0.4, { it.respRate }),
        SLEEP("sleep", -1, 4.0, { it.sleep?.toDouble() }),
        SLEEP_TIME("sleep_duration", -1, 0.4, { row -> row.asleepS?.let { it / 3600.0 } }),
        SKIN("skin_temp", +1, 0.15, { it.skinTempC }),
    }

    /** One value that differs. [z]: the number of spreads from the normal. */
    data class Flag(val date: LocalDate, val sign: Sign, val value: Double, val normal: Double, val z: Double)

    data class Period(val start: LocalDate, val end: LocalDate, val flags: List<Flag>) {
        val days: Int get() = ChronoUnit.DAYS.between(start, end).toInt() + 1

        /** The largest deviation of each sign, the largest first. */
        val worst: List<Flag> get() = flags.groupBy { it.sign }.values.map { of -> of.maxBy { abs(it.z) } }.sortedByDescending { abs(it.z) }
    }

    /** The nights with a value: with fewer than [Scores.MIN_DAYS], there is no normal yet. */
    fun nights(rows: Map<LocalDate, ScoreRow>): Int = rows.values.count { row -> Sign.entries.any { it.get(row) != null } }

    private fun flags(date: LocalDate, rows: Map<LocalDate, ScoreRow>): List<Flag> {
        val row = rows.getValue(date)
        if (Sign.entries.all { it.get(row) == null }) return emptyList()
        val history = Scores.window(rows, date)
        return Sign.entries.mapNotNull { sign ->
            val value = sign.get(row) ?: return@mapNotNull null
            val normal = Scores.normal(history.map(sign.get), sign.floor) ?: return@mapNotNull null
            val z = (value - normal.median) / normal.spread
            Flag(date, sign, value, normal.median, z).takeIf { sign.direction * z >= THRESHOLD - EPS }
        }
    }

    /**
     * All periods, oldest first. A day counts with one strong deviation or with two deviations. Days that are at most
     * [MAX_GAP_DAYS] apart are one period: a usual day in the middle of a cold does not split it.
     */
    fun of(rows: Map<LocalDate, ScoreRow>): List<Period> {
        val out = mutableListOf<Period>()
        for (date in rows.keys.sorted()) {
            val flags = flags(date, rows)
            if (flags.size < MIN_SIGNS && flags.none { abs(it.z) >= STRONG - EPS }) continue
            val last = out.lastOrNull()
            if (last != null && ChronoUnit.DAYS.between(last.end, date) <= MAX_GAP_DAYS) out[out.lastIndex] = Period(last.start, date, last.flags + flags)
            else out += Period(date, date, flags)
        }
        return out
    }
}
