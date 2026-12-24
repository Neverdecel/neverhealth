package nl.neverhealth.loop

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt

enum class Stage { WAKE, REM, LIGHT, DEEP, UNKNOWN }

enum class Activity { SLEEP, SEDENTARY, LIGHT, MODERATE, VIGOROUS, NONWEAR, UNKNOWN }

data class Span<T>(val start: LocalDateTime, val end: LocalDateTime, val value: T)

data class HrPoint(val ts: LocalDateTime, val bpm: Float)

/** A MET sample of the band: the energy use as a multiple of rest. */
data class MetSample(val ts: LocalDateTime, val met: Double)

/** One night, by the date of waking up (as on the laptop). */
data class Night(
    val date: LocalDate,
    val start: LocalDateTime,
    val end: LocalDateTime,
    val stages: List<Span<Stage>>,
    val lightS: Long,
    val deepS: Long,
    val remS: Long,
    val wakeS: Long,
    val hrvMs: Int?,
    val hrBpm: Int?,
    val breathing: Double?,
    val skinTempC: Double?,
    val hr: List<HrPoint>,
) {
    val sleepS get() = lightS + deepS + remS
}

data class Training(
    val start: LocalDateTime,
    val durationS: Long,
    val hrAvg: Int?,
    val hrMax: Int?,
    val kcal: Int?,
    val hr: List<HrPoint>,
) {
    val end: LocalDateTime get() = start.plusSeconds(durationS)
}

data class Today(
    val date: LocalDate,
    /** The newest moment with data from the band. */
    val dataUntil: LocalDateTime?,
    val steps: Int?,
    val activeS: Long?,
    val kcal: Int?,
    /** Heart rate as 5-minute means, as the laptop's day statistics. */
    val hr: List<HrPoint>,
    val steps15: List<Span<Int>>,
    val activity: List<Span<Activity>>,
    val trainings: List<Training>,
)

/** The personal normal range: median of the previous 28 days, spread = 1.4826 × MAD (as flags.py). */
data class Normal(val median: Double, val low: Double, val high: Double)

data class Metric(
    val label: String,
    val unit: String,
    val decimals: Int,
    val value: Double?,
    val normal: Normal?,
    /** Days with a value in the window, for "in opbouw: n van 14". */
    val history: Int,
)

/** From the raw band data in the [LocalStore] to what the screens show. Same rules as ble.py on the laptop. */
object Days {
    const val WINDOW_DAYS = 28L
    const val MIN_BASELINE = 14
    private const val LONG_GAP_MIN = 20L

    // ── Night ───────────────────────────────────────────────────────────────

    fun night(store: LocalStore, date: LocalDate, withHr: Boolean = true): Night? {
        val r = first(store.data("ble_sleep", date.toString()))?.obj("result") ?: return null
        val start = r.str("sleepStartTime")?.let(::wallclock) ?: return null
        val end = r.str("sleepEndTime")?.let(::wallclock) ?: return null
        if (!end.isAfter(start)) return null
        val span = Duration.between(start, end).seconds
        val phases = r.arr("sleepWakePhases").mapNotNull { p ->
            val o = p.obj() ?: return@mapNotNull null
            val off = o.num("secondsFromSleepStart")?.toLong() ?: return@mapNotNull null
            off to stage(o.str("state"))
        }.sortedBy { it.first }
        val stages = mutableListOf<Span<Stage>>()
        val totals = mutableMapOf<Stage, Long>()
        phases.forEachIndexed { i, (off, st) ->
            val segEnd = minOf(if (i + 1 < phases.size) phases[i + 1].first else span, span)
            if (segEnd <= off) return@forEachIndexed
            totals[st] = (totals[st] ?: 0) + (segEnd - off)
            stages.add(Span(start.plusSeconds(off), start.plusSeconds(segEnd), st))
        }
        val rec = first(store.data("ble_nightly_recharge", date.toString()))
        val rri = rec?.num("meanNightlyRecoveryRRI")?.takeIf { it > 0 }
        val resp = rec?.num("meanNightlyRecoveryRespirationInterval")?.takeIf { it > 0 }
        val hr = if (!withHr) emptyList() else {
            val from = start.minusMinutes(30)
            val to = end.plusMinutes(30)
            bin5((hr247(store, date.minusDays(1)) + hr247(store, date)).filter { !it.ts.isBefore(from) && !it.ts.isAfter(to) })
        }
        return Night(
            date = date, start = start, end = end, stages = stages,
            lightS = totals[Stage.LIGHT] ?: 0, deepS = totals[Stage.DEEP] ?: 0, remS = totals[Stage.REM] ?: 0,
            wakeS = totals[Stage.WAKE] ?: 0,
            hrvMs = rec?.num("meanNightlyRecoveryRMSSD")?.takeIf { it > 0 }?.roundToInt(),
            // Half to even, as round() in ble.py: an RRI of 960 ms gives 62 bpm on both sides.
            hrBpm = rri?.let { Math.rint(60000 / it).toInt() },
            breathing = resp?.let { Math.rint(600000 / it) / 10.0 },
            skinTempC = r.obj("sleepSkinTemperatureResult")?.num("sleepSkinTemperatureCelsius")?.takeIf { it > 0 },
            hr = hr,
        )
    }

    /** The night values against the previous [WINDOW_DAYS] nights. */
    fun nightMetrics(store: LocalStore, night: Night): List<Metric> {
        val history = (1..WINDOW_DAYS).mapNotNull { night(store, night.date.minusDays(it), withHr = false) }
        fun metric(label: String, unit: String, decimals: Int, f: (Night) -> Double?): Metric {
            val values = history.mapNotNull(f)
            return Metric(label, unit, decimals, f(night), normal(values), values.size)
        }
        return listOf(
            metric("HRV", "ms", 0) { it.hrvMs?.toDouble() },
            metric("Hartslag", "bpm", 0) { it.hrBpm?.toDouble() },
            metric("Ademhaling", "/min", 1) { it.breathing },
            metric("Slaapduur", "u", 1) { it.sleepS / 3600.0 },
            metric("Huidtemperatuur", "°C", 1) { it.skinTempC },
        )
    }

    fun normal(values: List<Double>): Normal? {
        if (values.size < MIN_BASELINE) return null
        val med = median(values)
        val spread = 1.4826 * median(values.map { abs(it - med) })
        return Normal(med, med - 2 * spread, med + 2 * spread)
    }

    // ── Day ─────────────────────────────────────────────────────────────────

    fun today(store: LocalStore, date: LocalDate): Today? {
        val key = date.toString()
        val summary = first(store.data("ble_daily_summary", key))
        val hrRaw = hr247(store, date)
        val steps15 = sortedMapOf<LocalDateTime, Int>()
        val blocks = activityBlocks(store, date)
        val activity = blocks.flatMap { it.classes }
        val activityEnd = blocks.maxOfOrNull { it.end }
        for (b in blocks) {
            b.steps.forEachIndexed { i, n ->
                val q = quarter(b.start.plusSeconds(i * b.stepIv))
                steps15[q] = (steps15[q] ?: 0) + n
            }
        }
        val trainings = trainingsOf(store, listOf(key))
        if (summary == null && hrRaw.isEmpty() && steps15.isEmpty() && trainings.isEmpty()) return null

        val ct = summary?.obj("activityClassTimes")
        val active = ct?.let {
            listOf("timeLightActivity", "timeContinuousModerateActivity", "timeIntermittentModerateActivity",
                "timeContinuousVigorousActivity", "timeIntermittentVigorousActivity").sumOf { k -> hms(it.obj(k)) }
        }
        val kcalParts = listOf("activityCalories", "trainingCalories", "bmrCalories").map { summary?.num(it) }
        return Today(
            date = date,
            dataUntil = listOfNotNull(hrRaw.maxOfOrNull { it.ts }, activityEnd).maxOrNull(),
            steps = summary?.num("steps")?.toInt() ?: steps15.values.sum().takeIf { steps15.isNotEmpty() },
            activeS = active,
            kcal = if (kcalParts.all { it != null }) kcalParts.sumOf { it!! }.roundToInt() else null,
            // The band's 24/7 heart rate has gaps during a training; the training file fills them.
            hr = bin5(hrRaw + trainings.flatMap { it.hr }),
            steps15 = steps15.map { (t, n) -> Span(t, t.plusMinutes(15), n) },
            activity = activity,
            trainings = trainings,
        )
    }

    private class ActivityBlock(
        val start: LocalDateTime,
        val end: LocalDateTime,
        val stepIv: Long,
        val steps: List<Int>,
        val classes: List<Span<Activity>>,
        val met: List<MetSample>,
    )

    /**
     * The activity blocks of the record of [date]. Each class lasts until the next class or the end of its block
     * (as ble.py).
     */
    private fun activityBlocks(store: LocalStore, date: LocalDate): List<ActivityBlock> {
        val out = mutableListOf<ActivityBlock>()
        for (item in arr(store.data("ble_activity_samples", date.toString()))) {
            for (block in item.obj()?.arr("polarActivitySamplesDataList").orEmpty()) {
                val b = block.obj() ?: continue
                val start = b.str("startTime")?.let(::wallclock) ?: continue
                val stepIv = b.num("stepRecordingInterval")?.takeIf { it > 0 }?.toLong() ?: 60
                val metIv = b.num("metRecordingInterval")?.takeIf { it > 0 }?.toLong() ?: 30
                val steps = b.arr("stepSamples").mapNotNull { it.asNumberOrNull()?.toInt() }
                val metValues = b.arr("metSamples")
                val end = start.plusSeconds(maxOf(steps.size * stepIv, metValues.size * metIv))
                // As ble.py: the time of sample i is start + i × interval; a sample without a number is skipped.
                val met = metValues.mapIndexedNotNull { i, v -> v.asNumberOrNull()?.toDouble()?.let { MetSample(start.plusSeconds(i * metIv), it) } }
                val classes = b.arr("activityInfoList").mapNotNull { c ->
                    val o = c.obj() ?: return@mapNotNull null
                    (o.str("timeStamp")?.let(::wallclock) ?: return@mapNotNull null) to activityClass(o.str("activityClass"))
                }.sortedBy { it.first }
                val spans = classes.mapIndexedNotNull { i, (ts, cls) ->
                    val segEnd = if (i + 1 < classes.size) classes[i + 1].first else end
                    if (segEnd.isAfter(ts)) Span(ts, segEnd, cls) else null
                }
                out.add(ActivityBlock(start, end, stepIv, steps, spans, met))
            }
        }
        return out
    }

    /**
     * The MET samples of [date] (each 30 s), sorted by time and then by value. A block can start on the day before,
     * thus the records of both dates count. Same rows as the laptop's `activity_met` (docs/scores.md, Load).
     */
    fun met(store: LocalStore, date: LocalDate): List<MetSample> =
        (activityBlocks(store, date.minusDays(1)) + activityBlocks(store, date)).flatMap { it.met }
            .filter { it.ts.toLocalDate() == date }
            .sortedWith(compareBy({ it.ts }, { it.met }))

    /** The activity classes of the record of [date]. */
    fun activity(store: LocalStore, date: LocalDate): List<Span<Activity>> = activityBlocks(store, date).flatMap { it.classes }

    /**
     * The trainings in the records whose key starts with one of [keys]: the band's training files, plus each
     * phone recording that no band file overlaps. When the band recorded the training, its heart rate counts;
     * the phone recording counts only without one. Same rule as ble.py on the laptop (docs/scores.md, Load).
     */
    fun trainingsOf(store: LocalStore, keys: List<String>): List<Training> {
        fun match(k: String) = keys.any { k.startsWith(it) }
        val band = store.keys("ble_training").filter(::match).flatMap { trainings(store.data("ble_training", it)) }
        val phone = store.keys(PhoneTraining.KIND).filter(::match)
            .mapNotNull { PhoneTraining.parse(store.data(PhoneTraining.KIND, it))?.takeIf { p -> p.durationS > 0 }?.toTraining() }
            .filter { p -> band.none { b -> b.start.isBefore(p.end) && p.start.isBefore(b.end) } }
        return (band + phone).sortedBy { it.start }
    }

    /** One training session file (ble_training): its exercises. */
    fun trainings(data: JsonElement?): List<Training> {
        val o = data.obj() ?: return emptyList()
        val summary = Pb.parseBase64(o.str("sessionSummary"))
        val exercises = o.arr("exercises")
        val single = exercises.size == 1
        return exercises.mapNotNull { e ->
            val ex = e.obj() ?: return@mapNotNull null
            val base = Pb.parseBase64(ex.str("exerciseSummary"))
            val start = base.msg(1)?.localDateTime() ?: return@mapNotNull null
            val samples = Pb.parseBase64(ex.str("samples"))
            val interval = samples.msg(1)?.durationS()?.takeIf { it > 0 } ?: 1.0
            val offline = samples.msgs(3).map { (it.int(1) ?: 0) to (it.int(2) ?: 0) }
            val hr = samples.uints(2).mapIndexedNotNull { i, v ->
                if (v <= 0 || offline.any { (a, b) -> i in a..b }) null
                else HrPoint(start.plusNanos((i * interval * 1e9).toLong()), v.toFloat())
            }
            val stats = summary.msg(8)
            Training(
                start = start,
                durationS = (base.msg(2)?.durationS() ?: 0.0).toLong(),
                hrAvg = (if (single) stats?.int(1)?.toInt() else null) ?: hr.takeIf { it.isNotEmpty() }?.map { it.bpm }?.average()?.roundToInt(),
                hrMax = (if (single) stats?.int(2)?.toInt() else null) ?: hr.maxOfOrNull { it.bpm }?.roundToInt(),
                kcal = base.int(5)?.toInt(),
                hr = hr,
            )
        }
    }

    // ── Heart rate ──────────────────────────────────────────────────────────

    fun hr247(store: LocalStore, date: LocalDate): List<HrPoint> {
        val out = mutableListOf<HrPoint>()
        for (item in arr(store.data("ble_hr247", date.toString()))) {
            for (block in item.obj()?.arr("samples").orEmpty()) {
                val b = block.obj() ?: continue
                val t0 = b.str("startTime")?.let { runCatching { date.atTime(LocalTime.parse(it)) }.getOrNull() }
                    ?.truncatedTo(ChronoUnit.SECONDS) ?: continue
                b.arr("hrSamples").forEachIndexed { i, v ->
                    val bpm = v.asNumberOrNull()?.toFloat() ?: return@forEachIndexed
                    if (bpm > 0) out.add(HrPoint(t0.plusSeconds(i.toLong()), bpm))
                }
            }
        }
        return out.sortedBy { it.ts }
    }

    /** 5-minute means: the per-second bursts (training, spot checks) then weigh as much as one 5-minute sample. */
    fun bin5(points: List<HrPoint>): List<HrPoint> =
        points.groupBy { it.ts.truncatedTo(ChronoUnit.HOURS).plusMinutes((it.ts.minute / 5 * 5).toLong()) }
            .map { (t, ps) -> HrPoint(t, ps.map { it.bpm }.average().toFloat()) }
            .sortedBy { it.ts }

    /** Split a series where samples are more than [LONG_GAP_MIN] minutes apart, so a chart draws no line across a gap. */
    fun runs(points: List<HrPoint>): List<List<HrPoint>> {
        val out = mutableListOf<MutableList<HrPoint>>()
        for (p in points) {
            val last = out.lastOrNull()?.lastOrNull()
            if (last == null || Duration.between(last.ts, p.ts).toMinutes() > LONG_GAP_MIN) out.add(mutableListOf(p)) else out.last().add(p)
        }
        return out
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun stage(s: String?) = when (s) {
        "WAKE" -> Stage.WAKE
        "REM" -> Stage.REM
        "NONREM12" -> Stage.LIGHT
        "NONREM3" -> Stage.DEEP
        else -> Stage.UNKNOWN
    }

    private fun activityClass(s: String?) = when (s) {
        "SLEEP" -> Activity.SLEEP
        "SEDENTARY" -> Activity.SEDENTARY
        "LIGHT" -> Activity.LIGHT
        "MODERATE", "CONTINUOUS_MODERATE", "INTERMITTENT_MODERATE" -> Activity.MODERATE
        "VIGOROUS", "CONTINUOUS_VIGOROUS", "INTERMITTENT_VIGOROUS" -> Activity.VIGOROUS
        "NON_WEAR" -> Activity.NONWEAR
        else -> Activity.UNKNOWN
    }

    private fun quarter(t: LocalDateTime) = t.truncatedTo(ChronoUnit.HOURS).plusMinutes((t.minute / 15 * 15).toLong())

    private fun hms(o: JsonObject?): Long =
        if (o == null) 0 else ((o.num("hours") ?: 0.0) * 3600 + (o.num("minutes") ?: 0.0) * 60 + (o.num("seconds") ?: 0.0)).toLong()

    private fun median(xs: List<Double>): Double {
        val s = xs.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    /** As timeutil.wallclock: a UTC "Z" time to local time; an offset or a plain local time as written. */
    fun wallclock(s: String): LocalDateTime? = runCatching {
        when {
            s.endsWith("Z") -> Instant.parse(s).atZone(ZoneId.systemDefault()).toLocalDateTime()
            Regex("""[+-]\d{2}:\d{2}$""").containsMatchIn(s.substringAfter('T', "")) -> OffsetDateTime.parse(s).toLocalDateTime()
            else -> LocalDateTime.parse(s)
        }
    }.getOrNull()

    /** The SDK results are lists with one item per day. */
    private fun first(e: JsonElement?): JsonObject? = arr(e).firstNotNullOfOrNull { it.obj()?.takeIf { o -> o.size() > 0 } }

    private fun arr(e: JsonElement?): List<JsonElement> = when {
        e == null || e.isJsonNull -> emptyList()
        e.isJsonArray -> e.asJsonArray.toList()
        else -> listOf(e)
    }

    private fun JsonElement?.obj(): JsonObject? = if (this != null && isJsonObject) asJsonObject else null

    private fun JsonObject.obj(k: String): JsonObject? = get(k).obj()

    private fun JsonObject.arr(k: String): List<JsonElement> = (get(k) as? JsonArray)?.toList().orEmpty()

    private fun JsonObject.str(k: String): String? = get(k)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.num(k: String): Double? = get(k)?.asNumberOrNull()

    private fun JsonElement.asNumberOrNull(): Double? =
        if (isJsonPrimitive && asJsonPrimitive.isNumber) asDouble else null
}
