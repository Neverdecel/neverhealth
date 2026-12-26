package nl.neverhealth.loop

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.roundToInt

/**
 * The training mode without Android and without the Polar SDK, so the unit tests run on the laptop.
 * Design: docs/phone-app.md, "Training mode". The service (TrainingService.kt) feeds a [Recorder].
 */

/**
 * The two kinds of training. [gps]: the phone measures the speed.
 * [bandProfile]: the name of the SDK's sport profile for the exercise on the band. The SDK has no indoor
 * profile; the record keeps the real sport.
 */
enum class Sport(val label: String, val key: String, val gps: Boolean, val bandProfile: String) {
    RIDE("Ride", "ride", true, "CYCLING"),
    WORKOUT("Workout", "workout", false, "OTHER_OUTDOOR"),
    ;

    companion object {
        fun of(key: String?): Sport = entries.firstOrNull { it.key == key } ?: WORKOUT
    }
}

/**
 * Where the Loop sits during a training. For the upper arm, the app writes the wear location
 * to the band at the start, and the wrist again at the stop (docs/phone-app.md, "Live data").
 */
enum class Placement(val key: String, val label: String) {
    WRIST("wrist", "Wrist"),
    UPPER_ARM("upper_arm", "Upper arm"),
    ;

    companion object {
        fun of(key: String?): Placement = entries.firstOrNull { it.key == key } ?: WRIST
    }
}

/** One beat-to-beat interval of the band's PPI stream, without SDK classes. */
data class PpiBeat(val ms: Int, val errorMs: Int, val blocker: Boolean, val contact: Boolean)

/** Heart rate zones on the heart rate reserve (Karvonen): Z1 to Z5 start at 50, 60, 70, 80 and 90 %. */
data class Zones(val rest: Int, val max: Int) {
    /** The first bpm of Z1 to Z5. */
    val from: List<Int> = (0 until 5).map { (rest + (0.5 + it * 0.1) * (max - rest)).roundToInt() }

    /** 0 below Z1, else 1 to 5. */
    fun of(bpm: Int): Int = from.indexOfLast { bpm >= it } + 1

    companion object {
        /** The start values of docs/phone-app.md, when nothing else is known. */
        val DEFAULT = Zones(60, 190)

        /**
         * The heart rates of [body], and at least the measured peak of the newest score row. Thus new body data applies
         * before the first row of its day. [body]: the body data of today. [baseMax]: the highest maximum of Polar,
         * for a row from before peak_hr. Without heart rates in [body], the values of the row.
         */
        fun of(rows: Map<LocalDate, ScoreRow>, body: BodyValues?, baseMax: Double? = body?.maxHr): Zones {
            val row = rows.entries.filter { it.value.hrRest != null && it.value.hrMax != null }.maxByOrNull { it.key }?.value
            if (row != null) {
                val rest = (body?.restingHr ?: row.hrRest!!).roundToInt()
                val set = body?.maxHr?.roundToInt()?.takeIf { it > rest } ?: return Zones(row.hrRest!!.roundToInt(), row.hrMax!!.roundToInt())
                val peak = row.peakHr ?: row.hrMax!!.takeIf { baseMax != null && it > baseMax } ?: 0.0
                return Zones(rest, maxOf(set, peak.roundToInt()))
            }
            return body?.let(ScoreRows::physical)?.let { Zones(it.rest.roundToInt(), it.max.roundToInt()) } ?: DEFAULT
        }
    }
}

/** What the live screen shows, once each second. */
data class LiveView(
    val sport: Sport,
    val zones: Zones,
    val elapsedS: Int,
    /** Null while no heart rate came in the last [Recorder.HR_FRESH_MS]. */
    val hr: Int?,
    val zone: Int,
    val hrAvg: Int?,
    val hrMax: Int?,
    /** Seconds in Z1 to Z5. */
    val zoneS: List<Int>,
    /** The heart rate of the last [Recorder.RECENT_S] seconds, oldest first, null where there was none. */
    val recent: List<Int?>,
    /** Null while no GPS speed came in the last [Recorder.SPEED_FRESH_MS]. */
    val kmh: Double?,
    val distanceM: Double,
    /** The mean speed of the moving seconds (from [Recorder.MOVING_KMH]). */
    val kmhAvg: Double?,
    val gpsAllowed: Boolean = true,
    /** The Loop is connecting or connecting again; null when the heart rate streams. */
    val band: String? = null,
    /** The live skin temperature; null while none came in the last [Recorder.SKIN_FRESH_MS]. */
    val skinC: Double? = null,
    val placement: Placement = Placement.WRIST,
)

/**
 * The recording of one training: one sample each second, with the newest heart rate and GPS speed.
 * Of GPS, only the speed comes in. The phone never keeps a position. The
 * distance is the speed over time, thus GPS noise in the position does not add distance.
 *
 * Each sample also goes to [journal], one line each, so a training survives when Android stops the app.
 * [fromJournal] reads the lines back.
 */
class Recorder(
    val sport: Sport,
    val start: LocalDateTime,
    val zones: Zones,
    /** The monotonic clock (ms) at [start]. */
    private val startMs: Long,
    private val journal: ((String) -> Unit)? = null,
    val placement: Placement = Placement.WRIST,
) {
    private var hr: Int? = null
    private var hrAtMs = Long.MIN_VALUE
    private var kmh: Double? = null
    private var kmhAtMs = Long.MIN_VALUE
    private var fixMs: Long? = null
    private var fixMps = 0.0
    private var distanceM = 0.0
    private var altSmooth: Double? = null
    private var altLow = 0.0
    private var altHigh = 0.0
    private var climbing = false
    private var climbM: Double? = null
    private var skin: Double? = null
    private var skinAtMs = Long.MIN_VALUE

    val hrs = mutableListOf<Int?>()
    val speeds = mutableListOf<Double?>()
    val dists = mutableListOf<Double>()
    val climbs = mutableListOf<Double?>()
    val rr = mutableListOf<Int>()
    /** The live skin temperature of each second, null where none was fresh. */
    val skins = mutableListOf<Double?>()
    /** The PPI beats, with the time of each beat in ms after the start (see [onPpi]). */
    val ppiT = mutableListOf<Long>()
    val ppi = mutableListOf<PpiBeat>()
    var bandExercise = false
        set(v) {
            if (v && !field) journal?.invoke("""{"band":true}""")
            field = v
        }

    init {
        journal?.invoke(JsonObject().apply {
            addProperty("sport", sport.key)
            addProperty("start", start.toString())
            addProperty("rest", zones.rest)
            addProperty("max", zones.max)
            addProperty("placement", placement.key)
        }.toString())
    }

    /** One heart rate sample of the band, with its beat-to-beat intervals. */
    fun onHr(nowMs: Long, bpm: Int, rrsMs: List<Int>) {
        if (bpm in 25..250) {
            hr = bpm
            hrAtMs = nowMs
        }
        val good = rrsMs.filter { it in 250..2500 }
        if (good.isNotEmpty()) {
            rr.addAll(good)
            journal?.invoke("""{"rr":${good.joinToString(",", "[", "]")}}""")
        }
    }

    /**
     * The beats of one PPI message. The last beat arrived at [nowMs]; each earlier beat ends one interval before
     * the next one. The record keeps every beat, also a beat with the blocker bit (docs/phone-app.md, "Live data").
     */
    fun onPpi(nowMs: Long, beats: List<PpiBeat>) {
        val good = beats.filter { it.ms > 0 }
        if (good.isEmpty()) return
        var t = nowMs - startMs
        val times = LongArray(good.size)
        for (i in good.indices.reversed()) {
            times[i] = t
            t -= good[i].ms
        }
        ppiT.addAll(times.toList())
        ppi.addAll(good)
        journal?.invoke(JsonObject().apply {
            add("ppi", JsonArray().apply {
                good.forEachIndexed { i, b ->
                    add(JsonArray().apply {
                        add(times[i]); add(b.ms); add(b.errorMs); add(if (b.blocker) 1 else 0); add(if (b.contact) 1 else 0)
                    })
                }
            })
        }.toString())
    }

    /** The live skin temperature of the band, in °C. */
    fun onSkin(nowMs: Long, celsius: Double) {
        if (celsius in 15.0..45.0) {
            skin = celsius
            skinAtMs = nowMs
        }
    }

    /**
     * The Doppler speed of one GPS fix. A fix with a poor speed accuracy is ignored. The distance grows
     * by the mean speed of two fixes times the time between them; a gap above [MAX_FIX_GAP_MS] adds no
     * distance (tunnel, lost fix).
     */
    fun onSpeed(fixAtMs: Long, mps: Double, accuracyMps: Double? = null) {
        if (accuracyMps != null && accuracyMps > MAX_SPEED_ERROR_MPS) return
        val v = if (mps < STILL_MPS) 0.0 else mps
        val last = fixMs
        if (last != null && fixAtMs > last && fixAtMs - last <= MAX_FIX_GAP_MS) {
            distanceM += (fixMps + v) / 2 * (fixAtMs - last) / 1000.0
        }
        if (last == null || fixAtMs > last) {
            fixMs = fixAtMs
            fixMps = v
        }
        kmh = v * 3.6
        kmhAtMs = fixAtMs
    }

    /**
     * Altitude from the barometer. Only the climb is kept. The altitude is smoothed. A rise counts from the
     * lowest point before it, when it is more than [CLIMB_STEP_M]; then each new high counts, until a
     * descent of more than [CLIMB_STEP_M]. Noise smaller than the step adds nothing.
     */
    fun onAltitude(m: Double) {
        val first = altSmooth == null
        val s = altSmooth?.let { it + 0.2 * (m - it) } ?: m
        altSmooth = s
        val climb = climbM ?: 0.0
        when {
            first -> { altLow = s; altHigh = s; climbM = 0.0 }
            climbing && s > altHigh -> { climbM = climb + (s - altHigh); altHigh = s }
            climbing && s < altHigh - CLIMB_STEP_M -> { climbing = false; altLow = s }
            !climbing && s < altLow -> altLow = s
            !climbing && s > altLow + CLIMB_STEP_M -> { climbing = true; climbM = climb + (s - altLow); altHigh = s }
        }
    }

    /**
     * Add the samples up to [nowMs], one for each whole second since the start. A late tick adds the missing
     * seconds; each sample holds the newest value that was fresh at the time of its own second.
     */
    fun tick(nowMs: Long, gpsAllowed: Boolean = true, band: String? = null): LiveView {
        val elapsed = ((nowMs - startMs) / 1000).toInt()
        while (hrs.size <= elapsed) {
            val at = startMs + hrs.size * 1000L
            val h = hr?.takeIf { at - hrAtMs <= HR_FRESH_MS }
            val k = kmh?.takeIf { at - kmhAtMs <= SPEED_FRESH_MS }
            val c = skin?.takeIf { at - skinAtMs <= SKIN_FRESH_MS }?.let(::round2)
            hrs.add(h)
            speeds.add(k)
            dists.add(distanceM)
            climbs.add(climbM)
            skins.add(c)
            journal?.invoke(JsonArray().apply {
                if (h != null) add(h) else add(JsonNull.INSTANCE)
                if (k != null) add(round1(k)) else add(JsonNull.INSTANCE)
                add(round1(distanceM))
                climbM?.let { add(round1(it)) } ?: add(JsonNull.INSTANCE)
                if (c != null) add(c) else add(JsonNull.INSTANCE)
            }.toString())
        }
        return view(gpsAllowed, band)
    }

    fun view(gpsAllowed: Boolean = true, band: String? = null): LiveView {
        val s = Summary.of(hrs, speeds, dists, climbs, zones)
        val now = hrs.lastOrNull()
        return LiveView(
            sport = sport, zones = zones, elapsedS = hrs.size, hr = now, zone = now?.let(zones::of) ?: 0,
            hrAvg = s.hrAvg, hrMax = s.hrMax, zoneS = s.zoneS,
            recent = hrs.takeLast(RECENT_S).let { List(RECENT_S - it.size) { null } + it },
            kmh = speeds.lastOrNull(), distanceM = s.distanceM, kmhAvg = s.kmhAvg,
            gpsAllowed = gpsAllowed, band = band, skinC = skins.lastOrNull(), placement = placement,
        )
    }

    /** The record `phone_training` (key: the start time). Format: docs/phone-app.md, "Training mode". */
    fun record(app: String): JsonObject {
        val s = Summary.of(hrs, speeds, dists, climbs, zones)
        return JsonObject().apply {
            addProperty("sport", sport.key)
            addProperty("start", start.toString())
            addProperty("end", start.plusSeconds(hrs.size.toLong()).toString())
            addProperty("duration_s", hrs.size)
            addProperty("band_exercise", bandExercise)
            addProperty("placement", placement.key)
            addProperty("app", app)
            add("zones", JsonObject().apply {
                addProperty("rest", zones.rest)
                addProperty("max", zones.max)
                add("from_bpm", JsonArray().apply { zones.from.forEach(::add) })
            })
            s.hrAvg?.let { addProperty("hr_avg", it) }
            s.hrMax?.let { addProperty("hr_max", it) }
            add("zone_s", JsonArray().apply { s.zoneS.forEach(::add) })
            if (sport.gps) {
                addProperty("distance_m", round1(s.distanceM))
                addProperty("moving_s", s.movingS)
                s.kmhAvg?.let { addProperty("speed_avg_kmh", round1(it)) }
                s.kmhMax?.let { addProperty("speed_max_kmh", round1(it)) }
                s.climbM?.let { addProperty("climb_m", round1(it)) }
            }
            addProperty("interval_s", 1)
            add("hr", array(hrs))
            if (sport.gps) {
                add("speed_kmh", array(speeds.map { it?.let(::round1) }))
                add("distance_cum_m", array(dists.map(::round1)))
            }
            add("rr_ms", JsonArray().apply { rr.forEach(::add) })
            if (skins.any { it != null }) add("skin_c", array(skins))
            if (ppi.isNotEmpty()) add("ppi", JsonObject().apply {
                add("t_ms", JsonArray().apply { ppiT.forEach(::add) })
                add("ms", JsonArray().apply { ppi.forEach { add(it.ms) } })
                add("error_ms", JsonArray().apply { ppi.forEach { add(it.errorMs) } })
                add("blocker", JsonArray().apply { ppi.forEach { add(if (it.blocker) 1 else 0) } })
                add("contact", JsonArray().apply { ppi.forEach { add(if (it.contact) 1 else 0) } })
            })
        }
    }

    companion object {
        const val HR_FRESH_MS = 5_000L
        const val SPEED_FRESH_MS = 3_000L
        /** The skin temperature streams once each second; a gap of some seconds keeps the last value. */
        const val SKIN_FRESH_MS = 10_000L
        const val MAX_FIX_GAP_MS = 10_000L
        /** Below this speed (2.5 km/h) the phone stands still; GPS noise is no movement. */
        const val STILL_MPS = 0.7
        const val MAX_SPEED_ERROR_MPS = 2.0
        /** From this speed a second counts as moving time. */
        const val MOVING_KMH = 3.0
        const val CLIMB_STEP_M = 3.0
        const val RECENT_S = 300

        /**
         * Rebuild a recording from the journal lines, after Android stopped the app. Null without a start line. Throws
         * [NoMemory]: the caller must not delete the journal then.
         */
        fun fromJournal(lines: List<String>): Recorder? {
            val head = lines.firstOrNull()?.let { readOrDamaged { JsonParser.parseString(it).asJsonObject }.getOrNull() } ?: return null
            val start = head.get("start")?.asString?.let(LocalDateTime::parse) ?: return null
            val r = Recorder(
                Sport.of(head.get("sport")?.asString), start, Zones(head.get("rest").asInt, head.get("max").asInt), 0L,
                placement = Placement.of(head.get("placement")?.takeIf { it.isJsonPrimitive }?.asString),
            )
            for (line in lines.drop(1)) {
                val e = readOrDamaged { JsonParser.parseString(line) }.getOrNull() ?: continue
                when {
                    e.isJsonArray -> {
                        val a = e.asJsonArray
                        r.hrs.add(a.getOrNull(0)?.asInt)
                        r.speeds.add(a.getOrNull(1)?.asDouble)
                        r.dists.add(a.getOrNull(2)?.asDouble ?: r.dists.lastOrNull() ?: 0.0)
                        r.climbs.add(a.getOrNull(3)?.asDouble)
                        r.skins.add(a.getOrNull(4)?.asDouble)
                    }
                    e.isJsonObject && e.asJsonObject.has("rr") -> e.asJsonObject.getAsJsonArray("rr").forEach { r.rr.add(it.asInt) }
                    e.isJsonObject && e.asJsonObject.has("ppi") -> e.asJsonObject.getAsJsonArray("ppi").forEach {
                        val b = it.asJsonArray
                        r.ppiT.add(b[0].asLong)
                        r.ppi.add(PpiBeat(b[1].asInt, b[2].asInt, b[3].asInt == 1, b[4].asInt == 1))
                    }
                    e.isJsonObject && e.asJsonObject.has("band") -> r.bandExercise = true
                }
            }
            return r
        }

        private fun JsonArray.getOrNull(i: Int): JsonElement? = if (i < size()) get(i).takeIf { !it.isJsonNull } else null

        private fun <T : Number> array(xs: List<T?>) = JsonArray().apply { xs.forEach { if (it != null) add(it) else add(JsonNull.INSTANCE) } }
    }
}

private fun round1(x: Double) = (x * 10).roundToInt() / 10.0

private fun round2(x: Double) = (x * 100).roundToInt() / 100.0

/** The totals of a recording; the live screen and the record use the same numbers. */
data class Summary(
    val hrAvg: Int?,
    val hrMax: Int?,
    val zoneS: List<Int>,
    val distanceM: Double,
    val movingS: Int,
    val kmhAvg: Double?,
    val kmhMax: Double?,
    val climbM: Double?,
) {
    companion object {
        fun of(hrs: List<Int?>, speeds: List<Double?>, dists: List<Double>, climbs: List<Double?>, zones: Zones): Summary {
            val hr = hrs.filterNotNull()
            val zoneS = IntArray(5)
            for (h in hr) zones.of(h).takeIf { it > 0 }?.let { zoneS[it - 1]++ }
            val moving = speeds.filterNotNull().filter { it >= Recorder.MOVING_KMH }
            val distance = dists.lastOrNull() ?: 0.0
            return Summary(
                hrAvg = hr.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
                hrMax = hr.maxOrNull(),
                zoneS = zoneS.toList(),
                distanceM = distance,
                movingS = moving.size,
                kmhAvg = moving.takeIf { it.isNotEmpty() }?.average(),
                kmhMax = speeds.filterNotNull().maxOrNull(),
                climbM = climbs.lastOrNull { it != null },
            )
        }
    }
}

/** A phone recording, read back from the local copy (kind [KIND]). */
data class PhoneTraining(
    val start: LocalDateTime,
    val sport: Sport,
    val durationS: Long,
    val bandExercise: Boolean,
    val hrAvg: Int?,
    val hrMax: Int?,
    val distanceM: Double?,
    val kmhAvg: Double?,
    val hr: List<HrPoint>,
) {
    val end: LocalDateTime get() = start.plusSeconds(durationS)

    /** As a training for the scores (heart rate each second). */
    fun toTraining() = Training(start, durationS, hrAvg, hrMax, null, hr)

    companion object {
        const val KIND = "phone_training"
        const val SOURCE = "neverhealth-app"

        fun key(start: LocalDateTime): String = Records.safeKey(start.toString())

        fun parse(data: JsonElement?): PhoneTraining? {
            val o = data.obj() ?: return null
            val start = o.str("start")?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() } ?: return null
            val step = o.num("interval_s")?.takeIf { it > 0 } ?: 1.0
            val hr = o.arr("hr").mapIndexedNotNull { i, v ->
                v.asNumberOrNull()?.toFloat()?.takeIf { it > 0 }?.let { HrPoint(start.plusNanos((i * step * 1e9).toLong()), it) }
            }
            return PhoneTraining(
                start = start,
                sport = Sport.of(o.str("sport")),
                durationS = o.num("duration_s")?.toLong() ?: 0L,
                bandExercise = o.get("band_exercise")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                hrAvg = o.num("hr_avg")?.toInt(),
                hrMax = o.num("hr_max")?.toInt(),
                distanceM = o.num("distance_m"),
                kmhAvg = o.num("speed_avg_kmh"),
                hr = hr,
            )
        }
    }
}

private fun JsonElement?.obj(): JsonObject? = if (this != null && isJsonObject) asJsonObject else null

private fun JsonObject.str(k: String): String? = get(k)?.takeIf { it.isJsonPrimitive }?.asString

private fun JsonObject.num(k: String): Double? = get(k)?.asNumberOrNull()

private fun JsonObject.arr(k: String): List<JsonElement> = (get(k) as? JsonArray)?.toList().orEmpty()

private fun JsonElement.asNumberOrNull(): Double? =
    if (isJsonPrimitive && asJsonPrimitive.isNumber) asDouble else null
