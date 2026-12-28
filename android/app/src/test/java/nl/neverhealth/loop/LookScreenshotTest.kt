package nl.neverhealth.loop

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalTime

/**
 * The screens on 360 dp width with the invented person of Demo.kt, at three text sizes. Only on request, as
 * ScreenshotTest. The PNGs go to app/build/screenshots/look/. This test never reads -Psample.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi", application = Application::class)
class LookScreenshotTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val out = (System.getProperty("nh.screenshots") ?: "build/screenshots") + "/look"

    /** [height] in dp: the full page at normal text, or the height of a phone for a screen that does not scroll. */
    private class Page(val name: String, val height: Int, val largeHeight: Int, val content: @Composable () -> Unit)

    private fun pages(): List<Page> {
        val day = LocalDate.of(2026, 11, 10)
        val now = day.atTime(17, 45)
        val local = LocalStore(tmp.newFolder())
        val demo = Demo(local, day, now.minusMinutes(4)).apply { write() }
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, Demo.FTU, day, day)
        val week = TodayData.load(local, scores, day, ScoreRows.vo2max(Demo.FTU))
        val detail = Detail.load(local, scores, day, Demo.FTU, day)
        val usual = EnergyUsual.load(local, scores, day, Demo.FTU)
        val sync = SyncLine(demo.time(now.minusMinutes(4)))
        val today = TodayState(now, sync, week, live = LiveNow(LivePhase.LIVE, demo.lastHr(), 32.1, fresh = true))
        val reads = listOf("07:20", "09:24", "11:26", "13:31", "15:33", "17:10", "17:41").map { SyncMark(LocalTime.parse(it), ok = true) }
        val loop = LoopState("DEMO", sync, 72, reads, 412, 0, storage = 11_600_000L to 15_000_000L, flowInstalled = false,
            footer = "Loop DEMO. The app reads the Loop by itself when the Loop is near, and every 2 hours.\n" +
                "Uses the Polar BLE SDK, © Polar Electro Oy, under the Polar SDK license.", firmware = BandFirmware("1.2.3", now), history = Stored(412, 214_000_000),
            about = aboutLine(DemoBody.known))
        val ride = demo.live(31 * 60 + 48)
        val blocked = SyncLine("needs help", blocked = true)
        val stale = SyncLine("9 Nov 22:10", stale = true)
        val empty = (6 downTo 0).map { DayView(day.minusDays(it.toLong()), null, null, null, emptyList(), null) }
        val periods = DemoPeriods.state(scores.all(), day)
        val cold = periods.periods.first { periods.notesOf(it).isNotEmpty() }
        val kept = BackupView("neverhealth-2026-11-10.nhb", "14:05", 12_300_000)
        return listOf(
            Page("unusual", 1300, 2600) { PeriodsScreen(periods, null, onDraft = {}, onSave = {}) {} },
            Page("unusual-note", 1500, 3400) { PeriodsScreen(periods, NoteDraft.of(cold, periods.notesOf(cold)), failed = true, onDraft = {}, onSave = {}) {} },
            Page("today", 1140, 1900) { WithTabs(Tab.TODAY) { TodayScreen(today, onFix = {}) } },
            Page("sleep", 1000, 1500) { DetailScreen(Score.SLEEP, detail, now) {} },
            Page("readiness", 1010, 1400) { DetailScreen(Score.READINESS, detail, now) {} },
            Page("load", 1080, 1700) { DetailScreen(Score.LOAD, detail, now) {} },
            Page("energy", 1720, 3250) { DetailScreen(Score.ENERGY, detail, now, usual = usual) {} },
            Page("trends", 740, 900) { WithTabs(Tab.TRENDS) { TrendsScreen(TrendsState(day, scores.all()), unusual = periodsLine(periods)) } },
            Page("about", 1180, 2300) { DemoBody.Screen(DemoBody.known) },
            Page("about-estimated", 1180, 2300) { DemoBody.Screen(DemoBody.estimated) },
            Page("about-first", 1180, 2300) { DemoBody.Screen(DemoBody.none) },
            Page("about-first-day", 1180, 2300) { DemoBody.Screen(DemoBody.estimated.copy(firstDay = true)) },
            Page("about-damaged", 1180, 2300) { DemoBody.Screen(DemoBody.known.copy(unseen = true)) },
            Page("about-wrong", 1300, 2700) { DemoBody.Screen(DemoBody.known, DemoBody.wrong) },
            Page("load-estimated", 1080, 1700) { DetailScreen(Score.LOAD, detail.copy(estimated = DemoBody.estimated.estimated), now) {} },
            Page("energy-estimated", 1720, 3250) { DetailScreen(Score.ENERGY, detail.copy(estimated = DemoBody.estimated.estimated), now, usual = usual) {} },
            Page("training-estimated", 740, 740) { WithTabs(Tab.TRAINING) {
                TrainingScreen(TrainingStart(Zones(60, 183), sync, demo.lastTraining(), estimated = DemoBody.estimated.estimated), onStart = {}, onFix = {})
            } },
            Page("loop-first", 860, 1500) { WithTabs(Tab.LOOP) { LoopScreen(loop.copy(about = aboutLine(DemoBody.none))) {} } },
            Page("loop-phone-only", 900, 1700) { WithTabs(Tab.LOOP) { LoopScreen(loop.copy(bucket = false)) {} } },
            Page("loop-backup", 900, 1700) { WithTabs(Tab.LOOP) { LoopScreen(loop.copy(bucket = false, backup = kept)) {} } },
            Page("backup-none", 700, 1400) { BackupScreen(BackupView(), ImportView.None, null, PasswordForm(), BackupActions()) },
            Page("backup-on", 700, 1400) { BackupScreen(kept, ImportView.Done(Imported(1240, 0, day.minusDays(210), day.minusDays(3))), null, PasswordForm(), BackupActions()) },
            Page("backup-first", 700, 1400) { BackupScreen(kept.copy(last = null, saving = 0.3f, onPhone = true), ImportView.Running(0.6f), null, PasswordForm(), BackupActions()) },
            Page("backup-gone", 700, 1400) { BackupScreen(kept.copy(problem = "The app can no longer use this file. Choose a new place.", gone = true), ImportView.Failed("This is not a neverhealth backup file."), null, PasswordForm(), BackupActions()) },
            Page("backup-password", 760, 1600) { BackupScreen(BackupView(), ImportView.None, PasswordAsk(true, "neverhealth-2026-11-10.nhb", onPhone = true), PasswordForm("short", "other", tried = true), BackupActions()) },
            Page("backup-restore", 700, 1400) { BackupScreen(BackupView(), ImportView.None, PasswordAsk(false, "neverhealth-2026-11-10.nhb", failed = "The password is not correct for this file."), PasswordForm("example", show = true), BackupActions(), setup = true) },
            Page("backup-restore-first", 700, 1400) { BackupScreen(BackupView(), ImportView.None, null, PasswordForm(), BackupActions(), setup = true) },
            Page("setup-intro-phone-only", 1000, 2000) { SetupScreen(wizard(Step.INTRO).copy(deviceId = null, storage = false), WizardActions()) },
            Page("setup-choose", 1000, 2000) { SetupScreen(chooseLoop, WizardActions()) },
            Page("setup-search", 1000, 2000) { SetupScreen(chooseLoop.copy(find = FindView(null, true, null, null, false)), WizardActions()) },
            Page("setup-none-found", 1000, 2000) { SetupScreen(chooseLoop.copy(find = FindView(null, false, null, null, true)), WizardActions()) },
            Page("setup-read-no-body", 1000, 2000) { SetupScreen(wizard(Step.FIRST_READ).copy(storage = false, noBody = true), WizardActions()) },
            Page("setup-no-body", 1000, 2000) { SetupScreen(wizard(Step.FTU).copy(ftu = null, ftuFailure = null), WizardActions()) },
            Page("training", 740, 740) { WithTabs(Tab.TRAINING) { TrainingScreen(TrainingStart(Demo.ZONES, sync, demo.lastTraining()), onStart = {}, onFix = {}) } },
            Page("ride", 740, 740) { TrainingLiveScreen(ride) {} },
            Page("ride-waiting", 740, 740) { TrainingLiveScreen(ride.copy(hr = null, zone = 0, kmh = null, band = "Connecting to the Loop again…")) {} },
            Page("workout", 740, 740) { TrainingLiveScreen(ride.copy(sport = Sport.WORKOUT)) {} },
            Page("loop", 860, 1500) { WithTabs(Tab.LOOP) { LoopScreen(loop) {} } },
            // The smallest height of a phone.
            Page("ride-short", 640, 640) { TrainingLiveScreen(ride) {} },
            Page("ride-waiting-short", 640, 640) { TrainingLiveScreen(ride.copy(hr = null, zone = 0, kmh = null, band = "Connecting to the Loop again…")) {} },
            Page("ride-no-location-short", 640, 640) { TrainingLiveScreen(ride.copy(kmh = null, gpsAllowed = false)) {} },
            Page("workout-short", 640, 640) { TrainingLiveScreen(ride.copy(sport = Sport.WORKOUT)) {} },
            // First start, blocked, and faults.
            Page("today-empty", 740, 900) { WithTabs(Tab.TODAY) { TodayScreen(TodayState(now, SyncLine("syncing", running = true), empty), onFix = {}) } },
            Page("today-blocked", 740, 900) { WithTabs(Tab.TODAY) { TodayScreen(TodayState(now, blocked, empty), onFix = {}) } },
            Page("today-stale", 740, 900) { WithTabs(Tab.TODAY) { TodayScreen(today.copy(sync = stale, live = LiveNow(LivePhase.AWAY, null, null, fresh = false)), onFix = {}) } },
            Page("today-paused", 740, 900) { WithTabs(Tab.TODAY) { TodayScreen(today.copy(live = LiveNow(LivePhase.PAUSED, 74, 31.2, fresh = false)), onFix = {}) } },
            Page("trends-empty", 740, 900) { WithTabs(Tab.TRENDS) { TrendsScreen(TrendsState(day, emptyMap())) } },
            Page("training-blocked", 740, 740) { WithTabs(Tab.TRAINING) { TrainingScreen(TrainingStart(Demo.ZONES, blocked, null), onStart = {}, onFix = {}) } },
            Page("training-saving", 740, 740) { WithTabs(Tab.TRAINING) { TrainingScreen(TrainingStart(Demo.ZONES, sync, null, saving = true, placement = Placement.UPPER_ARM), onStart = {}, onFix = {}) } },
            Page("loop-blocked", 1000, 1900) { WithTabs(Tab.LOOP) { LoopScreen(loop.copy(sync = blocked, battery = 8, localDays = 1096, syncsToday = reads.map { it.copy(ok = false) },
                storage = 400_000L to 15_000_000L, flowInstalled = true, history = Stored(1096, 1_240_000_000, low = true))) {} } },
            Page("loop-stale", 740, 1400) { WithTabs(Tab.LOOP) { LoopScreen(loop.copy(sync = stale, pending = 12, cleanup = BandCleanup.notice(CleanupState.Data(stopped = "test")))) {} } },
        ) + setup()
    }

    /** The steps of the wizard, each in its state with the most text. */
    private fun setup(): List<Page> = Step.entries.filter { it != Step.DONE }.map { step ->
        Page("setup-${step.name.lowercase().replace('_', '-')}", 1000, 2000) { SetupScreen(wizard(step), WizardActions()) }
    }

    @Composable
    private fun WithTabs(tab: Tab, content: @Composable () -> Unit) = Column {
        Box(Modifier.weight(1f)) { content() }
        BottomBar(tab) {}
    }

    private fun shot(name: String, height: Int, font: Float = 1f, look: Palette = DarkPalette, content: @Composable () -> Unit) {
        RuntimeEnvironment.setQualifiers("w360dp-h${height}dp-xhdpi")
        RuntimeEnvironment.setFontScale(font)
        Dk.now = look
        captureRoboImage("$out/$name.png") {
            CompositionLocalProvider(LocalStill provides true) {
                NhTheme { Box(Modifier.fillMaxSize().background(Dk.bg).padding(top = 8.dp)) { content() } }
            }
        }
    }

    /** The audit: each screen in the dark colors at normal text and at 1.3 and 2.0. */
    @Test
    fun textSizes() {
        for (p in pages()) {
            shot("${p.name}-10", p.height, content = p.content)
            shot("${p.name}-13", p.largeHeight, 1.3f, content = p.content)
            shot("${p.name}-20", p.largeHeight, 2f, content = p.content)
        }
    }

    @Test
    fun light() {
        for (p in pages()) shot("${p.name}-light", p.height, look = LightPalette, content = p.content)
    }

    /** The colors are global: the next test starts dark. */
    @After
    fun dark() {
        Dk.now = DarkPalette
    }
}
