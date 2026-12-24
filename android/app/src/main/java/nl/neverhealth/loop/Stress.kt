package nl.neverhealth.loop

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.Reader
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Stress while still (docs/scores.md, "Stress while still", method version 6). Information only.
 * A copy of stress.py on the laptop. Both run the test cases in tests/fixtures/scores/stress/. Keep the two the same.
 */
object Stress {
    const val PERIOD_MIN = 5
    const val MAX_ERROR_MS = 30.0
    const val PPI_MIN_MS = 333.0 // 180 bpm
    const val PPI_MAX_MS = 1500.0 // 40 bpm
    const val MIN_BEATS = 150
    const val MIN_PAIRS = 100
    const val PAIR_TOLERANCE_MS = 0.5
    const val DIFF_MAX = 0.2
    const val WINDOW_DAYS = 28L
    const val CALM_MIN_PERIODS = 100
    const val CALM_HR_Q = 0.25
    const val CALM_RMSSD_Q = 0.75
    /** Provisional: bpm above the calm heart rate. */
    const val HR_MARGIN = 5.0
    /** Provisional: the RMSSD is below this part of the calm RMSSD. */
    const val RMSSD_FACTOR = 0.8

    /** One interval of the band. An offline interval is a gap in the recording, not a beat. */
    data class Beat(val ts: LocalDateTime, val ppiMs: Double, val errorMs: Double?, val skin: Boolean?, val offline: Boolean?)

    data class Period(val start: LocalDateTime, val hr: Double, val rmssd: Double)

    data class Result(
        val calmHr: Double? = null,
        val calmRmssd: Double? = null,
        val stillMin: Double? = null,
        val stressMin: Double? = null,
        val stress: List<LocalDateTime> = emptyList(),
    )

    fun good(b: Beat): Boolean =
        b.skin == true && b.offline != true && b.errorMs != null && b.errorMs < MAX_ERROR_MS &&
            b.ppiMs >= PPI_MIN_MS && b.ppiMs <= PPI_MAX_MS

    fun median(xs: List<Double>): Double {
        val s = xs.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }

    /** Linear between the two nearest ranks (the default of numpy, R type 7). */
    fun quantile(xs: List<Double>, p: Double): Double {
        val s = xs.sorted()
        val h = (s.size - 1) * p
        val lo = floor(h).toInt()
        val hi = minOf(lo + 1, s.size - 1)
        return s[lo] + (h - lo) * (s[hi] - s[lo])
    }

    fun periodStart(ts: LocalDateTime): LocalDateTime =
        ts.withMinute(ts.minute - ts.minute % PERIOD_MIN).withSecond(0).withNano(0)

    /** The period of the good beats [beats] (sorted by time), or null with too few beats or pairs. */
    fun period(start: LocalDateTime, beats: List<Beat>): Period? {
        if (beats.size < MIN_BEATS) return null
        var sum = 0.0
        for (b in beats) sum += b.ppiMs
        val mean = sum / beats.size
        var squares = 0.0
        var pairs = 0
        for (i in 1 until beats.size) {
            val a = beats[i - 1]
            val b = beats[i]
            if (abs(Duration.between(a.ts, b.ts).toNanos() / 1e6 - a.ppiMs) > PAIR_TOLERANCE_MS) continue
            val d = b.ppiMs - a.ppiMs
            if (abs(d) < DIFF_MAX * mean) {
                squares += d * d
                pairs++
            }
        }
        if (pairs < MIN_PAIRS) return null
        return Period(start, 60000 / median(beats.map { it.ppiMs }), sqrt(squares / pairs))
    }

    /** Collects the good beats by period, so a record of 10 to 20 MB never is in memory as a whole. */
    class Collector {
        private val groups = HashMap<LocalDateTime, MutableList<Beat>>()

        fun add(b: Beat) {
            if (good(b)) groups.getOrPut(periodStart(b.ts)) { mutableListOf() }.add(b)
        }

        /** The valid periods, sorted by start. */
        fun periods(): List<Period> = groups.keys.sorted().mapNotNull { period(it, groups.getValue(it).sortedBy { b -> b.ts }) }
    }

    /** The valid periods of the beats of one record, sorted by start. */
    fun periods(beats: Iterable<Beat>): List<Period> = Collector().apply { beats.forEach(::add) }.periods()

    /** The calm heart rate and the calm RMSSD of the still periods [still], or null with too few periods. */
    fun calm(still: List<Period>): Pair<Double, Double>? {
        if (still.size < CALM_MIN_PERIODS) return null
        return quantile(still.map { it.hr }, CALM_HR_Q) to quantile(still.map { it.rmssd }, CALM_RMSSD_Q)
    }

    fun isStress(p: Period, calmHr: Double, calmRmssd: Double): Boolean =
        p.hr > calmHr + HR_MARGIN && p.rmssd < RMSSD_FACTOR * calmRmssd

    /** The still periods of the 28 days before [d]. [still]: the still periods of a date. */
    fun before(d: LocalDate, still: (LocalDate) -> List<Period>): List<Period> =
        (WINDOW_DAYS downTo 1L).flatMap { still(d.minusDays(it)) }

    /**
     * [today]: the still periods of the date, or null without a valid period on the date. [before]: the still
     * periods of the 28 days before it.
     */
    fun day(today: List<Period>?, before: List<Period>): Result {
        if (today == null) return Result()
        val stillMin = (PERIOD_MIN * today.size).toDouble()
        val c = calm(before + today) ?: return Result(stillMin = stillMin)
        val stress = today.filter { isStress(it, c.first, c.second) }.map { it.start }
        return Result(c.first, c.second, stillMin, (PERIOD_MIN * stress.size).toDouble(), stress)
    }

    // ── The still periods in the score row ──────────────────────────────────

    /** For the score row: the minute of the day, the heart rate and the RMSSD of each period. */
    fun toRow(date: LocalDate, still: List<Period>): List<List<Double>> =
        still.map { listOf(Duration.between(date.atStartOfDay(), it.start).toMinutes().toDouble(), it.hr, it.rmssd) }

    fun fromRow(date: LocalDate, row: List<List<Double>>?): List<Period> =
        row.orEmpty().filter { it.size == 3 }.map { Period(date.atStartOfDay().plusMinutes(it[0].toLong()), it[1], it[2]) }

    /** The starts of the stress periods of a score row, for the marks on the Energy curve. */
    fun marks(row: ScoreRow?): List<LocalDateTime> {
        val date = row?.date?.let(LocalDate::parse) ?: return emptyList()
        val hr = row.calmHr ?: return emptyList()
        val rmssd = row.calmRmssd ?: return emptyList()
        return fromRow(date, row.still).filter { isStress(it, hr, rmssd) }.map { it.start }
    }

    // ── The record of the band ──────────────────────────────────────────────

    /**
     * The valid periods of the `ble_ppi247` record of [key], read as a stream with the rules of ble.py on the
     * laptop. Null without a record.
     */
    fun periods(store: LocalStore, key: LocalDate): List<Period>? =
        store.reader("ble_ppi247", key.toString())?.use { periods(it, key) }

    fun periods(reader: Reader, key: LocalDate): List<Period> {
        val c = Collector()
        JsonReader(reader).use { r ->
            if (r.peek() != JsonToken.BEGIN_OBJECT) return emptyList()
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() != "data") {
                    r.skipValue()
                    continue
                }
                when (r.peek()) {
                    JsonToken.BEGIN_ARRAY -> {
                        r.beginArray()
                        while (r.hasNext()) item(r, key, c)
                        r.endArray()
                    }
                    JsonToken.BEGIN_OBJECT -> item(r, key, c)
                    else -> r.skipValue()
                }
            }
            r.endObject()
        }
        return c.periods()
    }

    private class Status(val skin: Boolean?, val offline: Boolean?)

    private class Block(
        val start: String?,
        val ppi: List<Double?>,
        val errors: List<Double?>,
        val statuses: List<Status?>,
    )

    private fun item(r: JsonReader, key: LocalDate, c: Collector) {
        if (r.peek() != JsonToken.BEGIN_OBJECT) {
            r.skipValue()
            return
        }
        var date: String? = null
        var block: Block? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "date" -> date = string(r)
                "samples" -> block = block(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        val b = block ?: return
        val d = (date?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }) ?: key
        if (b.start.isNullOrEmpty()) return
        var t = runCatching { d.atTime(LocalTime.parse(b.start)) }.getOrNull() ?: return
        for ((i, ppi) in b.ppi.withIndex()) {
            if (ppi == null) continue
            val st = b.statuses.getOrNull(i)
            c.add(Beat(t, ppi, b.errors.getOrNull(i), st?.skin, st?.offline))
            t = t.plusNanos(Math.round(ppi * 1e6))
        }
    }

    private fun block(r: JsonReader): Block? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) {
            r.skipValue()
            return null
        }
        var start: String? = null
        var ppi: List<Double?> = emptyList()
        var errors: List<Double?> = emptyList()
        var statuses: List<Status?> = emptyList()
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "startTime" -> start = string(r)
                "ppiValueList" -> ppi = numbers(r)
                "ppiErrorEstimateList" -> errors = numbers(r)
                "statusList" -> statuses = statuses(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return Block(start, ppi, errors, statuses)
    }

    private fun string(r: JsonReader): String? = when (r.peek()) {
        JsonToken.STRING -> r.nextString()
        else -> { r.skipValue(); null }
    }

    private fun numbers(r: JsonReader): List<Double?> {
        if (r.peek() != JsonToken.BEGIN_ARRAY) {
            r.skipValue()
            return emptyList()
        }
        val out = ArrayList<Double?>()
        r.beginArray()
        while (r.hasNext()) {
            out.add(
                when (r.peek()) {
                    JsonToken.NUMBER -> r.nextDouble()
                    JsonToken.STRING -> r.nextString().toDoubleOrNull()
                    else -> { r.skipValue(); null }
                },
            )
        }
        r.endArray()
        return out
    }

    /** As ble.py: an empty status gives no skin contact value and no offline value. */
    private fun statuses(r: JsonReader): List<Status?> {
        if (r.peek() != JsonToken.BEGIN_ARRAY) {
            r.skipValue()
            return emptyList()
        }
        val out = ArrayList<Status?>()
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonToken.BEGIN_OBJECT) {
                r.skipValue()
                out.add(null)
                continue
            }
            var fields = 0
            var skin: String? = null
            var interval: String? = null
            r.beginObject()
            while (r.hasNext()) {
                fields++
                when (r.nextName()) {
                    "skinContact" -> skin = string(r)
                    "intervalStatus" -> interval = string(r)
                    else -> r.skipValue()
                }
            }
            r.endObject()
            out.add(if (fields == 0) null else Status(skin == "SKIN_CONTACT_DETECTED", interval == "INTERVAL_DENOTES_OFFLINE_PERIOD"))
        }
        r.endArray()
        return out
    }
}
