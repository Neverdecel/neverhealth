package nl.neverhealth.loop

import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Write a record as the app does (the laptop's envelope), with the SDK result as JSON text. */
fun LocalStore.raw(kind: String, key: String, json: String) {
    val f = File(File(dir, kind).apply { mkdirs() }, "$key.json")
    f.writeText("""{"kind":"$kind","key":"$key","source":"test","data":$json}""")
}

/** Protobuf, as the band writes it. */
object TestPb {
    private fun v(n: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var x = n
        while (true) {
            val b = (x and 0x7F).toInt()
            x = x ushr 7
            out.write(if (x != 0L) b or 0x80 else b)
            if (x == 0L) return out.toByteArray()
        }
    }

    fun msg(vararg fields: Pair<Int, Any>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((num, value) in fields) when (value) {
            is Int -> { out.write(v((num shl 3).toLong())); out.write(v(value.toLong())) }
            is ByteArray -> { out.write(v((num shl 3 or 2).toLong())); out.write(v(value.size.toLong())); out.write(value) }
            else -> error("type")
        }
        return out.toByteArray()
    }

    fun packed(xs: List<Int>) = xs.map { v(it.toLong()) }.fold(ByteArray(0)) { a, b -> a + b }

    fun dur(seconds: Int) = msg(1 to seconds / 3600, 2 to seconds % 3600 / 60, 3 to seconds % 60)

    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

    /** A ble_training record: one exercise, HR each second; 0 = no value; [offline] = an offline index range. */
    fun session(start: LocalDateTime, seconds: Int, hr: List<Int>, kcal: Int, avg: Int, max: Int, offline: Pair<Int, Int>? = null): String {
        val t = msg(
            1 to msg(1 to start.year, 2 to start.monthValue, 3 to start.dayOfMonth),
            2 to msg(1 to start.hour, 2 to start.minute, 3 to start.second, 4 to 0),
            4 to 60,
        )
        val summary = msg(1 to t, 5 to dur(seconds), 7 to kcal, 8 to msg(1 to avg, 2 to max))
        val base = msg(1 to t, 2 to dur(seconds), 3 to msg(1 to 83), 5 to kcal)
        val fields = mutableListOf<Pair<Int, Any>>(1 to dur(1), 2 to packed(hr))
        offline?.let { (a, b) -> fields.add(3 to msg(1 to a, 2 to b)) }
        val samples = msg(*fields.toTypedArray())
        return """{"reference":{"date":"${start.toLocalDate()}"},"sessionSummary":"${b64(summary)}",
            "exercises":[{"index":0,"exerciseSummary":"${b64(base)}","samples":"${b64(samples)}"}]}"""
    }
}

/**
 * A believable synthetic person for the screenshots: [nights] nights before [day] (for the normal range),
 * the night to [day], and [day] until [until], with one training. Deterministic. [lastNight] false: the band
 * did not give the sleep file of the night to [day] yet.
 */
fun LocalStore.synthetic(day: LocalDate, until: LocalDateTime, nights: Int = 20, lastNight: Boolean = true) {
    val rnd = Random(7)
    val time = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    fun night(date: LocalDate, hrv: Int, rri: Int, startMin: Int, lengthMin: Int) {
        val start = date.minusDays(1).atTime(23, 0).plusMinutes(startMin.toLong())
        val end = start.plusMinutes(lengthMin.toLong())
        val phases = StringBuilder()
        var t = 0
        var cycle = 0
        fun add(state: String, minutes: Int) {
            if (t >= lengthMin * 60) return
            if (phases.isNotEmpty()) phases.append(',')
            phases.append("""{"secondsFromSleepStart":$t,"state":"$state"}""")
            t += minutes * 60
        }
        add("WAKE", 1)
        while (t < lengthMin * 60) {
            add("NONREM12", 18 + rnd.nextInt(10))
            if (cycle < 3) add("NONREM3", 32 - cycle * 9 + rnd.nextInt(6))
            add("NONREM12", 10 + rnd.nextInt(8))
            add("REM", 12 + cycle * 6 + rnd.nextInt(6))
            if (rnd.nextInt(3) == 0) add("WAKE", 1 + rnd.nextInt(3))
            cycle++
        }
        raw("ble_sleep", "$date", """[{"date":"$date","result":{"sleepResultDate":"$date","sleepGoalMinutes":480,
            "sleepStartTime":"${start}:00+01:00","sleepEndTime":"${end}:00+01:00","sleepWakePhases":[$phases],
            "sleepSkinTemperatureResult":{"sleepSkinTemperatureCelsius":${34.2 + rnd.nextDouble(-0.3, 0.3)},"deviationFromBaseLine":-1000.0}}}]""")
        raw("ble_nightly_recharge", "$date", """[{"sleepResultDate":"$date","meanNightlyRecoveryRRI":$rri,
            "meanNightlyRecoveryRMSSD":$hrv,"meanNightlyRecoveryRespirationInterval":${4300 + rnd.nextInt(-200, 200)}}]""")
    }

    for (i in nights downTo 1) night(day.minusDays(i.toLong()), 46 + rnd.nextInt(-6, 7), 940 + rnd.nextInt(-40, 40), rnd.nextInt(-20, 40), 450 + rnd.nextInt(-40, 50))
    if (lastNight) night(day, 39, 905, 5, 475)

    // Heart rate every 5 minutes; the night dips, the day is higher, the training is per second.
    val training = day.atTime(8, 0)
    val trainingS = 35 * 60
    fun hrAt(t: LocalDateTime): Int {
        val h = t.hour + t.minute / 60.0
        val base = if (h < 6.5 || h >= 23.2) 56 + 5 * sin((h + 1) / 8 * PI) else 74 + 8 * sin((h - 7) / 16 * PI)
        return (base + rnd.nextDouble(-3.0, 3.0) + if (t.hour in 12..12) 6 else 0).roundToInt()
    }
    for (date in listOf(day.minusDays(1), day)) {
        val blocks = mutableListOf<String>()
        var t = date.atTime(0, 2, 16)
        val stop = if (date == day) until else date.atTime(23, 59)
        while (t.isBefore(stop)) {
            if (t.isBefore(training) || !t.isBefore(training.plusSeconds(trainingS.toLong()))) {
                blocks.add("""{"hrSamples":[${hrAt(t)}],"startTime":"${t.format(time)}","triggerType":"TRIGGER_TYPE_TIMED"}""")
            }
            t = t.plusMinutes(5)
        }
        raw("ble_hr247", "$date", """[{"date":"$date","samples":[${blocks.joinToString(",")}]}]""")
    }

    // The training: warm-up, intervals, cool-down.
    val hr = (0 until trainingS).map { s ->
        val m = s / 60.0
        val v = when {
            m < 6 -> 95 + m * 7
            m < 29 -> 138 + 18 * sin(m / 3.2 * PI).coerceAtLeast(-0.4) + (m - 6)
            else -> 150 - (m - 29) * 8
        }
        (v + rnd.nextDouble(-2.0, 2.0)).roundToInt()
    }
    raw("ble_training", "${day}_U-0-${day.toString().replace("-", "")}-E-080000-TSESS.BPB",
        TestPb.session(training, trainingS, hr, kcal = 386, avg = hr.average().roundToInt(), max = hr.max()))

    // Activity: classes and steps per minute from midnight until [until]. The day before has the same classes
    // until midnight, so Energy has enough samples at rest (docs/scores.md, "The physical load").
    fun activityOf(date: LocalDate, until: LocalDateTime): List<Int> {
        val classes = listOf(
            "00:00" to "SLEEP", "07:01" to "SEDENTARY", "07:25" to "LIGHT", "08:00" to "CONTINUOUS_VIGOROUS",
            "08:35" to "LIGHT", "09:05" to "SEDENTARY", "12:10" to "LIGHT", "12:50" to "SEDENTARY",
            "15:30" to "INTERMITTENT_MODERATE", "15:45" to "SEDENTARY", "17:05" to "CONTINUOUS_MODERATE", "17:30" to "LIGHT",
        ).filter { date.atTime(java.time.LocalTime.parse(it.first)).isBefore(until) }
        val minutes = java.time.Duration.between(date.atStartOfDay(), until).toMinutes().toInt()
        fun clsAt(m: Int) = classes.last { java.time.LocalTime.parse(it.first).let { lt -> lt.hour * 60 + lt.minute } <= m }.second
        val steps = (0 until minutes).map { m ->
            when (clsAt(m)) {
                "SLEEP" -> 0
                "SEDENTARY" -> if (rnd.nextInt(6) == 0) rnd.nextInt(5, 40) else 0
                "LIGHT" -> rnd.nextInt(20, 70)
                "CONTINUOUS_VIGOROUS" -> rnd.nextInt(60, 150)
                else -> rnd.nextInt(80, 120)
            }
        }
        // MET for each class, two samples each minute: a quiet day with one training (Load approximately 35).
        val met = (0 until minutes * 2).map { k ->
            when (clsAt(k / 2)) {
                "SLEEP" -> "0.9"
                "SEDENTARY" -> "1.2"
                "LIGHT" -> "2.2"
                "CONTINUOUS_VIGOROUS" -> "6.5"
                "CONTINUOUS_MODERATE" -> "4.0"
                else -> "3.5"
            }
        }
        val info = classes.joinToString(",") { """{"activityClass":"${it.second}","factor":1.0,"timeStamp":"${date}T${it.first}"}""" }
        raw("ble_activity_samples", "$date", """[{"polarActivitySamplesDataList":[{"startTime":"${date}T00:00",
            "metRecordingInterval":30,"stepRecordingInterval":60,"metSamples":[${met.joinToString(",")}],
            "stepSamples":[${steps.joinToString(",")}],"activityInfoList":[$info]}]}]""")
        return steps
    }
    val steps = activityOf(day, until)
    activityOf(day.minusDays(1), day.atStartOfDay())
    raw("ble_daily_summary", "$day", """[{"date":"$day","steps":${steps.sum()},"activityCalories":612,"trainingCalories":386,
        "bmrCalories":1365,"activityClassTimes":{"timeLightActivity":{"hours":2,"minutes":5},
        "timeContinuousModerateActivity":{"minutes":25},"timeIntermittentModerateActivity":{"minutes":15},
        "timeContinuousVigorousActivity":{"minutes":35},"timeSedentary":{"hours":7,"minutes":40}}}]""")
}

/** The synthetic days for the Energy screen (ScreenshotTest). */
enum class EnergyDay { CALM, HARD, BAD_NIGHT, EMPTY, NO_NIGHT, WALK, START_BELOW }

/**
 * The synthetic person with a different [day]: its movement, its heart rate and the last nights. The heart rate and
 * the MET have a sample each minute. [history]: the days before it with this data, at least 1; each third one has a
 * walk of 20 minutes.
 */
fun LocalStore.energyDay(kind: EnergyDay, day: LocalDate, until: LocalDateTime, history: Int = 1) {
    synthetic(day, until, 24, lastNight = kind != EnergyDay.NO_NIGHT)
    File(dir, "ble_training").deleteRecursively()
    val time = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    val rnd = Random(11)

    // Short nights with an HRV below the normal; the heart rate of the last one stays high until 02:30.
    val short = when (kind) { EnergyDay.BAD_NIGHT -> 1; EnergyDay.EMPTY -> 3; EnergyDay.START_BELOW -> 8; else -> 0 }
    // START_BELOW: nights of 3 hours, from 03:00.
    val (bed, stages) = if (kind == EnergyDay.START_BELOW) "03:00" to """{"secondsFromSleepStart":0,"state":"NONREM12"},
        {"secondsFromSleepStart":3600,"state":"NONREM3"}""" else "00:40" to """{"secondsFromSleepStart":0,"state":"NONREM12"},
        {"secondsFromSleepStart":5400,"state":"WAKE"},{"secondsFromSleepStart":7200,"state":"NONREM12"},
        {"secondsFromSleepStart":10800,"state":"NONREM3"},{"secondsFromSleepStart":13800,"state":"REM"},
        {"secondsFromSleepStart":16200,"state":"NONREM12"}"""
    for (i in 0 until short) {
        val date = day.minusDays(i.toLong())
        raw("ble_sleep", "$date", """[{"date":"$date","result":{"sleepResultDate":"$date","sleepGoalMinutes":480,
            "sleepStartTime":"${date}T$bed:00+01:00","sleepEndTime":"${date}T06:00:00+01:00","sleepWakePhases":[$stages]}}]""")
        raw("ble_nightly_recharge", "$date", """[{"sleepResultDate":"$date","meanNightlyRecoveryRRI":830,
            "meanNightlyRecoveryRMSSD":34,"meanNightlyRecoveryRespirationInterval":4200}]""")
    }

    /** The class, the MET and the heart rate at the hour [h]. The bike ride: the wrist moves little. */
    fun at(h: Double): Triple<String, Double, Int> = when {
        h < 1 && short > 0 -> Triple("SEDENTARY", 1.2, 72)
        h < 2.5 && short > 0 -> Triple("SLEEP", 0.9, 74)
        h < 7 -> if (kind == EnergyDay.NO_NIGHT) Triple("SEDENTARY", 1.0, 60) else Triple("SLEEP", 0.9, 56)
        kind == EnergyDay.WALK && h in 9.0..<11.0 -> Triple("CONTINUOUS_MODERATE", 5.0, 100)
        kind == EnergyDay.HARD && h in 8.0..<9.0 -> Triple("CONTINUOUS_MODERATE", 2.0, 138)
        kind == EnergyDay.HARD && h in 14.0..<15.5 -> Triple("CONTINUOUS_MODERATE", 4.8, 100)
        kind == EnergyDay.EMPTY && h in 9.0..<11.0 -> Triple("CONTINUOUS_VIGOROUS", 7.0, 148)
        kind == EnergyDay.BAD_NIGHT && h in 13.0..<13.5 -> Triple("CONTINUOUS_MODERATE", 4.5, 100)
        h in 12.0..<12.7 || h in 17.5..<18.2 -> Triple("LIGHT", 2.4, 84)
        else -> Triple("SEDENTARY", 1.2, 72)
    }
    for (date in (history downTo 0).map { day.minusDays(it.toLong()) }) {
        val minutes = java.time.Duration.between(date.atStartOfDay(), if (date == day) until else date.plusDays(1).atStartOfDay()).toMinutes().toInt()
        // The days before are calm, so the resting heart rate and the raised limit are those of the person.
        val walk = history > 1 && date.toEpochDay() % 3 == 0L
        fun of(m: Int) = when {
            date == day -> at(m / 60.0)
            m < 420 -> Triple("SLEEP", 0.9, 56)
            walk && m in 720 until 740 -> Triple("CONTINUOUS_MODERATE", 4.6, 96)
            else -> Triple("SEDENTARY", 1.2, 72)
        }
        val hr = (0 until minutes).joinToString(",") { m ->
            """{"hrSamples":[${of(m).third + rnd.nextInt(-3, 4)}],"startTime":"${date.atStartOfDay().plusMinutes(m.toLong()).format(time)}","triggerType":"TRIGGER_TYPE_TIMED"}"""
        }
        raw("ble_hr247", "$date", """[{"date":"$date","samples":[$hr]}]""")
        val classes = (0 until minutes).filter { it == 0 || of(it).first != of(it - 1).first }
            .joinToString(",") { """{"activityClass":"${of(it).first}","factor":1.0,"timeStamp":"${date.atStartOfDay().plusMinutes(it.toLong())}"}""" }
        raw("ble_activity_samples", "$date", """[{"polarActivitySamplesDataList":[{"startTime":"${date}T00:00",
            "metRecordingInterval":60,"stepRecordingInterval":60,"metSamples":[${(0 until minutes).joinToString(",") { "${of(it).second}" }}],
            "stepSamples":[${(0 until minutes).joinToString(",") { "0" }}],"activityInfoList":[$classes]}]}]""")
    }
}
