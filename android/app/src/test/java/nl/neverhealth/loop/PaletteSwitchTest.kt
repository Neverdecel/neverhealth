package nl.neverhealth.loop

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

/** A change of the palette while a screen is visible: Compose draws the screen again and then gets idle. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi", application = Application::class)
class PaletteSwitchTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @After
    fun dark() {
        Dk.now = DarkPalette
    }

    @Test
    fun visibleScreenTakesTheNewPalette() {
        val now = LocalDate.of(2026, 11, 10).atTime(17, 45)
        var seen = DarkPalette.bg
        compose.setContent {
            seen = Dk.bg
            TodayScreen(TodayState(now, SyncLine("17:41"), null), onFix = {})
        }
        for (look in listOf(PaperPalette, ClearPalette, DarkPalette)) {
            compose.runOnUiThread { Dk.now = look }
            compose.waitForIdle()
            assertEquals(look.bg, seen)
            assertEquals(look.sleep, Score.SLEEP.color)
            compose.onNodeWithText("Today").assertIsDisplayed()
        }
    }
}
