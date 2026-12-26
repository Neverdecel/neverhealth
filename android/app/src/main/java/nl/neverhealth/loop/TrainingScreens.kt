package nl.neverhealth.loop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** The training tab and the live screen (design canvas, artboards Training and Training live; ride). */

private val EN = Locale.UK
private val WHEN = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", EN)

/** Below Z1, then Z1 to Z5. */
private fun zoneColor(zone: Int): Color = if (zone <= 0) Dk.now.rest else ZONE_COLORS[zone - 1]

private fun zoneName(zone: Int): String = if (zone <= 0) "Rest" else "Z$zone"

private fun km(m: Double): String = String.format(EN, if (m < 100_000) "%.2f" else "%.1f", m / 1000)

private fun one(x: Double): String = String.format(EN, "%.1f", x)

// ── Start ───────────────────────────────────────────────────────────────────

data class TrainingStart(
    val zones: Zones,
    val sync: SyncLine,
    /** The newest phone recording, for one line under the buttons. */
    val last: PhoneTraining?,
    /** A training is still being saved: no new start yet. */
    val saving: Boolean = false,
    /** Where the Loop sits at the next training: the last choice. */
    val placement: Placement = Placement.WRIST,
    /** The heart rates of [zones] that the app estimated: "maxHr" and "restingHr". */
    val estimated: Set<String> = emptySet(),
)

@Composable
fun TrainingScreen(s: TrainingStart, onStart: (Sport) -> Unit, onFix: () -> Unit, onPlacement: (Placement) -> Unit = {}) {
    // The buttons are in the middle of the room between the zones and the last training. Without room, the page scrolls.
    GrownText { BoxWithConstraints(Modifier.fillMaxSize().background(Dk.bg)) { Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight), verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Text("Training", style = figure, fontSize = 22.sp, color = Dk.ink, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp))
            ZoneLadder(s.zones, s.estimated, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp))
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                StartButton(Sport.RIDE, primary = true, enabled = !s.sync.blocked && !s.saving) { onStart(Sport.RIDE) }
                StartButton(Sport.WORKOUT, primary = false, enabled = !s.sync.blocked && !s.saving) { onStart(Sport.WORKOUT) }
            }
            Spacer(Modifier.height(22.dp))
            PlacementSwitch(s.placement, enabled = !s.saving, onPlacement)
            Spacer(Modifier.height(16.dp))
            if (s.sync.blocked) {
                Text(
                    "Fix Bluetooth", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Dk.bg,
                    modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(Dk.amber).clickable(role = Role.Button) { onFix() }
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(if (s.sync.stale) Dk.amber else Dk.ready))
                    Text(if (s.saving) "Saving the training…" else "Loop · read ${s.sync.text}", fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(start = 7.dp))
                }
            }
        }
        if (s.last != null) LastTraining(s.last, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) else Spacer(Modifier)
    } } }
}

/** Wrist or upper arm. For the upper arm, the app tells the band at the start and sets the wrist again at the stop. */
@Composable
private fun PlacementSwitch(placement: Placement, enabled: Boolean, onPick: (Placement) -> Unit) {
    val name: @Composable (Modifier) -> Unit = { modifier ->
        Text("LOOP ON", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = Dk.ink2, modifier = modifier)
    }
    val switch: @Composable () -> Unit = {
        Row(Modifier.panel(20.dp).padding(3.dp)) {
            for (p in Placement.entries) {
                val on = p == placement
                Text(
                    p.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (on) Dk.bg else Dk.ink2,
                    modifier = Modifier.clip(RoundedCornerShape(17.dp)).background(if (on) Dk.ink else Color.Transparent)
                        .clickable(enabled = enabled && !on, role = Role.RadioButton, onClickLabel = "Loop on the ${p.label.lowercase(EN)}") { onPick(p) }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
    if (largeText()) Column(horizontalAlignment = Alignment.CenterHorizontally) {
        name(Modifier.padding(bottom = 6.dp))
        switch()
    } else Row(verticalAlignment = Alignment.CenterVertically) {
        name(Modifier.padding(end = 10.dp))
        switch()
    }
}

@Composable
private fun ZoneLadder(z: Zones, estimated: Set<String>, modifier: Modifier) {
    val ranges = (1..5).map { i -> if (i == 5) "${z.from[4]}+" else "${z.from[i - 1]}–${z.from[i] - 1}" }
    val nameStyle = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
    // The texts set the width of their columns, thus they fit at each text size.
    val nameW = if (grownText()) textWidth(listOf("Z5"), nameStyle) else 26.dp
    val rangeW = if (grownText()) textWidth(ranges, figure.copy(fontSize = 14.sp)) else 64.dp
    Column(
        modifier.fillMaxWidth().panel(22.dp).padding(14.dp)
            .semantics(mergeDescendants = true) { contentDescription = "Heart rate zones: " + (5 downTo 1).joinToString { "zone $it from ${z.from[it - 1]}" } },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (i in 5 downTo 1) {
            Row(if (grownText()) Modifier.heightIn(min = 22.dp) else Modifier.height(22.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Z$i", style = LocalTextStyle.current.merge(nameStyle), color = Dk.label, modifier = Modifier.width(nameW))
                Box(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Box(Modifier.fillMaxWidth(0.4f + i * 0.1f).height(12.dp).clip(RoundedCornerShape(6.dp)).background(ZONE_COLORS[i - 1]))
                }
                Text(ranges[i - 1], style = figure, fontSize = 14.sp, color = Dk.ink, modifier = Modifier.width(rangeW), textAlign = TextAlign.End)
            }
        }
        Box(Modifier.fillMaxWidth().padding(top = 4.dp).height(1.dp).background(Dk.track))
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Rest ${z.rest}", fontSize = 11.sp, color = Dk.ink2)
            Text("Max ${z.max}", fontSize = 11.sp, color = Dk.ink2)
        }
        zoneEstimate(estimated)?.let { Text(it, fontSize = 11.sp, lineHeight = 16.sp, color = Dk.ink2) }
    }
}

@Composable
private fun StartButton(sport: Sport, primary: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val fill = if (primary) Dk.load else Dk.card
    val ink = if (primary) Dk.bg else Dk.ink
    val base = Modifier.size(150.dp)
    val glow = if (primary && enabled && Dk.now.dark) base.shadow(28.dp, CircleShape, ambientColor = Dk.load, spotColor = Dk.load) else base
    Column(
        glow.clip(CircleShape).background(if (enabled) fill else Dk.track)
            .then(if (primary) Modifier else Modifier.border(2.dp, Dk.past(Dk.load, 0.6f), CircleShape))
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Start ${sport.label.lowercase(EN)}") { onClick() },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Canvas(Modifier.size(38.dp)) { if (sport == Sport.RIDE) bike(if (enabled) ink else Dk.ink2) else pulse(if (enabled) ink else Dk.ink2) }
        // Not larger than the circle can hold.
        val size = with(LocalDensity.current) { minOf(20.sp.toDp(), 30.dp).toSp() }
        Text(sport.label, style = figure, fontSize = size, color = if (enabled) ink else Dk.ink2, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun LastTraining(t: PhoneTraining, modifier: Modifier) {
    val parts = listOfNotNull(
        clock(t.durationS.toInt()),
        t.distanceM?.takeIf { t.sport.gps }?.let { "${km(it)} km" },
        t.kmhAvg?.let { "${one(it)} km/h" },
        t.hrAvg?.let { "$it bpm" },
    ).map { if (grownText()) it.replace(' ', '\u00A0') else it } // a value and its unit stay on one line
    Column(modifier.fillMaxWidth().panel(18.dp).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("LAST · ${t.sport.label.uppercase(EN)} · ${t.start.format(WHEN)}", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.ink2)
        Text(parts.joinToString("  ·  "), style = figure, fontSize = 15.sp, color = Dk.ink, modifier = Modifier.padding(top = 3.dp))
    }
}

// ── Live ────────────────────────────────────────────────────────────────────

@Composable
fun TrainingLiveScreen(v: LiveView, onStop: () -> Unit) {
    // The screen stays on during a training.
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    // Stop has a fixed place at the bottom, outside the part that scrolls: it is always visible.
    GrownText { Column(Modifier.fillMaxSize().background(Dk.bg).padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val height = maxHeight
            val tight = grownText() || height < 540.dp
            Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (v.sport.gps) RideLive(v, height, tight) else WorkoutLive(v, height, tight)
            }
        }
        StopButton(onStop)
    } }
}

/**
 * The parts of the live screen under each other. The dial gets the height that the other parts leave free, at most
 * [dialSize]. When that is too little, [more] goes below the edge of the screen; its top stays visible, so the user sees
 * that the page scrolls.
 */
@Composable
private fun LiveParts(height: Dp, dialSize: Dp, time: @Composable () -> Unit, dial: @Composable () -> Unit, main: @Composable () -> Unit, more: @Composable () -> Unit) {
    val column: (@Composable () -> Unit) -> @Composable () -> Unit = { part -> { Column(horizontalAlignment = Alignment.CenterHorizontally) { part() } } }
    Layout(contents = listOf(column(time), dial, column(main), column(more))) { (timeM, dialM, mainM, moreM), constraints ->
        val wide = Constraints.fixedWidth(constraints.maxWidth)
        val t = timeM.single().measure(wide)
        val m = mainM.single().measure(wide)
        val x = moreM.single().measure(wide)
        val full = dialSize.roundToPx()
        val room = height.roundToPx() - t.height - m.height
        val side = if (room - x.height >= full * 0.7f) minOf(room - x.height, full)
            else (room - 44.dp.roundToPx()).coerceIn(140.dp.roundToPx(), full)
        val d = dialM.single().measure(Constraints.fixed(side, side))
        val parts = listOf(t, d, m, x)
        layout(constraints.maxWidth, parts.sumOf { it.height }) {
            var y = 0
            for (p in parts) {
                p.place((constraints.maxWidth - p.width) / 2, y)
                y += p.height
            }
        }
    }
}

/** Why there is no heart rate, under the dial: at a large text size it does not fit in the dial. */
@Composable
private fun NoHeartRate(v: LiveView) {
    if (v.hr == null) Text(noHeartRate(v), fontSize = 12.sp, color = Dk.amber, textAlign = TextAlign.Center)
}

private fun noHeartRate(v: LiveView) = v.band ?: "waiting for heart rate"

/** Ride: the heart rate in the top half, the speed in the bottom half, at the same size. */
@Composable
private fun RideLive(v: LiveView, height: Dp, tight: Boolean) = LiveParts(height, 272.dp, time = {
    Text(clock(v.elapsedS), style = figure, fontSize = 30.sp, color = Dk.ink, modifier = Modifier.padding(top = 12.dp).semantics { contentDescription = "Elapsed ${clock(v.elapsedS)}" })
}, dial = { HrDial(v, 272.dp, tight) }, main = {
    if (tight) NoHeartRate(v)
    Box(Modifier.fillMaxWidth().padding(top = 6.dp).height(1.dp).background(Dk.track))
    Column(Modifier.padding(top = 8.dp).semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        val speed = v.kmh
        Text(speed?.let(::one) ?: "–", style = figure, fontSize = 112.sp, lineHeight = 112.sp, color = Dk.ink, letterSpacing = (-3).sp)
        Text(
            when {
                !v.gpsAllowed -> "location is off or not allowed"
                speed == null -> "searching GPS…"
                else -> "km/h"
            },
            fontSize = 12.sp, color = if (speed == null) Dk.amber else Dk.ink2, textAlign = if (speed == null) TextAlign.Center else null,
        )
    }
}, more = {
    val stats = listOf(km(v.distanceM) to "KM", (v.kmhAvg?.let(::one) ?: "–") to "AVG KM/H", (v.hrAvg?.toString() ?: "–") to "AVG BPM", (v.skinC?.let(::one) ?: "–") to "SKIN °C")
    for (line in stats.chunked(if (largeText()) 2 else 4)) Row(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        for ((value, label) in line) Stat(value, label, Modifier.weight(1f))
    }
    ZoneTimes(v, Modifier.padding(top = 18.dp))
})

/** Workout: the approved Training live screen. */
@Composable
private fun WorkoutLive(v: LiveView, height: Dp, tight: Boolean) = LiveParts(height, 256.dp, time = {
    Text(clock(v.elapsedS), style = figure, fontSize = 44.sp, color = Dk.ink, modifier = Modifier.padding(top = 22.dp).semantics { contentDescription = "Elapsed ${clock(v.elapsedS)}" })
}, dial = { HrDial(v, 256.dp, tight) }, main = {
    if (tight) NoHeartRate(v)
    Row(Modifier.width(320.dp).padding(top = 4.dp)) {
        Stat(v.hrAvg?.toString() ?: "–", "AVG", Modifier.weight(1f))
        Stat(v.hrMax?.toString() ?: "–", "MAX", Modifier.weight(1f))
        Stat(v.skinC?.let(::one) ?: "–", "SKIN °C", Modifier.weight(1f))
    }
}, more = {
    ZoneTimes(v, Modifier.padding(top = 22.dp))
    Spark(v, Modifier.padding(top = 22.dp).fillMaxWidth().height(70.dp))
})

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = figure, fontSize = 24.sp, color = Dk.ink)
        Text(label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.ink2)
    }
}

/**
 * The dial of the design: 270°, a segment for each zone, the current zone bright, a dot at the heart rate. Its size comes
 * from [LiveParts]; [full] is the size in the design. [tight]: only the heart rate is in the ring, as large as fits. The
 * unit and the zone are in the opening at the bottom.
 */
@Composable
private fun HrDial(v: LiveView, full: Dp, tight: Boolean) {
    val color = zoneColor(v.zone)
    val desc = v.hr?.let { "Heart rate $it beats per minute, " + if (v.zone > 0) "zone ${v.zone}" else "below zone 1" } ?: (v.band ?: "Waiting for heart rate")
    val zone: @Composable (Modifier) -> Unit = { modifier ->
        Text(
            zoneName(v.zone), style = figure, fontSize = 16.sp, color = if (Dk.now.dark) color else Dk.bg,
            modifier = modifier.clip(RoundedCornerShape(50)).background(if (Dk.now.dark) color.copy(alpha = 0.18f) else color).padding(horizontal = 14.dp, vertical = 3.dp),
        )
    }
    BoxWithConstraints(Modifier.semantics { contentDescription = desc }, contentAlignment = Alignment.Center) {
        val side = maxWidth
        val big = with(LocalDensity.current) { if (tight) (side * 0.38f).toSp() else (84.dp * (side / full)).toSp() }
        Canvas(Modifier.fillMaxSize()) { zoneDial(v.zones, v.zone, v.hr) }
        val figure: @Composable () -> Unit = {
            Text(v.hr?.toString() ?: "–", style = figure, fontSize = big, lineHeight = big, color = Dk.ink, letterSpacing = (-2).sp)
        }
        if (tight) {
            figure()
            Row(Modifier.align(Alignment.BottomCenter), verticalAlignment = Alignment.CenterVertically) {
                Text("bpm", fontSize = 12.sp, color = Dk.ink2)
                if (v.hr != null) zone(Modifier.padding(start = 6.dp))
            }
        } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            figure()
            Text("bpm", fontSize = 12.sp, color = Dk.ink2)
            // The ring is narrow at this height: a long text gets two lines.
            if (v.hr == null) Text(noHeartRate(v), fontSize = 12.sp, lineHeight = 16.sp, color = Dk.amber, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp).widthIn(max = side * 0.55f))
            else zone(Modifier.padding(top = 6.dp))
        }
    }
}

private fun DrawScope.zoneDial(z: Zones, zone: Int, hr: Int?) {
    val u = size.minDimension / 100f
    val lo = z.from[0] - 20f
    val hi = z.max + 5f
    val bounds = listOf(lo) + z.from.map { it.toFloat() } + hi
    fun angle(bpm: Float) = ((bpm - lo) / (hi - lo)).coerceIn(0f, 1f) * 270f
    val r = 42f
    for (i in 0 until 6) {
        val from = angle(bounds[i])
        val sweep = (angle(bounds[i + 1]) - from - 1.2f).coerceAtLeast(0.5f)
        val c = zoneColor(i)
        drawArc(
            if (i == zone) c else Dk.idle(c), 135f + from, sweep, false,
            Offset((50 - r) * u, (50 - r) * u), Size(2 * r * u, 2 * r * u), style = Stroke((if (i == zone || Dk.now.dark) 6 else 3) * u, cap = StrokeCap.Butt),
        )
    }
    if (hr != null) {
        val a = Math.toRadians((135f + angle(hr.toFloat())).toDouble())
        val p = Offset((50 + r * cos(a)).toFloat() * u, (50 + r * sin(a)).toFloat() * u)
        drawCircle(zoneColor(zone).copy(alpha = 0.35f), 7.5f * u, p)
        drawCircle(Dk.bg, 5.2f * u, p)
        drawCircle(Dk.ink, 4.2f * u, p)
    }
}

@Composable
private fun ZoneTimes(v: LiveView, modifier: Modifier) {
    Column(modifier.fillMaxWidth().semantics(mergeDescendants = true) {
        contentDescription = "Time in zones: " + v.zoneS.mapIndexed { i, s -> "zone ${i + 1} ${clock(s)}" }.joinToString()
    }) {
        Row(Modifier.fillMaxWidth().height(10.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            val total = v.zoneS.sum()
            for (i in 0 until 5) {
                val w = if (total == 0) 1f else v.zoneS[i].toFloat()
                if (w > 0f) Box(Modifier.weight(w).fillMaxSize().clip(RoundedCornerShape(5.dp)).background(if (total == 0) Dk.track else ZONE_COLORS[i]))
            }
        }
        // Five times next to each other do not fit with large text, or with grown text after the first hour in a zone.
        val columns = if (largeText() || (grownText() && v.zoneS.any { it >= 3600 })) 3 else 5
        for (line in (0 until 5).chunked(columns)) Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            for (i in line) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(RoundedCornerShape(2.dp)).background(ZONE_COLORS[i]))
                    Text(clock(v.zoneS[i]), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink, modifier = Modifier.padding(start = 5.dp))
                }
            }
            if (line.size < columns) Spacer(Modifier.weight((columns - line.size).toFloat()))
        }
    }
}

/** The last 5 minutes of heart rate over the zone bands. */
@Composable
private fun Spark(v: LiveView, modifier: Modifier) {
    Canvas(modifier.semantics { contentDescription = "Heart rate, last 5 minutes" }) {
        val lo = v.zones.from[0] - 10f
        val hi = v.zones.max - 5f
        fun y(bpm: Float) = size.height - 4.dp.toPx() - ((bpm - lo) / (hi - lo)).coerceIn(0f, 1f) * (size.height - 8.dp.toPx())
        val tops = v.zones.from.map { it.toFloat() } + hi
        for (i in 0 until 5) {
            val top = y(tops[i + 1])
            drawRect(ZONE_COLORS[i].copy(alpha = 0.09f), Offset(0f, top), Size(size.width, y(tops[i]) - top))
        }
        val n = v.recent.size
        if (n < 2) return@Canvas
        val path = Path()
        var open = false
        v.recent.forEachIndexed { i, h ->
            if (h == null) { open = false; return@forEachIndexed }
            val p = Offset(i * size.width / (n - 1), y(h.toFloat()))
            if (open) path.lineTo(p.x, p.y) else path.moveTo(p.x, p.y)
            open = true
        }
        drawPath(path, zoneColor(v.zone).takeIf { v.zone > 0 } ?: Dk.ink2, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** Stop needs two taps, so a bump on the handlebar does not end a ride. */
@Composable
private fun StopButton(onStop: () -> Unit) {
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(3_000)
            armed = false
        }
    }
    Row(
        Modifier.padding(bottom = 22.dp, top = 12.dp).fillMaxWidth().height(58.dp).clip(RoundedCornerShape(29.dp))
            .background(if (armed) Dk.load else Dk.track)
            .clickable(role = Role.Button, onClickLabel = if (armed) "Stop the training" else "Stop") { if (armed) onStop() else armed = true },
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(16.dp).clip(RoundedCornerShape(3.dp)).background(if (armed) Dk.bg else Dk.ink))
        Text(if (armed) "Tap again to stop" else "Stop", style = figure, fontSize = 18.sp, color = if (armed) Dk.bg else Dk.ink, modifier = Modifier.padding(start = 10.dp))
    }
}

// ── Icons, on a 24 × 24 grid ────────────────────────────────────────────────

internal fun DrawScope.pulse(c: Color) {
    val u = size.width / 24f
    val p = Path().apply { moveTo(2 * u, 12 * u); lineTo(6 * u, 12 * u); lineTo(8.5f * u, 6 * u); lineTo(13 * u, 18 * u); lineTo(15.5f * u, 12 * u); lineTo(22 * u, 12 * u) }
    drawPath(p, c, style = Stroke(2 * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private fun DrawScope.bike(c: Color) {
    val u = size.width / 24f
    val s = Stroke(1.8f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawCircle(c, 4.2f * u, Offset(5.5f * u, 16 * u), style = s)
    drawCircle(c, 4.2f * u, Offset(18.5f * u, 16 * u), style = s)
    val frame = Path().apply {
        moveTo(5.5f * u, 16 * u); lineTo(9.5f * u, 9 * u); lineTo(16 * u, 9 * u); lineTo(18.5f * u, 16 * u)
        moveTo(5.5f * u, 16 * u); lineTo(11.5f * u, 16 * u); lineTo(16 * u, 9 * u)
        moveTo(9.5f * u, 9 * u); lineTo(8.5f * u, 6.5f * u); moveTo(7 * u, 6.5f * u); lineTo(10.5f * u, 6.5f * u)
        moveTo(16 * u, 9 * u); lineTo(15 * u, 5.5f * u); lineTo(17.5f * u, 5.5f * u)
    }
    drawPath(frame, c, style = s)
}
