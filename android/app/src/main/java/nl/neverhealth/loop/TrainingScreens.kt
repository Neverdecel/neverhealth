package nl.neverhealth.loop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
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
private val REST_COLOR = Color(0xFF5D5052)

/** Below Z1, then Z1 to Z5. */
private fun zoneColor(zone: Int): Color = if (zone <= 0) REST_COLOR else ZONE_COLORS[zone - 1]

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
)

@Composable
fun TrainingScreen(s: TrainingStart, onStart: (Sport) -> Unit, onFix: () -> Unit, onPlacement: (Placement) -> Unit = {}) {
    Column(Modifier.fillMaxSize().background(Dk.bg)) {
        Text("Training", style = figure, fontSize = 22.sp, color = Dk.ink, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp))
        ZoneLadder(s.zones, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp))
        Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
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
        s.last?.let { LastTraining(it, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) }
    }
}

/** Wrist or upper arm. For the upper arm, the app tells the band at the start and sets the wrist again at the stop. */
@Composable
private fun PlacementSwitch(placement: Placement, enabled: Boolean, onPick: (Placement) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("LOOP ON", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = Dk.ink2, modifier = Modifier.padding(end = 10.dp))
        Row(Modifier.clip(RoundedCornerShape(20.dp)).background(Dk.card).padding(3.dp)) {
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
}

@Composable
private fun ZoneLadder(z: Zones, modifier: Modifier) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Dk.card).padding(14.dp)
            .semantics(mergeDescendants = true) { contentDescription = "Heart rate zones: " + (5 downTo 1).joinToString { "zone $it from ${z.from[it - 1]}" } },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (i in 5 downTo 1) {
            val range = if (i == 5) "${z.from[4]}+" else "${z.from[i - 1]}–${z.from[i] - 1}"
            Row(Modifier.height(22.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Z$i", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = Dk.label, modifier = Modifier.width(26.dp))
                Box(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Box(Modifier.fillMaxWidth(0.4f + i * 0.1f).height(12.dp).clip(RoundedCornerShape(6.dp)).background(ZONE_COLORS[i - 1]))
                }
                Text(range, style = figure, fontSize = 14.sp, color = Dk.ink, modifier = Modifier.width(64.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
        Box(Modifier.fillMaxWidth().padding(top = 4.dp).height(1.dp).background(Dk.track))
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Rest ${z.rest}", fontSize = 11.sp, color = Dk.ink2)
            Text("Max ${z.max}", fontSize = 11.sp, color = Dk.ink2)
        }
    }
}

@Composable
private fun StartButton(sport: Sport, primary: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val fill = if (primary) Dk.load else Dk.card
    val ink = if (primary) Dk.bg else Dk.ink
    val base = Modifier.size(150.dp)
    val glow = if (primary && enabled) base.shadow(28.dp, CircleShape, ambientColor = Dk.load, spotColor = Dk.load) else base
    Column(
        glow.clip(CircleShape).background(if (enabled) fill else Dk.track)
            .then(if (primary) Modifier else Modifier.border(2.dp, Dk.load.copy(alpha = 0.6f), CircleShape))
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Start ${sport.label.lowercase(EN)}") { onClick() },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Canvas(Modifier.size(38.dp)) { if (sport == Sport.RIDE) bike(if (enabled) ink else Dk.ink2) else pulse(if (enabled) ink else Dk.ink2) }
        Text(sport.label, style = figure, fontSize = 20.sp, color = if (enabled) ink else Dk.ink2, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun LastTraining(t: PhoneTraining, modifier: Modifier) {
    val parts = listOfNotNull(
        clock(t.durationS.toInt()),
        t.distanceM?.takeIf { t.sport.gps }?.let { "${km(it)} km" },
        t.kmhAvg?.let { "${one(it)} km/h" },
        t.hrAvg?.let { "$it bpm" },
    )
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Dk.card).padding(horizontal = 14.dp, vertical = 10.dp)) {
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
    Column(Modifier.fillMaxSize().background(Dk.bg).padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (v.sport.gps) RideLive(v) else WorkoutLive(v)
        Spacer(Modifier.weight(1f))
        StopButton(onStop)
    }
}

/** Ride: the heart rate in the top half, the speed in the bottom half, at the same size. */
@Composable
private fun RideLive(v: LiveView) {
    Text(clock(v.elapsedS), style = figure, fontSize = 30.sp, color = Dk.ink, modifier = Modifier.padding(top = 12.dp).semantics { contentDescription = "Elapsed ${clock(v.elapsedS)}" })
    HrDial(v, 272.dp, 84.sp)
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
            fontSize = 12.sp, color = if (speed == null) Dk.amber else Dk.ink2,
        )
    }
    Row(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Stat(km(v.distanceM), "KM", Modifier.weight(1f))
        Stat(v.kmhAvg?.let(::one) ?: "–", "AVG KM/H", Modifier.weight(1f))
        Stat(v.hrAvg?.toString() ?: "–", "AVG BPM", Modifier.weight(1f))
        Stat(v.skinC?.let(::one) ?: "–", "SKIN °C", Modifier.weight(1f))
    }
    ZoneTimes(v, Modifier.padding(top = 18.dp))
}

/** Workout: the approved Training live screen. */
@Composable
private fun WorkoutLive(v: LiveView) {
    Text(clock(v.elapsedS), style = figure, fontSize = 44.sp, color = Dk.ink, modifier = Modifier.padding(top = 22.dp).semantics { contentDescription = "Elapsed ${clock(v.elapsedS)}" })
    HrDial(v, 256.dp, 84.sp)
    Row(Modifier.width(320.dp).padding(top = 4.dp)) {
        Stat(v.hrAvg?.toString() ?: "–", "AVG", Modifier.weight(1f))
        Stat(v.hrMax?.toString() ?: "–", "MAX", Modifier.weight(1f))
        Stat(v.skinC?.let(::one) ?: "–", "SKIN °C", Modifier.weight(1f))
    }
    ZoneTimes(v, Modifier.padding(top = 22.dp))
    Spark(v, Modifier.padding(top = 22.dp).fillMaxWidth().height(70.dp))
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = figure, fontSize = 24.sp, color = Dk.ink)
        Text(label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.ink2)
    }
}

/** The dial of the design: 270°, a segment for each zone, the current zone bright, a dot at the heart rate. */
@Composable
private fun HrDial(v: LiveView, size: Dp, big: TextUnit) {
    val color = zoneColor(v.zone)
    val desc = v.hr?.let { "Heart rate $it beats per minute, " + if (v.zone > 0) "zone ${v.zone}" else "below zone 1" } ?: (v.band ?: "Waiting for heart rate")
    Box(Modifier.size(size).semantics { contentDescription = desc }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) { zoneDial(v.zones, v.zone, v.hr) }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(v.hr?.toString() ?: "–", style = figure, fontSize = big, lineHeight = big, color = Dk.ink, letterSpacing = (-2).sp)
            Text("bpm", fontSize = 12.sp, color = Dk.ink2)
            if (v.hr == null) {
                Text(v.band ?: "waiting for heart rate", fontSize = 12.sp, color = Dk.amber, modifier = Modifier.padding(top = 8.dp))
            } else {
                Text(
                    zoneName(v.zone), style = figure, fontSize = 16.sp, color = color,
                    modifier = Modifier.padding(top = 6.dp).clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.18f)).padding(horizontal = 14.dp, vertical = 3.dp),
                )
            }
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
            if (i == zone) c else c.copy(alpha = 0.3f), 135f + from, sweep, false,
            Offset((50 - r) * u, (50 - r) * u), Size(2 * r * u, 2 * r * u), style = Stroke(6 * u, cap = StrokeCap.Butt),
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
        Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            for (i in 0 until 5) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(RoundedCornerShape(2.dp)).background(ZONE_COLORS[i]))
                    Text(clock(v.zoneS[i]), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink, modifier = Modifier.padding(start = 5.dp))
                }
            }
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
