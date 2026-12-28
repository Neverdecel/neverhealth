package nl.neverhealth.loop

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

/** The screens at the text sizes 1.3 and 2.0 of Android on 360 dp: no text is cut off, and Stop is always there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi", application = Application::class)
class LargeTextTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val day = LocalDate.of(2026, 11, 10)
    private val now = day.atTime(17, 45)
    private val sync = SyncLine("17:41")
    private val ride by lazy { Demo(LocalStore(tmp.newFolder()), day, now).live(31 * 60 + 48) }
    private val connecting = "Connecting to the Loop again…"

    private fun show(font: Float, height: Int = 640, content: @Composable () -> Unit) {
        RuntimeEnvironment.setQualifiers("w360dp-h${height}dp-xhdpi")
        RuntimeEnvironment.setFontScale(font)
        compose.activityRule.scenario.recreate()
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                CompositionLocalProvider(LocalStill provides true) { NhTheme { Box(Modifier.fillMaxSize().background(Dk.bg)) { content() } } }
            }
        }
        compose.waitForIdle()
    }

    private fun text(text: String): SemanticsNodeInteraction = compose.onNode(hasText(text), useUnmergedTree = true)

    private fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return out.single()
    }

    /** The full text is inside its box and inside the screen (after a scroll). */
    private fun assertWhole(text: String, lines: Int = 1) {
        val node = text(text)
        val l = layout(node)
        assertEquals("lines of \"$text\"", lines, l.lineCount)
        assertInside(text, node.fetchSemanticsNode(), l)
    }

    /** No text of the visible screen is larger than its box, goes over the side of the screen, or has a word on two lines. */
    private fun assertAllWhole() {
        val nodes = mutableListOf<SemanticsNode>()
        fun walk(n: SemanticsNode) { nodes += n; n.children.forEach(::walk) }
        walk(compose.onNode(isRoot(), useUnmergedTree = true).fetchSemanticsNode())
        var seen = 0
        for (n in nodes) {
            val action = n.config.getOrElseNullable(SemanticsActions.GetTextLayoutResult) { null }?.action ?: continue
            val l = mutableListOf<TextLayoutResult>().also { action(it) }.single()
            val text = l.layoutInput.text.text
            assertInside(text, n, l)
            for (i in 1 until l.lineCount) {
                val at = l.getLineStart(i)
                assertTrue("\"$text\" breaks in a word", at == 0 || !(text[at - 1].isLetterOrDigit() && text[at].isLetterOrDigit()))
            }
            seen++
        }
        assertTrue("texts on the screen: $seen", seen > 3)
    }

    // hasVisualOverflow is not of use here: it compares the widest line that was allowed, not the width of the text.
    private fun textW(l: TextLayoutResult) = (0 until l.lineCount).maxOf { l.getLineRight(it) - l.getLineLeft(it) }

    private fun fits(l: TextLayoutResult) = textW(l) <= l.size.width + 1 && l.multiParagraph.height <= l.size.height + 1

    private fun assertInside(text: String, n: SemanticsNode, l: TextLayoutResult) {
        assertTrue("\"$text\" is larger than its box: ${textW(l)} × ${l.multiParagraph.height} in ${n.size}", fits(l))
        val box = Rect(n.positionInRoot, androidx.compose.ui.geometry.Size(n.size.width.toFloat(), n.size.height.toFloat()))
        val root = compose.onNode(isRoot(), useUnmergedTree = true).fetchSemanticsNode().size
        assertTrue("\"$text\" is outside the width of the screen: $box", box.left >= 0 && box.right <= root.width)
    }

    // ── 1. Stop is always visible ───────────────────────────────────────────

    private val states by lazy {
        listOf(
            "ride" to ride,
            "waiting for the Loop and GPS" to ride.copy(hr = null, zone = 0, kmh = null),
            "reconnecting" to ride.copy(hr = null, zone = 0, kmh = null, band = connecting),
            "no location" to ride.copy(kmh = null, gpsAllowed = false),
            "workout" to ride.copy(sport = Sport.WORKOUT),
            "workout, reconnecting" to ride.copy(sport = Sport.WORKOUT, hr = null, zone = 0, band = connecting),
        )
    }

    /** The button is on the screen in its full height, and its text is whole. */
    private fun assertStop(where: String, label: String, height: Int) {
        val node = text(label)
        node.assertIsDisplayed()
        val b = compose.onNode(hasText(label)).getBoundsInRoot()
        assertTrue("$where: Stop at $b, screen $height dp", b.top >= 0.dp && b.bottom <= height.dp)
        assertTrue("$where: Stop is ${b.height} high and ${b.width} wide", b.height >= 48.dp && b.width >= 48.dp)
        val l = layout(node)
        assertTrue("$where: the text of Stop is cut off", l.lineCount == 1 && fits(l))
    }

    @Test
    fun stopIsVisibleAndStopsInEachState() {
        for (height in listOf(640, 560, 740)) for (font in listOf(1f, 1.3f, 2f)) for ((name, view) in states) {
            var stops = 0
            show(font, height) { TrainingLiveScreen(view) { stops++ } }
            val where = "$name, text $font, $height dp"
            assertStop(where, "Stop", height)
            text("Stop").performClick()
            compose.waitForIdle()
            assertStop("$where, first tap", "Tap again to stop", height)
            // The only state that needs a tap: its image comes from here (-Pscreenshots).
            System.getProperty("nh.screenshots")?.takeIf { font == 2f && height == 640 && name == "ride" }
                ?.let { compose.onRoot().captureRoboImage("$it/look/ride-stop-again-short-20.png") }
            assertEquals(where, 0, stops)
            text("Tap again to stop").performClick()
            compose.waitForIdle()
            assertEquals(where, 1, stops)
        }
    }

    /** The two large figures are on the screen without a scroll, and no other text is as large. */
    @Test
    fun heartRateAndSpeedStayTheLargest() {
        for (height in listOf(640, 740)) for (font in listOf(1f, 1.3f, 2f)) {
            show(font, height) { TrainingLiveScreen(ride) {} }
            val stop = compose.onNode(hasText("Stop")).getBoundsInRoot().top
            fun px(t: String) = with(layout(text(t)).layoutInput) { with(density) { style.fontSize.toPx() } }
            val hr = "${ride.hr}"
            val speed = String.format(java.util.Locale.UK, "%.1f", ride.kmh)
            for (t in listOf(hr, speed)) assertTrue("$t at $font on $height", text(t).getBoundsInRoot().let { it.top >= 0.dp && it.bottom <= stop })
            val other = listOf("31:48", "km/h", "bpm", "Stop").maxOf(::px)
            assertTrue("$font on $height: ${px(hr)}, ${px(speed)}, other $other", minOf(px(hr), px(speed)) > other * 1.3f)
        }
    }

    /** The rest of the live screen is under the fold, whole. */
    @Test
    fun liveValuesAreWhole() {
        for (font in listOf(1.3f, 2f)) for ((_, view) in states) {
            show(font) { TrainingLiveScreen(view.copy(zoneS = listOf(3725, 755, 169, 0, 0))) {} }
            assertAllWhole()
            assertWhole("1:02:05")
        }
    }

    // ── 2. The message in the dial ──────────────────────────────────────────

    @Test
    fun messageStaysInTheRing() {
        for (sport in Sport.entries) for (font in listOf(1f, 1.3f, 2f)) {
            show(font, 740) { TrainingLiveScreen(ride.copy(sport = sport, hr = null, zone = 0, band = connecting)) {} }
            val dial = compose.onNode(hasContentDescription(connecting)).getBoundsInRoot()
            val b = text(connecting).getBoundsInRoot()
            // The ring ends at 45° below the middle, with its inner side at 39% of the size.
            val middle = (dial.left + dial.right) / 2
            val ringEnd = dial.top + dial.height * (0.5f + 0.45f * 0.7071f)
            val half = maxOf(middle - b.left, b.right - middle)
            val down = b.bottom - (dial.top + dial.bottom) / 2
            val inRing = kotlin.math.hypot(half.value, down.value) <= dial.width.value * 0.39f
            // In the opening: the ends of the ring are at 39% × cos 45° from the middle.
            val inOpening = b.top >= dial.top + dial.height * 0.5f && half <= dial.width * 0.39f * 0.7071f
            assertTrue("$sport at $font: text $b, dial $dial", b.top >= ringEnd || inRing || inOpening)
        }
    }

    // ── 3. The start of a training ──────────────────────────────────────────

    @Test
    fun trainingTab() {
        val last = Demo(LocalStore(tmp.newFolder()), day, now).apply { write() }.lastTraining()
        for (font in listOf(1.3f, 2f)) {
            show(font) { TrainingScreen(TrainingStart(Demo.ZONES, sync, last), onStart = {}, onFix = {}) }
            val z = Demo.ZONES
            for (i in 1..4) assertWhole("${z.from[i - 1]}–${z.from[i] - 1}")
            assertWhole("${z.from[4]}+")
            assertWhole("Z5")
            assertAllWhole()
            for (t in listOf("Wrist", "Upper arm", "Loop · read 17:41")) {
                assertWhole(t)
                text(t).performScrollTo().assertIsDisplayed()
            }
        }
    }

    // ── 4. to 6. The other screens ──────────────────────────────────────────

    private fun detail(): Detail {
        val local = LocalStore(tmp.newFolder())
        Demo(local, day, now.minusMinutes(4)).write()
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, Demo.FTU, day, day)
        return Detail.load(local, scores, day, Demo.FTU, day)
    }

    @Test
    fun readinessInputs() {
        val d = detail()
        for (font in listOf(1.3f, 2f)) {
            show(font) { DetailScreen(Score.READINESS, d, now) {} }
            assertAllWhole()
            // The Top of the screen shows the same text for HRV and RHR.
            assertWhole(d.inputs.first { it.name == "RESP" }.text)
            assertWhole("50%")
        }
    }

    @Test
    fun loadZones() {
        val d = detail()
        for (font in listOf(1.3f, 2f)) {
            show(font) { DetailScreen(Score.LOAD, d, now) {} }
            assertAllWhole()
            for (z in d.zones) assertWhole("${z.fromBpm}+")
        }
    }

    @Test
    fun trendPeriods() {
        val d = detail()
        for (font in listOf(1.3f, 2f)) {
            show(font) { TrendsScreen(TrendsState(day, mapOf(day to d.row!!))) }
            for (r in TrendRange.entries) assertWhole(r.label)
            assertAllWhole()
        }
    }

    /** Each state of "Unusual periods": loading, no normal yet, no periods, with a note, and while the user writes. */
    @Test
    fun unusualPeriods() {
        val local = LocalStore(tmp.newFolder())
        Demo(local, day, now.minusMinutes(4)).write()
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, Demo.FTU, day, day)
        val state = DemoPeriods.state(scores.all(), day)
        val cold = state.periods.first { state.notesOf(it).isNotEmpty() }
        for (font in listOf(1f, 1.3f, 2f)) {
            show(font) { PeriodsScreen(state, null, onDraft = {}, onSave = {}) {} }
            text("A cold, with a fever on the second day").performScrollTo().assertIsDisplayed()
            assertAllWhole()
            show(font) { PeriodsScreen(state, NoteDraft.of(cold, state.notesOf(cold)), failed = true, onDraft = {}, onSave = {}) {} }
            text("Save").performScrollTo().assertIsDisplayed()
            assertAllWhole()
            for ((s, t) in listOf(state.copy(periods = emptyList(), nights = 6) to "Your normal range needs 14 nights. The app has 6 now.",
                state.copy(periods = emptyList()) to "No unusual periods so far.")) {
                show(font) { PeriodsScreen(s, null, onDraft = {}, onSave = {}) {} }
                text(t).assertIsDisplayed()
            }
            show(font) { PeriodsScreen(null, null, onDraft = {}, onSave = {}) {} }
            text("Unusual periods").assertIsDisplayed()
        }
    }

    /** From the card on the Trends tab to a stored note, and its removal. */
    @Test
    fun unusualPeriodsTaps() {
        val row = ScoreRow("$day", hrvMs = 50.0, rhrBpm = 55.0)
        val rows = (0L..20L).associate { day.minusDays(it) to row.copy(date = "${day.minusDays(it)}", hrvMs = if (it == 2L) 30.0 else 50.0) }
        var opened = 0
        show(1f) { TrendsScreen(TrendsState(day, rows), unusual = periodsLine(PeriodsState.of(day, rows, emptyList())), onUnusual = { opened++ }) }
        text("Last: Sun 8 Nov").performScrollTo().performClick()
        assertEquals(1, opened)

        val store = NoteStore(tmp.newFolder())
        var state by mutableStateOf(PeriodsState.of(day, rows, emptyList()))
        var draft by mutableStateOf<NoteDraft?>(null)
        show(1f) {
            PeriodsScreen(state, draft, onDraft = { draft = it }, onSave = {
                store.save(it.from, it.to, it.text, it.tags.toList())
                state = state.copy(notes = store.all())
                draft = null
            }) {}
        }
        text("30 ms").assertIsDisplayed()
        text("normal 50").assertIsDisplayed()
        fun tap(t: String) { text(t).performScrollTo().performClick(); compose.waitForIdle() }
        tap("Add a note")
        tap("Late or short night")
        tap("Save")
        assertEquals(listOf(listOf("laat")), store.all().map { it.tags })
        assertEquals(day.minusDays(2), store.all().single().from)
        text("Late or short night").assertIsDisplayed()
        tap("Change the note")
        tap("Cancel")
        tap("Change the note")
        tap("Remove the note")
        assertEquals(emptyList<PhoneNote>(), store.all())
        text("Add a note").assertIsDisplayed()
    }

    @Test
    fun loopTab() {
        val state = LoopState("DEMO", sync, 72, listOf(SyncMark(LocalTime.of(17, 41), true)), 1096, 0, storage = 11_600_000L to 15_000_000L,
            flowInstalled = false, footer = "Loop DEMO.", firmware = BandFirmware("1.2.3", now), history = Stored(1096, 1_240_000_000, low = true))
        for (font in listOf(1.3f, 2f)) {
            show(font) { LoopScreen(state) {} }
            assertWhole("BUCKET")
            assertWhole("1,096 days")
            assertWhole("History on this phone")
            assertWhole("1,096 days · 1.2 GB")
            assertWhole("Storage on the Loop")
            assertWhole("3.4 / 15.0 MB")
            assertAllWhole()
            // Before the count is ready.
            show(font) { LoopScreen(state.copy(localDays = null, history = null)) {} }
            assertWhole("…")
            assertEquals(0, compose.onAllNodes(hasText("0 days", substring = true), useUnmergedTree = true).fetchSemanticsNodes().size)
        }
    }

    // ── 7. About you ────────────────────────────────────────────────────────

    @Test
    fun aboutYou() {
        for (font in listOf(1.3f, 2f)) {
            show(font) { DemoBody.Screen(DemoBody.known) }
            assertWhole("1990")
            assertWhole("About you")
            assertAllWhole()
            show(font) { DemoBody.Screen(DemoBody.estimated) }
            for (t in listOf("183 bpm", "60 bpm", "34 ml/kg/min")) assertWhole(t)
            assertAllWhole()
            for ((now, t) in listOf(DemoBody.known to "A change applies from today. Your earlier scores stay the same.",
                DemoBody.known.copy(firstDay = true) to "You gave these values today. A correction applies to all days.",
                DemoBody.known.copy(unseen = true) to "The app cannot read one of your saved changes, thus it does not count. Check your values, then tap Save.",
                DemoBody.none to "The app needs these values for Load, Energy and your heart rate zones. They apply to all days. You can correct them today. From tomorrow, a change applies from the day on which you make it.")) {
                show(font) { DemoBody.Screen(now) }
                text(t).assertIsDisplayed()
                assertAllWhole()
            }
            show(font) { DemoBody.Screen(DemoBody.known, DemoBody.wrong) }
            text("This date does not exist.").performScrollTo().assertIsDisplayed()
            text("Save").assertIsDisplayed() // outside the part that scrolls
            assertAllWhole()
        }
    }

    /** Save shows the errors and stores nothing; a tap on "I don't know" gives the estimate. */
    @Test
    fun aboutYouTaps() {
        var form by mutableStateOf(BodyForm("FEMALE", "1", "1", "1990", "172", "66", "", "58", "44"))
        var saves = 0
        var opened = 0
        show(1f) { BodyScreen(DemoBody.none, form, day, onForm = { form = it }, onSave = { saves++; form = form.copy(tried = true) }, onBack = {}) }
        text("Save").performClick()
        compose.waitForIdle()
        text("Give your maximum heart rate, or choose \"I don't know\".").performScrollTo().assertIsDisplayed()
        compose.onAllNodes(hasText("I don't know"))[0].performScrollTo().performClick()
        compose.waitForIdle()
        text("183 bpm").performScrollTo().assertIsDisplayed()
        text("Estimated. From your age.").performScrollTo().assertIsDisplayed()
        assertEquals(1, saves)
        assertEquals(setOf("maxHr"), form.unknown)
        assertEquals(setOf("maxHr"), form.again)
        show(1f) { LoopScreen(LoopState("DEMO", sync, 72, emptyList(), 3, 0, null, false, "", about = aboutLine(DemoBody.estimated)), onAbout = { opened++ }) {} }
        text("Maximum heart rate 183, estimated").performScrollTo().performClick()
        assertEquals(1, opened)
        assertEquals("Maximum heart rate 186", aboutLine(DemoBody.known.copy(maxHr = 186)))
    }

    /** The app of a release: tap the band, and share the log from the Loop tab. */
    @Test
    fun withoutALaptop() {
        var chosen: FoundBand? = null
        show(1f) { SetupScreen(chooseLoop, WizardActions(choose = { chosen = it })) }
        text("Polar Loop 0A1B2C3E").performScrollTo().performClick()
        assertEquals("0A1B2C3E", chosen?.id)
        var shared = 0
        val state = LoopState("DEMO", sync, 72, emptyList(), 3, 0, null, false, "", bucket = false)
        for (font in listOf(1f, 2f)) {
            show(font) { LoopScreen(state, onShareLog = { shared++ }) {} }
            assertWhole("Share the app log")
            text("Share the app log").performScrollTo().performClick()
            compose.onAllNodes(hasText("BUCKET")).assertCountEquals(0)
        }
        assertEquals(2, shared)
    }

    /** The backup: each state with large text, and the password goes to the right action. */
    @Test
    fun theBackup() {
        val did = mutableListOf<String>()
        val a = BackupActions({ did += "place" }, { did += "file" }, {}, { did += "confirm" }, { did += "again" }, { did += "back" })
        val on = BackupView("neverhealth-2026-11-10.nhb", "14:05", 12_300_000)
        for (font in listOf(1f, 2f)) {
            did.clear()
            show(font) { LoopScreen(LoopState("DEMO", sync, 72, emptyList(), 3, 0, null, false, "", bucket = false), onBackup = { did += "open" }) {} }
            text("No backup yet. If you uninstall the app or lose the phone, the data is gone.").performScrollTo().performClick()
            show(font) { BackupScreen(BackupView(), ImportView.None, null, PasswordForm(), a) }
            assertAllWhole()
            for (t in listOf("Choose a place", "Choose a file")) { text(t).performScrollTo().performClick() }
            show(font) { BackupScreen(on.copy(problem = "The last backup did not work."), ImportView.Failed("The file is damaged."), null, PasswordForm(), a) }
            assertAllWhole()
            text("Try again").performScrollTo().performClick()
            show(font) { BackupScreen(on, ImportView.None, PasswordAsk(true, "x.nhb"), PasswordForm("short", "other", tried = true), a) }
            assertAllWhole()
            compose.onAllNodes(hasText("short"), useUnmergedTree = true).assertCountEquals(0)
            text("Start the backup").performScrollTo().performClick()
            assertEquals(listOf("open", "place", "file", "again", "confirm"), did)
        }
        // With a bucket, there is no backup file.
        show(1f) { LoopScreen(LoopState("DEMO", sync, 72, emptyList(), 3, 0, null, false, "")) {} }
        compose.onAllNodes(hasText("Backup")).assertCountEquals(0)
    }

    /** The word "estimated" with Load, Energy and the zones, and nowhere when each value is given. */
    @Test
    fun theWordEstimated() {
        fun count() = compose.onAllNodes(hasText("estimated", substring = true), useUnmergedTree = true).fetchSemanticsNodes().size
        val d = detail()
        val names = DemoBody.estimated.estimated
        for (font in listOf(1f, 2f)) {
            for (score in listOf(Score.LOAD, Score.ENERGY)) {
                show(font) { DetailScreen(score, d, now) {} }
                assertEquals(0, count())
                show(font) { DetailScreen(score, d.copy(estimated = names), now) {} }
                assertEquals(if (score == Score.LOAD) 2 else 1, count())
                text("Your maximum heart rate and VO2max are estimated. To give your own value, open About you in the Loop tab.").performScrollTo().assertIsDisplayed()
            }
            val start = TrainingStart(Demo.ZONES, sync, null)
            show(font) { TrainingScreen(start, onStart = {}, onFix = {}) }
            assertEquals(0, count())
            show(font) { TrainingScreen(start.copy(estimated = names), onStart = {}, onFix = {}) }
            assertEquals(1, count())
            if (font > 1f) assertAllWhole()
        }
    }

    /** A band without a setup and without body data: the step asks for the values, and names no command. */
    @Test
    fun setupWithoutBodyData() {
        var about = 0
        show(1f) { SetupScreen(wizard(Step.FTU).copy(ftu = null, ftuFailure = null), WizardActions(aboutYou = { about++ })) }
        text("About you").performScrollTo().performClick()
        assertEquals(1, about)
        for (t in listOf("neverhealth", "laptop")) assertEquals(0, compose.onAllNodes(hasText(t, substring = true)).fetchSemanticsNodes().size)
        show(1f) { SetupScreen(wizard(Step.FTU).copy(estimated = setOf("maxHr")), WizardActions()) }
        compose.onNode(hasText("(estimated)", substring = true)).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun setupSteps() {
        val all = Step.entries.filter { it != Step.DONE }
        for (font in listOf(1.3f, 2f)) for (step in all) {
            show(font) { SetupScreen(wizard(step), WizardActions()) }
            assertAllWhole()
            // The number is inside its circle.
            for (n in all.indexOf(step) + 1..all.size) {
                val node = text("$n")
                val circle = node.fetchSemanticsNode().layoutInfo
                val l = layout(node)
                assertTrue("number $n at $font: ${l.multiParagraph.height} in ${circle.height}", l.multiParagraph.height <= circle.height + 1)
            }
        }
    }
}
