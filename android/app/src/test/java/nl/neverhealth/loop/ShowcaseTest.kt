package nl.neverhealth.loop

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate

/**
 * The images of README.md and docs/features.md: the real screens with the invented person of Demo.kt, in a neutral
 * phone frame (Frame.kt). Only on request (android/README.md, "Images for the documentation"):
 *   ./gradlew :app:testDebugUnitTest -Pscreenshots --tests '*ShowcaseTest*'                  writes docs/images/
 *   ./gradlew :app:testDebugUnitTest -Pscreenshots -Pshowcase=check --tests '*ShowcaseTest*' compares with docs/images/
 * This test never reads -Psample: an image in the repository must not hold real data.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi", application = Application::class)
class ShowcaseTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val made = File(System.getProperty("nh.showcase.made") ?: "build/showcase")
    private val docs = File(System.getProperty("nh.showcase.docs") ?: "../../docs/images")
    private val check = System.getProperty("nh.showcase.check") != null

    private var screen by mutableStateOf<Pair<String, @Composable () -> Unit>?>(null)

    /** One screen of the phone. [scrollTo]: a text to scroll to first, with some room under it, as a finger does. */
    private fun shot(name: String, scrollTo: String? = null, content: @Composable () -> Unit): Bitmap {
        screen = name to content
        compose.waitForIdle()
        if (scrollTo != null) {
            compose.onNode(hasText(scrollTo, substring = true), useUnmergedTree = true).performScrollTo()
            compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 28 * 3f) }
        }
        compose.waitForIdle()
        val raw = File(tmp.root, "$name.png")
        compose.onRoot().captureRoboImage(raw.path)
        return Frame.read(raw)
    }

    @Composable
    private fun WithTabs(tab: Tab, content: @Composable () -> Unit) = Column {
        Box(Modifier.weight(1f)) { content() }
        BottomBar(tab) {}
    }

    /** The colors are global: the next test starts dark. */
    @After
    fun dark() {
        Dk.now = DarkPalette
    }

    @Test
    fun images() {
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
        val periods = DemoPeriods.state(scores.all(), day)
        val today = TodayState(now, sync, week, live = LiveNow(LivePhase.LIVE, demo.lastHr(), 32.1, fresh = true))

        compose.setContent {
            CompositionLocalProvider(LocalStill provides true) {
                NhTheme {
                    // The room of the status bar.
                    Box(Modifier.fillMaxSize().background(Dk.bg).padding(top = 20.dp)) { screen?.let { (name, content) -> key(name) { content() } } }
                }
            }
        }
        val shots = linkedMapOf(
            "today" to shot("today") { WithTabs(Tab.TODAY) { TodayScreen(today, onFix = {}) } },
            "today-day" to shot("today-day", scrollTo = "Asleep ") { WithTabs(Tab.TODAY) { TodayScreen(today, onFix = {}) } },
            "sleep" to shot("sleep") { DetailScreen(Score.SLEEP, detail, now) {} },
            "readiness" to shot("readiness") { DetailScreen(Score.READINESS, detail, now) {} },
            "load" to shot("load") { DetailScreen(Score.LOAD, detail, now) {} },
            "energy" to shot("energy") { DetailScreen(Score.ENERGY, detail, now, usual = usual) {} },
            "stress" to shot("stress", scrollTo = "A 5-minute period counts") { DetailScreen(Score.ENERGY, detail, now, usual = usual) {} },
            "trends" to shot("trends") { WithTabs(Tab.TRENDS) { TrendsScreen(TrendsState(day, scores.all()), unusual = periodsLine(periods)) } },
            "unusual" to shot("unusual") { PeriodsScreen(periods, null, onDraft = {}, onSave = {}) {} },
            "training" to shot("training") {
                WithTabs(Tab.TRAINING) { TrainingScreen(TrainingStart(Demo.ZONES, sync, demo.lastTraining()), onStart = {}, onFix = {}) }
            },
            "ride" to shot("ride") { TrainingLiveScreen(demo.live(31 * 60 + 48)) {} },
            "about-you" to shot("about-you") { DemoBody.Screen(DemoBody.estimated) },
            "loop" to shot("loop") {
                WithTabs(Tab.LOOP) {
                    LoopScreen(LoopState("DEMO", sync, 72, listOf("07:20", "09:24", "11:26", "13:31", "15:33", "17:10", demo.time(now.minusMinutes(4)))
                        .map { SyncMark(java.time.LocalTime.parse(it), ok = true) }, 412, 0, storage = 11_600_000L to 15_000_000L, flowInstalled = false,
                        footer = "Loop DEMO. The app reads the Loop by itself when the Loop is near, and every 2 hours.\n" +
                            "Uses the Polar BLE SDK, © Polar Electro Oy, under the Polar SDK license.", firmware = BandFirmware("1.2.3", now), history = Stored(412, 214_000_000),
                        about = aboutLine(DemoBody.known))) {}
                }
            },
        )
        // The light mode: one screen, so that CI also compares its colors.
        Dk.now = LightPalette
        shots["today-light"] = shot("today-light") { WithTabs(Tab.TODAY) { TodayScreen(today, onFix = {}) } }
        val images = shots.mapValues { Frame.phone(it.value, shrink = 2) } +
            ("hero" to Frame.row(listOf("today", "sleep", "energy", "trends").map { Frame.phone(shots.getValue(it), shrink = 3) }))

        made.deleteRecursively()
        made.mkdirs()
        for ((name, image) in images) Frame.write(image, File(made, "$name.png"))
        if (check) {
            val old = images.mapNotNull { (name, image) -> Frame.difference(image, File(docs, "$name.png"))?.let { "$name.png: $it" } } +
                docs.listFiles().orEmpty().filter { it.nameWithoutExtension !in images }.map { "${it.name}: no screen makes this image" }
            if (old.isNotEmpty()) fail("The images in docs/images/ do not show the present app:\n${old.joinToString("\n")}\n" +
                "Make them again (android/README.md, \"Images for the documentation\"), look at them and commit them.")
        } else {
            docs.mkdirs()
            docs.listFiles().orEmpty().filter { it.extension == "png" }.forEach { it.delete() }
            for (f in made.listFiles().orEmpty()) f.copyTo(File(docs, f.name))
        }
    }
}
