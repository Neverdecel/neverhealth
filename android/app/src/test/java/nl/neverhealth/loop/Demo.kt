package nl.neverhealth.loop

import androidx.compose.runtime.Composable
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * One invented person for the images of the README and docs/features.md (ShowcaseTest). Nothing here comes from a
 * measurement. The class writes only band records and phone recordings. The app code calculates each score from them,
 * thus the values agree between the screens. Deterministic: the same code gives the same person.
 *
 * The person works at a desk, rides a bike on Tuesday and Sunday, and does a workout on Thursday. They go to bed later
 * on Friday and Saturday. A hard training or a late night gives a lower HRV and a higher heart rate in the next night.
 */
class Demo(private val store: LocalStore, private val day: LocalDate, private val until: LocalDateTime, private val days: Int = 58) {
    companion object {
        val FTU = Ftu("FEMALE", "1990-01-01", 172f, 66f, maxHr = 186, restingHr = 58, vo2Max = 44,
            trainingBackground = 20, typicalDay = "MOSTLY_SITTING", sleepGoalMinutes = 480)
        val ZONES = Zones(FTU.restingHr, FTU.maxHr)
        /** The ride of the last day: the live screen, the Load screen and the Training tab show the same one. */
        val RIDE_START: LocalTime = LocalTime.of(16, 10)
        private const val RIDE_S = 58 * 60 + 24
        private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        /** The dates with beat-to-beat data: sufficient for the calm level of "Stress while still". */
        private const val PPI_DAYS = 4L
    }

    private class NightPlan(val start: LocalDateTime, val end: LocalDateTime, val hrv: Int, val low: Double, val settleMin: Double,
        val skin: Double, val breathing: Double)

    private class Minute(val cls: String, val met: Double, val steps: Int, val hr: Double)

    private val first = day.minusDays(days - 1L)
    private val dates = (0 until days).map { first.plusDays(it.toLong()) }

    private fun random(date: LocalDate, salt: Int) = Random(date.toEpochDay() * 31 + salt)

    // ── Trainings ───────────────────────────────────────────────────────────

    private class Plan(val sport: Sport, val start: LocalDateTime, val seconds: Int, val seed: Int)

    private fun plan(date: LocalDate): Plan? {
        val rnd = random(date, 1)
        if (date == day) return Plan(Sport.RIDE, date.atTime(RIDE_START), RIDE_S, 7)
        if (rnd.nextInt(6) == 0) return null // sometimes there is no time
        return when (date.dayOfWeek) {
            DayOfWeek.TUESDAY -> Plan(Sport.RIDE, date.atTime(RIDE_START).plusMinutes(rnd.nextLong(0, 30)), rnd.nextInt(45, 62) * 60, rnd.nextInt())
            DayOfWeek.THURSDAY -> Plan(Sport.WORKOUT, date.atTime(17, 30).plusMinutes(rnd.nextLong(0, 20)), rnd.nextInt(35, 50) * 60, rnd.nextInt())
            DayOfWeek.SUNDAY -> Plan(Sport.RIDE, date.atTime(10, 15).plusMinutes(rnd.nextLong(0, 40)), rnd.nextInt(80, 125) * 60, rnd.nextInt())
            else -> null
        }
    }

    /** A recording of the training mode, second by second, up to [seconds]. */
    private fun record(p: Plan, seconds: Int = p.seconds): Recorder {
        val rnd = Random(p.seed)
        val r = Recorder(p.sport, p.start, ZONES, startMs = 0)
        for (t in 0 until seconds) {
            val warm = minOf(1.0, t / 420.0)
            val cool = ((p.seconds - t) / 300.0).coerceIn(0.4, 1.0)
            r.onSkin(t * 1_000L, 32.8 - 2.6 * minOf(1.0, t / 1200.0) + 0.1 * sin(t / 200.0))
            val hr = if (p.sport.gps) 92 + (44 + 13 * sin(t / 260.0) + 5 * sin(t / 61.0)) * warm * cool
                else 88 + (36 + 22 * sin(t / 95.0)) * warm * cool
            r.onHr(t * 1_000L, (hr + rnd.nextDouble(-1.2, 1.2)).roundToInt(), emptyList())
            if (p.sport.gps) {
                val stop = t % 1130 in 610..640 // a traffic light
                r.onSpeed(t * 1_000L, if (stop) 0.0 else (7.1 + 0.9 * sin(t / 170.0) + rnd.nextDouble(-0.2, 0.2)) * maxOf(0.4, warm))
                r.onAltitude(4.0 + 9 * sin(t / 400.0))
            }
            r.tick(t * 1_000L)
        }
        return r
    }

    /** The live screen of the ride of the last day, [seconds] after its start. */
    fun live(seconds: Int): LiveView = record(plan(day)!!, seconds).view()

    // ── Nights ──────────────────────────────────────────────────────────────

    /** The night to [date], from the day before it. */
    private fun nightPlan(date: LocalDate): NightPlan {
        val rnd = random(date, 2)
        val before = date.minusDays(1)
        val weekend = before.dayOfWeek == DayOfWeek.FRIDAY || before.dayOfWeek == DayOfWeek.SATURDAY
        val late = weekend && rnd.nextInt(3) == 0
        val hard = plan(before)?.let { it.seconds > 75 * 60 } ?: false
        val last = date == day
        val bed = when {
            last -> 6L
            late -> rnd.nextLong(95, 140)
            weekend -> rnd.nextLong(30, 65)
            else -> rnd.nextLong(-15, 30)
        }
        val length = when {
            last -> 474L
            late -> rnd.nextLong(395, 430)
            weekend -> rnd.nextLong(470, 520)
            else -> rnd.nextLong(395, 488)
        }
        val start = before.atTime(23, 0).plusMinutes(bed)
        val strain = (if (late) 1.0 else 0.0) + (if (hard) 0.7 else 0.0)
        val wave = sin(date.toEpochDay() / 6.0) // some better and some worse weeks
        val hrv = if (last) 56 else (51 + 3 * wave - 8 * strain + rnd.nextDouble(-4.0, 4.0)).roundToInt()
        val low = if (last) 53.2 else 54.0 - wave + 3.5 * strain + rnd.nextDouble(-1.0, 1.0)
        return NightPlan(start, start.plusMinutes(length), hrv, low, settleMin = if (last) 34.0 else 32 + 45 * strain + rnd.nextDouble(0.0, 14.0),
            skin = 34.3 + 0.12 * strain + rnd.nextDouble(-0.12, 0.12), breathing = 14.2 + 0.3 * strain + rnd.nextDouble(-0.25, 0.25))
    }

    private val nights = dates.plus(day.plusDays(1)).associateWith(::nightPlan)

    /** The heart rate asleep: high at the start, then down to the level of the night, and up before the wake-up. */
    private fun asleepHr(n: NightPlan, t: LocalDateTime): Double {
        val m = Duration.between(n.start, t).toMinutes().toDouble()
        val left = Duration.between(t, n.end).toMinutes()
        return n.low + 9 * exp(-m / n.settleMin) + 1.6 * sin(m / 46 * PI) + if (left < 45) (45 - left) * 0.08 else 0.0
    }

    /** Sleep in cycles of approximately 90 minutes: deep sleep in the first ones, more REM in the last ones. */
    private fun sleepRecord(date: LocalDate) {
        val n = nights.getValue(date)
        val rnd = random(date, 3)
        val length = Duration.between(n.start, n.end).toMinutes().toInt()
        val phases = mutableListOf<Pair<Int, String>>()
        var t = 0
        fun add(state: String, minutes: Int) {
            if (t < length) phases.add(t to state)
            t += minutes
        }
        add("WAKE", 3 + rnd.nextInt(5))
        var cycle = 0
        while (t < length) {
            add("NONREM12", 15 + rnd.nextInt(10))
            val deep = listOf(34, 24, 12, 0, 0, 0)[minOf(cycle, 5)]
            if (deep > 0) add("NONREM3", deep + rnd.nextInt(-4, 5))
            if (rnd.nextInt(3) > 0) add("WAKE", 1 + rnd.nextInt(5))
            add("NONREM12", 18 + rnd.nextInt(12))
            add("REM", 9 + minOf(cycle, 4) * 5 + rnd.nextInt(5))
            if (rnd.nextInt(2) == 0) add("WAKE", 2 + rnd.nextInt(6))
            cycle++
        }
        store.raw("ble_sleep", "$date", """[{"date":"$date","result":{"sleepResultDate":"$date","sleepGoalMinutes":480,
            "sleepStartTime":"${n.start}:00+01:00","sleepEndTime":"${n.end}:00+01:00",
            "sleepWakePhases":[${phases.joinToString(",") { """{"secondsFromSleepStart":${it.first * 60},"state":"${it.second}"}""" }}],
            "sleepSkinTemperatureResult":{"sleepSkinTemperatureCelsius":${n.skin},"deviationFromBaseLine":-1000.0}}}]""")
        // The band measures the first 4 hours: the mean here comes from the same heart rate curve.
        val hr = (0 until 240 step 5).map { asleepHr(n, n.start.plusMinutes(it.toLong())) }.average()
        store.raw("ble_nightly_recharge", "$date", """[{"sleepResultDate":"$date","meanNightlyRecoveryRRI":${(60000 / hr).roundToInt()},
            "meanNightlyRecoveryRMSSD":${n.hrv},"meanNightlyRecoveryRespirationInterval":${(60000 / n.breathing).roundToInt()}}]""")
    }

    // ── Days ────────────────────────────────────────────────────────────────

    /** The busy morning of the last day: awake and still, with a faster heart rate and a lower HRV. */
    private fun tense(t: LocalDateTime) = t.toLocalDate() == day && t.hour == 10 && t.minute in 5..49

    /** The minutes of [date], from 00:00 to [end]. */
    private fun minutes(date: LocalDate, end: LocalDateTime): List<Minute> {
        val rnd = random(date, 4)
        val night = nights.getValue(date)
        val next = nights.getValue(date.plusDays(1))
        val weekend = date.dayOfWeek >= DayOfWeek.SATURDAY
        val wake = Duration.between(date.atStartOfDay(), night.end).toMinutes().toInt()
        val kinds = Array(1440) { "SEDENTARY" }
        fun put(from: Int, length: Int, kind: String) { for (m in from until minOf(1440, from + length)) kinds[m] = kind }
        put(wake + 5, 35, "LIGHT")
        for (h in 9..21) if (rnd.nextInt(3) > 0) put(h * 60 + rnd.nextInt(50), rnd.nextInt(4, 12), "LIGHT")
        if (weekend) {
            put(13 * 60 + rnd.nextInt(60), rnd.nextInt(60, 100), "LIGHT")
            put(15 * 60 + rnd.nextInt(60), rnd.nextInt(30, 60), "CONTINUOUS_MODERATE")
        } else {
            put(8 * 60 + 15 + rnd.nextInt(10), rnd.nextInt(16, 24), "CONTINUOUS_MODERATE")
            put(12 * 60 + 25 + rnd.nextInt(15), rnd.nextInt(18, 30), "CONTINUOUS_MODERATE")
        }
        put(18 * 60 + 15 + rnd.nextInt(10), rnd.nextInt(35, 50), "LIGHT")
        val training = plan(date)
        val trainingFrom = training?.let { it.start.toLocalTime().toSecondOfDay() / 60 }
        val trainingTo = training?.let { trainingFrom!! + it.seconds / 60 }
        if (training != null) put(trainingFrom!!, trainingTo!! - trainingFrom, if (training.sport.gps) "CONTINUOUS_MODERATE" else "CONTINUOUS_VIGOROUS")
        val count = Duration.between(date.atStartOfDay(), end).toMinutes().toInt()
        return (0 until count).map { m ->
            val t = date.atStartOfDay().plusMinutes(m.toLong())
            val asleep = t.isBefore(night.end) && !t.isBefore(night.start) || !t.isBefore(next.start)
            val still = 66 + 2.5 * sin(m / 75.0) + rnd.nextDouble(-2.0, 2.0)
            // After a training, the heart rate comes down slowly.
            val after = if (trainingTo != null && m >= trainingTo) 16 * exp(-(m - trainingTo) / 22.0) else 0.0
            when {
                asleep -> Minute("SLEEP", 0.9, 0, asleepHr(if (t.isBefore(night.end)) night else next, t) + rnd.nextDouble(-0.8, 0.8))
                training != null && m in trainingFrom!! until trainingTo!! ->
                    if (training.sport.gps) Minute(kinds[m], 3.2, 0, 0.0) else Minute(kinds[m], 6.2, rnd.nextInt(10, 60), 0.0)
                kinds[m] == "CONTINUOUS_MODERATE" -> Minute(kinds[m], 4.3, rnd.nextInt(104, 122), 101 + rnd.nextDouble(-4.0, 4.0))
                kinds[m] == "LIGHT" -> Minute("LIGHT", 2.1, rnd.nextInt(8, 45), 77 + rnd.nextDouble(-4.0, 4.0) + after)
                tense(t) -> Minute("SEDENTARY", 1.3, 0, 74 + rnd.nextDouble(-1.0, 1.0))
                else -> Minute("SEDENTARY", 1.3, if (rnd.nextInt(9) == 0) rnd.nextInt(4, 16) else 0, still + after)
            }
        }
    }

    private fun dayRecords(date: LocalDate) {
        val end = if (date == day) until else date.plusDays(1).atStartOfDay()
        val minutes = minutes(date, end)
        val training = plan(date)?.takeIf { it.start.isBefore(end) }
        val start = date.atStartOfDay()
        // The 24/7 heart rate: a sample each 5 minutes, with a gap during a training.
        val hr = (2 until minutes.size step 5).filter { minutes[it].hr > 0 }.joinToString(",") {
            """{"hrSamples":[${minutes[it].hr.roundToInt()}],"startTime":"${start.plusMinutes(it.toLong()).format(TIME)}","triggerType":"TRIGGER_TYPE_TIMED"}"""
        }
        store.raw("ble_hr247", "$date", """[{"date":"$date","samples":[$hr]}]""")
        val classes = minutes.indices.filter { it == 0 || minutes[it].cls != minutes[it - 1].cls }
            .joinToString(",") { """{"activityClass":"${minutes[it].cls}","factor":1.0,"timeStamp":"${start.plusMinutes(it.toLong())}"}""" }
        store.raw("ble_activity_samples", "$date", """[{"polarActivitySamplesDataList":[{"startTime":"${date}T00:00",
            "metRecordingInterval":30,"stepRecordingInterval":60,"metSamples":[${minutes.joinToString(",") { "${it.met},${it.met}" }}],
            "stepSamples":[${minutes.joinToString(",") { "${it.steps}" }}],"activityInfoList":[$classes]}]}]""")
        // The day totals are the sums of the same minutes.
        fun time(cls: String) = minutes.count { it.cls == cls }.let { """{"hours":${it / 60},"minutes":${it % 60}}""" }
        store.raw("ble_daily_summary", "$date", """[{"date":"$date","steps":${minutes.sumOf { it.steps }},
            "activityClassTimes":{"timeLightActivity":${time("LIGHT")},"timeContinuousModerateActivity":${time("CONTINUOUS_MODERATE")},
            "timeContinuousVigorousActivity":${time("CONTINUOUS_VIGOROUS")},"timeSedentary":${time("SEDENTARY")}}}]""")
        if (training != null) store.raw(PhoneTraining.KIND, PhoneTraining.key(training.start), record(training).record("demo").toString())
        if (date.isAfter(day.minusDays(PPI_DAYS))) beats(date, minutes)
    }

    /** The beat-to-beat intervals of the still hours, with the heart rate of the same minutes. */
    private fun beats(date: LocalDate, minutes: List<Minute>) {
        val rnd = random(date, 5)
        val items = (8 until 24).mapNotNull { h ->
            val hour = minutes.drop(h * 60).take(60)
            if (hour.size < 60 || hour.any { it.hr == 0.0 || it.cls == "SLEEP" }) return@mapNotNull null
            val start = date.atTime(h, 0)
            val values = mutableListOf<Int>()
            var ms = 0
            while (ms < 3_600_000) {
                val t = start.plusSeconds(ms / 1000L)
                val sd = (if (tense(t)) 22 else 44) / 1.414
                val v = (60000 / hour[ms / 60_000].hr + rnd.nextDouble(-1.73, 1.73) * sd).roundToInt()
                values.add(v)
                ms += v
            }
            """{"date":"$date","samples":{"startTime":"${start.format(TIME)}","triggerType":"TRIGGER_TYPE_AUTOMATIC","ppiValueList":$values,
                "ppiErrorEstimateList":${values.map { 8 }},"statusList":${values.map { STATUS }}}}"""
        }
        store.raw("ble_ppi247", "$date", "[${items.joinToString(",")}]")
    }

    private val STATUS = """{"skinContact":"SKIN_CONTACT_DETECTED","movement":"NO_MOVING_DETECTED","intervalStatus":"INTERVAL_IS_ONLINE"}"""

    fun write() {
        for (date in dates) {
            sleepRecord(date)
            dayRecords(date)
        }
    }

    /** The newest heart rate up to [now], for the live card. */
    fun lastHr(): Int = Days.hr247(store, day).last().bpm.roundToInt()

    /** The newest recording, as the Training tab reads it. */
    fun lastTraining(): PhoneTraining = PhoneTraining.parse(store.data(PhoneTraining.KIND, store.keys(PhoneTraining.KIND).last()))!!

    fun time(t: LocalDateTime): String = String.format(Locale.UK, "%02d:%02d", t.hour, t.minute)
}

/** The person of [Demo] on the screen "About you", and three other states of it. Invented values. */
internal object DemoBody {
    val TODAY: LocalDate = LocalDate.of(2026, 11, 10)
    val known = with(Demo.FTU) { BodyNow(sex, birthDate, heightCm, weightKg, maxHr, restingHr, vo2Max) }
    val estimated = known.copy(maxHr = 183, restingHr = 60, vo2Max = 34, estimated = setOf("maxHr", "restingHr", "vo2Max"), peak = 178)
    val none = BodyNow(null, null, null, null, null, null, null, first = true)
    /** A wrong date, height and maximum, and an estimate that needs the birth date. */
    val wrong = BodyForm("FEMALE", "31", "2", "1990", "17", "66", maxHr = "58", restingHr = "58", unknown = setOf("vo2Max"), tried = true)

    @Composable
    fun Screen(now: BodyNow, form: BodyForm = BodyForm.of(now)) = BodyScreen(now, form, TODAY, onForm = {}, onSave = {}, onBack = {})
}

/** The wizard at [step], in the state of that step with the most text. */
internal fun wizard(step: Step) = WizardState(
    deviceId = "DEMO", steps = Step.entries.filter { it != Step.DONE }, current = step, flowInstalled = true,
    btPermission = false, notifyPermission = true, btOn = true, permissionsAsked = true,
    find = FindView(null, busy = false, progress = null, failure = "the Loop did not answer within a minute", gaveUp = true),
    probeSummary = "battery 64% · Loop clock 17:41 · 11.9 of 15.0 MB free", ftu = Demo.FTU, ftuBusy = false,
    ftuFailure = "the connection to the Loop dropped", associated = false, associationMessage = "Not allowed.",
    reading = true, readProgress = "9 Nov · heart rate", readFailure = null,
)

/** An APK of a release: the user chooses the band. The IDs are invented. */
internal val chooseLoop = wizard(Step.FIND).copy(deviceId = null, storage = false, flowInstalled = false, find = FindView(null, busy = true, progress = null, failure = null, gaveUp = false,
    choices = listOf(FoundBand("0A1B2C3D", "Polar Loop 0A1B2C3D", paired = true), FoundBand("0A1B2C3E", "Polar Loop 0A1B2C3E"), FoundBand("11111111", "Polar H10 11111111"))))
