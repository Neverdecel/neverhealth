package nl.neverhealth.loop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * The look of the laptop mockups (ui/mockups/nh.css): a sleep-lab recording printout. Paper and warm black,
 * heart red leads, sleep indigo supports, a salmon grid. Figures and titles in weight 800.
 */
@Immutable
data class NhColors(
    val bg: Color,
    val panel: Color,
    val ink: Color,
    val ink2: Color,
    val rule: Color,
    val grid: Color,
    val grid2: Color,
    val heart: Color,
    val sleep: Color,
    val hrv: Color,
    val wake: Color,
    /** Low to high intensity (activity, heart rate). */
    val ramp: List<Color>,
    val dark: Boolean,
)

val LightNh = NhColors(
    bg = Color(0xFFFFFAF7), panel = Color(0xFFFFFFFF), ink = Color(0xFF1C1414), ink2 = Color(0xFF6B5D5A),
    rule = Color(0xFFECDCD6), grid = Color(0xFFF8E6E0), grid2 = Color(0xFFF0C9BE),
    heart = Color(0xFFC62A2F), sleep = Color(0xFF3446A8), hrv = Color(0xFF00897B), wake = Color(0xFFC4B6B2),
    ramp = listOf(Color(0xFFF6D3C8), Color(0xFFEFA08C), Color(0xFFDC5A45), Color(0xFFA8202A), Color(0xFF640C15)),
    dark = false,
)

val DarkNh = NhColors(
    bg = Color(0xFF151012), panel = Color(0xFF1C1618), ink = Color(0xFFF4ECE8), ink2 = Color(0xFFA8999A),
    rule = Color(0xFF33272A), grid = Color(0xFF22191B), grid2 = Color(0xFF3A2628),
    heart = Color(0xFFF2564D), sleep = Color(0xFF7D8CF5), hrv = Color(0xFF1FAE95), wake = Color(0xFF5D5052),
    ramp = listOf(Color(0xFF3A1C20), Color(0xFF6E2328), Color(0xFFB63A36), Color(0xFFF06A54), Color(0xFFFFC6B3)),
    dark = true,
)

val LocalNh = staticCompositionLocalOf { LightNh }

object Nh {
    val colors: NhColors
        @Composable get() = LocalNh.current

    val title = TextStyle(fontSize = 28.sp, lineHeight = 31.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.5).sp)
    val figure = TextStyle(fontSize = 28.sp, lineHeight = 30.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.5).sp)
    val unit = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    val h2 = TextStyle(fontSize = 19.sp, lineHeight = 23.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.2).sp)
    val body = TextStyle(fontSize = 15.sp, lineHeight = 22.sp)
    val small = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
    val kicker = TextStyle(fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp)
}

@Composable
fun NhTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val c = if (dark) DarkNh else LightNh
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = c.heart, onPrimary = if (dark) c.bg else Color.White,
        secondary = c.ink, onSecondary = c.bg,
        background = c.bg, onBackground = c.ink, surface = c.bg, onSurface = c.ink,
        surfaceVariant = c.panel, onSurfaceVariant = c.ink2,
        surfaceContainerLowest = c.panel, surfaceContainerLow = c.panel, surfaceContainer = c.panel,
        surfaceContainerHigh = c.panel, surfaceContainerHighest = c.panel,
        outline = c.rule, outlineVariant = c.rule, error = c.heart,
    )
    val type = Typography().run {
        copy(
            headlineMedium = headlineMedium.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.4).sp),
            titleMedium = titleMedium.copy(fontWeight = FontWeight.Bold),
            titleLarge = titleLarge.copy(fontWeight = FontWeight.ExtraBold),
        )
    }
    MaterialTheme(colorScheme = scheme, typography = type) {
        CompositionLocalProvider(LocalNh provides c, content = content)
    }
}
