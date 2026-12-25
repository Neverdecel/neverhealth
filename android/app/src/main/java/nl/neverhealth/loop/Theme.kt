package nl.neverhealth.loop

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The Material parts of the screens, in the colors of [Dk]: Palette.kt is the only source of colors. */
@Composable
fun NhTheme(content: @Composable () -> Unit) {
    val c = Dk.now
    val base = if (c.dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = c.load, onPrimary = c.bg, secondary = c.ink, onSecondary = c.bg,
        background = c.bg, onBackground = c.ink, surface = c.bg, onSurface = c.ink,
        surfaceVariant = c.card, onSurfaceVariant = c.ink2,
        surfaceContainerLowest = c.card, surfaceContainerLow = c.card, surfaceContainer = c.card,
        surfaceContainerHigh = c.card, surfaceContainerHighest = c.card,
        outline = c.track, outlineVariant = c.track, error = c.load,
    )
    val type = Typography().run {
        copy(
            headlineMedium = headlineMedium.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.4).sp),
            titleMedium = titleMedium.copy(fontWeight = FontWeight.Bold),
            titleLarge = titleLarge.copy(fontWeight = FontWeight.ExtraBold),
        )
    }
    MaterialTheme(colorScheme = scheme, typography = type, content = content)
}
