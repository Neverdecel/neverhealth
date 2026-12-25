package nl.neverhealth.loop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp

/** The colors of the screens. Contrast: text at least 4.5:1, marks at least 3:1 in the light palettes (PaletteTest). */
@Immutable
data class Palette(
    val dark: Boolean,
    val bg: Color,
    val card: Color,
    /** The hairline around a card; transparent: no line. */
    val edge: Color,
    val track: Color,
    val ink: Color,
    val ink2: Color,
    val label: Color,
    /** The chosen day in the strip of the week. */
    val picked: Color,
    val pickedInk: Color,
    /** The chosen period in Trends. */
    val chosen: Color,
    val chosenInk: Color,
    /** The mark of a day without a value. */
    val empty: Color,
    val sleep: Color,
    val ready: Color,
    val load: Color,
    val energy: Color,
    val amber: Color,
    /** Amber for a mark without text: 3:1 is sufficient, thus it can be a real amber on a light card. */
    val amberMark: Color,
    val stageWake: Color,
    val stageRem: Color,
    val stageLight: Color,
    val stageDeep: Color,
    /** Below Z1. */
    val rest: Color,
    /** Z1 to Z5. */
    val zones: List<Color>,
)

val DarkPalette = Palette(
    dark = true,
    bg = Color(0xFF141012), card = Color(0xFF1D1719), edge = Color.Transparent, track = Color(0xFF2B2326),
    ink = Color(0xFFF4ECE8), ink2 = Color(0xFFA8999A), label = Color(0xFFD9CFCB),
    picked = Color(0xFF2A2225), pickedInk = Color.White, chosen = Color(0xFF3A3033), chosenInk = Color(0xFFF4ECE8), empty = Color(0xFF3A3033),
    sleep = Color(0xFF8C9BFF), ready = Color(0xFF2FD1A8), load = Color(0xFFFF6B57), energy = Color(0xFFC6E36B), amber = Color(0xFFF5B544), amberMark = Color(0xFFF5B544),
    stageWake = Color(0xFFD9CFCB), stageRem = Color(0xFFC3CAFF), stageLight = Color(0xFF8C9BFF), stageDeep = Color(0xFF4F5BD5),
    rest = Color(0xFF5D5052),
    zones = listOf(Color(0xFF9A8F8C), Color(0xFFE8C15F), Color(0xFFFF9A4D), Color(0xFFFF6B57), Color(0xFFFF3D6B)),
)

/** Light A, "Paper": the printout of a sleep recording. Cream paper, brown ink, and the colors of printing ink. */
val PaperPalette = Palette(
    dark = false,
    bg = Color(0xFFF3E9DA), card = Color(0xFFFFFAF0), edge = Color(0xFFD9C7AE), track = Color(0xFFE8DBC8),
    ink = Color(0xFF2B1B16), ink2 = Color(0xFF66544B), label = Color(0xFF46362F),
    picked = Color(0xFFE3D3BC), pickedInk = Color(0xFF2B1B16), chosen = Color(0xFF2B1B16), chosenInk = Color(0xFFFFFAF0), empty = Color(0xFF94836F),
    sleep = Color(0xFF3B4A9E), ready = Color(0xFF1E6650), load = Color(0xFFA8332A), energy = Color(0xFF566114), amber = Color(0xFF8A5200), amberMark = Color(0xFFB26A00),
    stageWake = Color(0xFF94836F), stageRem = Color(0xFF9A6FAE), stageLight = Color(0xFF5C6DBE), stageDeep = Color(0xFF28346F),
    rest = Color(0xFF66544B),
    zones = listOf(Color(0xFF75675F), Color(0xFF866200), Color(0xFFA84E08), Color(0xFFA8332A), Color(0xFF8A1450)),
)

/** Light B, "Clear": cool grey, white cards without a line, near-black ink and full colors. */
val ClearPalette = Palette(
    dark = false,
    bg = Color(0xFFEEF1F5), card = Color(0xFFFFFFFF), edge = Color.Transparent, track = Color(0xFFDFE4EB),
    ink = Color(0xFF0F141B), ink2 = Color(0xFF4E5966), label = Color(0xFF2B3440),
    picked = Color(0xFFCBD4E0), pickedInk = Color(0xFF0F141B), chosen = Color(0xFF0F141B), chosenInk = Color(0xFFFFFFFF), empty = Color(0xFF87919E),
    sleep = Color(0xFF3343D6), ready = Color(0xFF00705A), load = Color(0xFFCC2222), energy = Color(0xFF3F6B00), amber = Color(0xFF935200), amberMark = Color(0xFFBF7300),
    stageWake = Color(0xFF87919E), stageRem = Color(0xFFA05CD6), stageLight = Color(0xFF5B73F0), stageDeep = Color(0xFF1C2A9C),
    rest = Color(0xFF4E5966),
    zones = listOf(Color(0xFF5F6B78), Color(0xFF7D6200), Color(0xFFB34700), Color(0xFFCC2222), Color(0xFFA3006B)),
)

/**
 * The colors in use. A change of [now] draws all screens again, also what a Canvas draws. The dark values of the
 * see-through colors are the arguments, thus the dark screens do not change.
 */
object Dk {
    var now by mutableStateOf(DarkPalette)

    val bg get() = now.bg
    val card get() = now.card
    val track get() = now.track
    val ink get() = now.ink
    val ink2 get() = now.ink2
    val label get() = now.label
    val picked get() = now.picked
    val empty get() = now.empty
    val sleep get() = now.sleep
    val ready get() = now.ready
    val load get() = now.load
    val energy get() = now.energy
    val amber get() = now.amber
    val amberMark get() = now.amberMark

    /** A bar of an earlier day, or the arc of the normal range. */
    fun past(c: Color, dark: Float) = c.copy(alpha = if (now.dark) dark else PAST)

    /** The normal range on a gauge, and the dashed lines at the limits of the words. */
    fun range(dark: Float) = ink.copy(alpha = if (now.dark) dark else RANGE)

    /** A zone that is not the zone of this moment. */
    fun idle(c: Color) = c.copy(alpha = if (now.dark) 0.3f else IDLE)

    const val PAST = 0.72f
    const val RANGE = 0.55f
    const val IDLE = 0.8f
}

/** The background of a card. */
internal fun Modifier.panel(corner: Dp): Modifier = RoundedCornerShape(corner).let { shape ->
    clip(shape).background(Dk.card).then(if (Dk.now.edge == Color.Transparent) Modifier else Modifier.border(1.dp, Dk.now.edge, shape))
}



/** The normal range behind a graph. In light, a line at its two limits makes it visible in the sun. */
internal fun DrawScope.normalBand(top: Float, bottom: Float, dark: Float) {
    drawRoundRect(Dk.ink.copy(alpha = if (Dk.now.dark) dark else 0.06f), Offset(0f, top), Size(size.width, bottom - top), CornerRadius(4.dp.toPx()))
    if (!Dk.now.dark) for (y in listOf(top, bottom)) drawLine(Dk.range(0f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
}

// ── Large text ──────────────────────────────────────────────────────────────

/** Text a step larger than normal: a fixed height does not fit any more. */
@Composable
internal fun grownText(): Boolean = LocalDensity.current.fontScale > 1.1f

/** Text so large that columns next to each other do not fit on 360 dp: they go under each other. */
@Composable
internal fun largeText(): Boolean = LocalDensity.current.fontScale >= 1.4f

/** The width of a column that shows the longest of [texts] on one line. */
@Composable
internal fun textWidth(texts: List<String>, style: TextStyle): Dp {
    val tm = rememberTextMeasurer()
    val full = LocalTextStyle.current.merge(style)
    return with(LocalDensity.current) { (texts.maxOf { tm.measure(it, full, softWrap = false).size.width } + 1).toDp() }
}

/** With grown text, each text gets the line height of its own size, not the 24 sp of the Material body text. */
@Composable
internal fun GrownText(content: @Composable () -> Unit) {
    if (!grownText()) content()
    else CompositionLocalProvider(LocalTextStyle provides LocalTextStyle.current.copy(lineHeight = TextUnit.Unspecified), content = content)
}
