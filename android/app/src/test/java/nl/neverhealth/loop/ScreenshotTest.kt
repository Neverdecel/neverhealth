package nl.neverhealth.loop

import android.app.Application
import androidx.compose.runtime.Composable
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Mockups of the screens, rendered on the JVM (Roborazzi). Only on request:
 *   ./gradlew :app:testDebugUnitTest -Pscreenshots [-Psample=/path/to/data/raw -PsampleNow=2026-11-10T17:45]
 * Without a sample: a synthetic person (Fixtures.kt). The PNGs go to app/build/screenshots/.
 * The window has the size of a phone (412 × 915 dp), so the image shows what fits on one screen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi", application = Application::class)
class ScreenshotTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val out = System.getProperty("nh.screenshots") ?: "build/screenshots"
    private val footer = "Loop TESTDEV1. The app reads the Loop by itself when the Loop is near, and every 2 hours.\n" +
        "Uses the Polar BLE SDK, © Polar Electro Oy, under the Polar SDK license."
    private val ftu = Ftu("MALE", "1990-01-01", 180f, 75f, maxHr = 190, restingHr = 60, vo2Max = 45,
        trainingBackground = 20, typicalDay = "MOSTLY_SITTING", sleepGoalMinutes = 480)

    private fun shot(name: String, content: @Composable () -> Unit) =
        captureRoboImage("$out/$name.png") {
            androidx.compose.runtime.CompositionLocalProvider(LocalStill provides true) { NhTheme { content() } }
        }

    private fun now(default: LocalDateTime) = System.getProperty("nh.sampleNow")?.let(LocalDateTime::parse) ?: default

    /** The week of the real data when given, else of the synthetic person (with 20 nights of history). */
    private fun week(now: LocalDateTime, nights: Int = 20, lastNight: Boolean = true): List<DayView> {
        val local = System.getProperty("nh.sample")?.let { LocalStore(File(it)) }
            ?: LocalStore(tmp.newFolder()).apply { synthetic(now.toLocalDate(), now.minusMinutes(4), nights, lastNight) }
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, ftu, now.toLocalDate(), now.toLocalDate())
        loadHistory(local, scores, now.toLocalDate())
        return TodayData.load(local, scores, now.toLocalDate(), ScoreRows.vo2max(ftu))
    }

    /**
     * The synthetic person has heart rate only for the last day. Give the earlier rows a Load of rest days and
     * training days, so the Load arc of the last day shows a normal range. Not with real data.
     */
    private fun loadHistory(local: LocalStore, scores: ScoreStore, today: LocalDate) {
        if (System.getProperty("nh.sample") != null) return
        val week = listOf(14, 48, 18, 12, 63, 20, 35)
        for ((d, row) in scores.all()) if (d.isBefore(today) && row.load == null) scores.put(row.copy(load = week[(d.toEpochDay() % 7).toInt()]))
        ScoreRows.update(local, scores, null, ftu, today, today)
    }

    private fun state(now: LocalDateTime, week: List<DayView>?, sync: SyncLine = SyncLine(now.toLocalTime().minusMinutes(4).toString().take(5))) =
        TodayState(now, sync, week)

    @Test
    fun today() {
        val now = now(LocalDate.of(2026, 11, 10).atTime(17, 45))
        val w = week(now)
        shot("today") { TodayScreen(state(now, w), onFix = {}) }
        // The live card while the app is open (docs/phone-app.md, "Live data").
        shot("today-live") { TodayScreen(state(now, w).copy(live = LiveNow(LivePhase.LIVE, 72, 31.4, fresh = true)), onFix = {}) }
        shot("today-live-paused") { TodayScreen(state(now, w).copy(live = LiveNow(LivePhase.PAUSED, 74, 31.2, fresh = false)), onFix = {}) }
        shot("today-live-away") { TodayScreen(state(now, w).copy(live = LiveNow(LivePhase.AWAY, null, null, fresh = false)), onFix = {}) }
    }

    @Test
    fun details() {
        val now = now(LocalDate.of(2026, 11, 10).atTime(17, 45))
        val local = System.getProperty("nh.sample")?.let { LocalStore(File(it)) }
            ?: LocalStore(tmp.newFolder()).apply { synthetic(now.toLocalDate(), now.minusMinutes(4), 24) }
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, ftu, now.toLocalDate(), now.toLocalDate())
        loadHistory(local, scores, now.toLocalDate())
        val detail = Detail.load(local, scores, now.toLocalDate(), ftu, now.toLocalDate())
        for (score in Score.entries) shot("detail-${score.name.lowercase()}") { DetailScreen(score, detail, now) {} }
    }

    /** The Energy screen of [day]; [seen]: the current time. */
    private fun energyShot(name: String, local: LocalStore, day: LocalDate, seen: LocalDateTime, person: Ftu = ftu, open: Boolean = false, stress: Boolean = false) {
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, person, day, day)
        val loaded = Detail.load(local, scores, day, person, seen.toLocalDate())
        // The stress card: invented values.
        val detail = if (stress) loaded.copy(row = loaded.row?.copy(stillMin = 480.0, stressMin = 55.0, calmHr = 62.0, calmRmssd = 48.0)) else loaded
        val usual = EnergyUsual.load(local, scores, day, person)
        shot(name) { DetailScreen(Score.ENERGY, detail, seen, methodOpen = open, usual = usual) {} }
    }

    private fun window(height: Int, font: Float = 1f) {
        RuntimeEnvironment.setQualifiers("w360dp-h${height}dp-xhdpi")
        RuntimeEnvironment.setFontScale(font)
    }

    /** The Energy screen on synthetic days with 24 earlier days: on the smallest usual width, and with a large font. */
    @Test
    fun energyDays() {
        val day = LocalDate.of(2026, 11, 10)
        for (kind in EnergyDay.entries) {
            val now = day.atTime(if (kind == EnergyDay.EMPTY) 22 else 20, 15)
            val local = LocalStore(tmp.newFolder()).apply { energyDay(kind, day, now.minusMinutes(4), history = 24) }
            val name = "energy-${kind.name.lowercase().replace('_', '-')}"
            val short = kind == EnergyDay.NO_NIGHT
            window(if (short) 600 else 1500)
            energyShot(name, local, day, now)
            window(if (short) 600 else 2250, font = 1.5f)
            energyShot("$name-large-font", local, day, now)
            window(if (short) 600 else 2200)
            energyShot("$name-method", local, day, now, open = true)
        }
    }

    /** The Energy screen with few earlier days, with old or missing data, and on past days. */
    @Test
    fun energyStates() {
        val day = LocalDate.of(2026, 11, 10)
        val now = day.atTime(20, 15)
        window(1500)
        fun store(kind: EnergyDay, until: LocalDateTime, history: Int = 24) = LocalStore(tmp.newFolder()).apply { energyDay(kind, day, until, history) }
        energyShot("energy-few-days", store(EnergyDay.CALM, now, history = 9), day, now)
        energyShot("energy-old-read", store(EnergyDay.HARD, day.atTime(15, 0)), day, now)
        // The band settings have no VO2max. Then the battery does not count an effort.
        energyShot("energy-no-vo2max", store(EnergyDay.HARD, now), day, now, person = ftu.copy(vo2Max = 0))
        // The comparison of the earlier days is not ready.
        val local = store(EnergyDay.CALM, now)
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, ftu, day, day)
        val detail = Detail.load(local, scores, day, ftu, day)
        shot("energy-comparing") { DetailScreen(Score.ENERGY, detail, now) {} }
        // A past day without a night before it: the battery starts full.
        val first = store(EnergyDay.BAD_NIGHT, day.atTime(23, 30), history = 1)
        for (kind in listOf("ble_sleep", "ble_activity_samples")) File(first.dir, "$kind/${day.minusDays(1)}.json").delete()
        energyShot("energy-first-night", first, day, day.plusDays(1).atTime(9, 0), stress = true)
        // A day on which the next night starts at 21:30, with a wake period from 23:15 to 23:40.
        val again = store(EnergyDay.CALM, day.atTime(23, 59))
        val next = day.plusDays(1)
        again.raw("ble_sleep", "$next", """[{"date":"$next","result":{"sleepResultDate":"$next","sleepStartTime":"${day}T21:30:00+01:00",
            "sleepEndTime":"${next}T06:00:00+01:00","sleepWakePhases":[{"secondsFromSleepStart":0,"state":"NONREM12"},
            {"secondsFromSleepStart":6300,"state":"WAKE"},{"secondsFromSleepStart":7800,"state":"NONREM12"}]}}]""")
        energyShot("energy-past-day", again, day, next.atTime(9, 0))
        // A past day whose last sample is at 04:30, after a wake moment in the night (band off or empty).
        val off = store(EnergyDay.BAD_NIGHT, day.atTime(4, 30))
        energyShot("energy-no-day-data", off, day, next.atTime(9, 0))
        val offScores = ScoreStore(tmp.newFolder())
        ScoreRows.update(off, offScores, null, ftu, next, next)
        val offWeek = TodayData.load(off, offScores, next, ScoreRows.vo2max(ftu))
        shot("today-no-day-data") { TodayScreen(state(next.atTime(9, 0), offWeek), onFix = {}, day = day) }
        // The same evening, during the wake period: today shows this minute.
        energyShot("energy-asleep-again", again, day, day.atTime(23, 30))
        // The heart rate did not settle: the settle point is the end of the night.
        val e = detail.energy!!
        val unsettled = Energy.Result(e.energy, e.energyLow, e.physicalLoad, e.raisedHrMin, e.restDayHr, e.hrRaisedLimit, e.load, e.efforts, e.curve,
            e.night!!.copy(settle = e.night!!.end))
        shot("energy-not-settled") { DetailScreen(Score.ENERGY, detail.copy(energy = unsettled), now, usual = EnergyUsual.load(local, scores, day, ftu)) {} }
    }

    @Test
    fun setup() {
        val all = Step.entries.filter { it != Step.DONE }
        val base = WizardState(
            deviceId = "TESTDEV1", steps = all.filter { it != Step.FTU }, current = Step.INTRO, flowInstalled = false,
            btPermission = false, notifyPermission = false, btOn = true, permissionsAsked = false,
            find = FindView(null, busy = true, progress = null, failure = null, gaveUp = false),
            probeSummary = "battery 64% · Loop clock 17:41 · 11.9 of 15.0 MB free",
            ftu = ftu, ftuBusy = false, ftuFailure = null, associated = false, associationMessage = null,
            reading = true, readProgress = "9 Nov · heart rate", readFailure = null,
        )
        shot("setup-intro") { SetupScreen(base.copy(flowInstalled = true), WizardActions()) }
        shot("setup-find") {
            SetupScreen(base.copy(current = Step.FIND, btPermission = true, notifyPermission = true,
                find = FindView(null, busy = false, progress = null, failure = "the Loop did not answer within a minute", gaveUp = true)), WizardActions())
        }
        shot("setup-ftu") {
            SetupScreen(base.copy(steps = all, current = Step.FTU, btPermission = true, notifyPermission = true, ftuBusy = true,
                find = FindView("Polar Loop Gen 2 TESTDEV1", false, null, null, false)), WizardActions())
        }
        shot("setup-read") {
            SetupScreen(base.copy(current = Step.FIRST_READ, btPermission = true, notifyPermission = true, associated = true,
                find = FindView("Polar Loop Gen 2 TESTDEV1", false, null, null, false)), WizardActions())
        }
    }

    @Test
    fun tabs() {
        val now = now(LocalDate.of(2026, 11, 10).atTime(17, 45))
        val local = System.getProperty("nh.sample")?.let { LocalStore(File(it)) }
            ?: LocalStore(tmp.newFolder()).apply { synthetic(now.toLocalDate(), now.minusMinutes(4), 24) }
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, ftu, now.toLocalDate(), now.toLocalDate())
        val sync = SyncLine("17:41")
        shot("trends") {
            androidx.compose.foundation.layout.Column {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.weight(1f)) { TrendsScreen(TrendsState(now.toLocalDate(), scores.all())) }
                BottomBar(Tab.TRENDS) {}
            }
        }
        val periods = DemoPeriods.state(scores.all(), now.toLocalDate())
        shot("unusual") { PeriodsScreen(periods, null, onDraft = {}, onSave = {}) {} }
        val marks = LoopState.syncs(listOf(
            "07:58:10 Sync vanaf 2026-11-09: 12 nieuw/gewijzigd, 3 ongewijzigd, 0 fouten",
            "10:02:44 Sync vanaf 2026-11-09: 0 nieuw/gewijzigd, 0 ongewijzigd, 15 fouten",
            "12:01:03 Uitlezen mislukt: TimeoutCancellationException",
            "17:41:30 Sync vanaf 2026-11-09: 8 nieuw/gewijzigd, 7 ongewijzigd, 0 fouten",
        ))
        val stuck = CleanupState.Data(stuckDay = "2026-11-02", stuckOn = listOf("2026-11-08", "2026-11-09", "2026-11-10"))
        for ((name, state) in listOf("loop" to CleanupState.Data(), "loop-stuck" to stuck, "loop-stopped" to CleanupState.Data(stopped = "test"))) shot(name) {
            androidx.compose.foundation.layout.Column {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.weight(1f)) {
                    LoopScreen(LoopState("TESTDEV1", sync, 64, marks, 30, 3, storage = 11_900_000L to 15_000_000L, flowInstalled = false, footer = footer,
                        cleanup = BandCleanup.notice(state), firmware = BandFirmware("1.2.3", now))) {}
                }
                BottomBar(Tab.LOOP) {}
            }
        }
    }

    /** The training tab and the live screens: a synthetic ride of 24 minutes, with a stop at a traffic light. */
    @Test
    fun training() {
        val now = LocalDate.of(2026, 11, 10).atTime(17, 45)
        val zones = Zones(60, 190)
        val last = PhoneTraining(now.minusDays(1).withHour(18).withMinute(5), Sport.RIDE, 5530, true, 141, 168, 42310.0, 27.6, emptyList())
        shot("training") {
            androidx.compose.foundation.layout.Column {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.weight(1f)) {
                    TrainingScreen(TrainingStart(zones, SyncLine("17:41"), last, placement = Placement.UPPER_ARM), onStart = {}, onFix = {})
                }
                BottomBar(Tab.TRAINING) {}
            }
        }
        fun session(sport: Sport): Recorder {
            val rnd = kotlin.random.Random(7)
            val r = Recorder(sport, now, zones, startMs = 0)
            for (t in 0..1471) {
                r.onSkin(t * 1_000L, 33.5 - 4.0 * minOf(1.0, t / 900.0))
                val warm = minOf(1.0, t / 300.0)
                val hr = (95 + warm * 50 + 9 * kotlin.math.sin(t / 90.0) + rnd.nextInt(-2, 3)).toInt()
                r.onHr(t * 1_000L, hr, emptyList())
                if (sport.gps) {
                    val stop = t in 610..650 // a traffic light
                    r.onSpeed(t * 1_000L, if (stop) 0.1 else (7.6 + 1.2 * kotlin.math.sin(t / 140.0) + rnd.nextDouble(-0.3, 0.3)) * warm.coerceAtLeast(0.3))
                    r.onAltitude(4.0 + 18 * kotlin.math.sin(t / 400.0))
                }
                r.tick(t * 1_000L)
            }
            return r
        }
        val ride = session(Sport.RIDE).view()
        shot("training-ride") { TrainingLiveScreen(ride) {} }
        shot("training-ride-waiting") {
            TrainingLiveScreen(ride.copy(hr = null, zone = 0, kmh = null, band = "Connecting to the Loop again…")) {}
        }
        shot("training-workout") { TrainingLiveScreen(session(Sport.WORKOUT).view()) {} }
    }

    /** Readiness with 2 earlier nights builds ("2/3"). With 5 it is an early score (method version 3). */
    @Test
    fun building() {
        val now = LocalDate.of(2026, 11, 10).atTime(9, 10)
        shot("today-building") { TodayScreen(state(now, week(now, nights = 2)), onFix = {}) }
        shot("today-early") { TodayScreen(state(now, week(now, nights = 5)), onFix = {}) }
    }

    /** Awake, but the band did not give the sleep file yet: the note says when the app reads it again. */
    @Test
    fun nightNotReady() {
        val now = LocalDate.of(2026, 11, 10).atTime(9, 30)
        shot("today-night-pending") {
            TodayScreen(TodayState(now, SyncLine("09:26"), week(now, lastNight = false), nightRead = now.plusMinutes(26)), onFix = {})
        }
    }

    @Test
    fun firstStart() {
        val now = LocalDate.of(2026, 11, 10).atTime(17, 45)
        val empty = (6 downTo 0).map { DayView(now.toLocalDate().minusDays(it.toLong()), null, null, null, emptyList(), null) }
        shot("today-empty") { TodayScreen(state(now, empty, SyncLine("syncing", running = true)), onFix = {}) }
        shot("today-blocked") { TodayScreen(state(now, empty, SyncLine("needs help", blocked = true)), onFix = {}) }
    }
}
