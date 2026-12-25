package nl.neverhealth.loop

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.core.view.WindowCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config as Sdk
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * The real activity takes the dark or light setting of the phone, at the start and while it is open. The SDK classes do not load
 * here, thus the activity shows the screen without settings or a ride: these two do not touch the Loop.
 */
@RunWith(RobolectricTestRunner::class)
@Sdk(sdk = [35], qualifiers = "w360dp-h800dp-notnight-xhdpi", application = Application::class)
class AppLookTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var app: ActivityController<MainActivity>

    @After
    fun tearDown() {
        close()
        TrainingState.live.value = null
    }

    /** Without a screen that reads the colors, back to dark: a closed screen that must draw again keeps the next test waiting. */
    private fun close() {
        app.get().setContentView(View(app.get()))
        compose.waitForIdle()
        Dk.now = DarkPalette
        compose.waitForIdle()
        app.pause().stop().destroy()
    }

    private fun start(night: Boolean) {
        RuntimeEnvironment.setQualifiers(if (night) "+night" else "+notnight")
        app = Robolectric.buildActivity(MainActivity::class.java).setup()
        compose.waitForIdle()
    }

    private fun change(night: Boolean) {
        val config = Configuration(app.get().resources.configuration)
        config.uiMode = config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or
            if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        app.configurationChange(config)
        compose.waitForIdle()
    }

    private fun assertLook(dark: Boolean) {
        val window = app.get().window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        assertSame(if (dark) DarkPalette else LightPalette, Dk.now)
        assertEquals("dark icons in the status bar", !dark, bars.isAppearanceLightStatusBars)
        assertEquals("dark icons in the navigation bar", !dark, bars.isAppearanceLightNavigationBars)
        assertEquals(Dk.bg, Color((window.decorView.background as ColorDrawable).color))
    }

    @Test
    fun startsAsThePhoneIs() {
        for (night in listOf(false, true)) {
            start(night)
            assertLook(dark = night)
            if (!night) close()
        }
    }

    /** Android shows this window before the first line of the app runs. */
    @Test
    fun windowBeforeTheFirstScreenHasTheSameColor() {
        for ((night, look) in listOf(false to LightPalette, true to DarkPalette)) {
            start(night)
            val a = app.get()
            assertEquals(look.bg.toArgb(), a.getColor(R.color.window))
            val theme = a.resources.newTheme().apply { applyStyle(a.packageManager.getActivityInfo(a.componentName, 0).themeResource, true) }
            for (attr in listOf(android.R.attr.windowBackground, android.R.attr.windowSplashScreenBackground, android.R.attr.colorBackground)) {
                val t = theme.obtainStyledAttributes(intArrayOf(attr))
                assertEquals(look.bg.toArgb(), t.getColor(0, 0))
                t.recycle()
            }
            val t = theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowLightStatusBar))
            assertEquals(!look.dark, t.getBoolean(0, look.dark))
            t.recycle()
            if (!night) close()
        }
    }

    /** The same activity stays: also what only lives in the screen, such as the first tap on Stop. */
    @Test
    fun changeDuringARideKeepsTheRide() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("neverhealth", Context.MODE_PRIVATE).edit().putString("config",
            """{"endpoint":"https://example.invalid","bucket":"b","accessKeyId":"i","secretAccessKey":"s","publicKey":"","deviceId":"DEMO"}""").commit()
        Setup(ctx).finished = true
        TrainingState.live.value = Demo(LocalStore(tmp.newFolder()), LocalDate.of(2026, 11, 10), LocalDateTime.of(2026, 11, 10, 17, 45)).live(31 * 60 + 48)
        start(night = false)
        val before = app.get()
        compose.onNode(hasText("Stop")).performClick()
        compose.waitForIdle()
        for (night in listOf(true, false)) {
            change(night)
            assertLook(dark = night)
            assertSame(before, app.get())
            compose.onNode(hasText("31:48")).assertIsDisplayed()
            compose.onNode(hasText("Tap again to stop")).assertIsDisplayed()
        }
    }

    /** Today in the real activity, with the chosen day in the memory of the screen only. */
    @Test
    fun changeKeepsTheChosenDay() {
        start(night = false)
        val today = LocalDate.of(2026, 11, 10)
        val week = (6 downTo 0).map { DayView(today.minusDays(it.toLong()), null, null, null, emptyList(), null) }
        app.get().setContent {
            var day by remember { mutableStateOf(today) }
            NhTheme { TodayScreen(TodayState(today.atTime(17, 45), SyncLine("17:41"), week), onFix = {}, day = day, onDay = { day = it }) }
        }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Sunday 8 November")).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Sun 8 Nov")).assertIsDisplayed()
        change(night = true)
        assertLook(dark = true)
        compose.onNode(hasText("Sun 8 Nov")).assertIsDisplayed()
    }
}
