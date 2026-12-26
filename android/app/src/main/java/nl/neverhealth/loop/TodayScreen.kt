package nl.neverhealth.loop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The home screen of the redesign (design canvas "neverhealth redesign", artboard Main): one day at a time,
 * with the three scores as dials, the night values against the normal range, and the heart rate of the day.
 * The colors are in Palette.kt. Text in English.
 */

private val EN = Locale.UK
private val SHORT = DateTimeFormatter.ofPattern("EEE d MMM", EN)
private val FULL = DateTimeFormatter.ofPattern("EEEE d MMMM", EN)
private val WD = DateTimeFormatter.ofPattern("EEE", EN)
private val HHMM = DateTimeFormatter.ofPattern("HH:mm")

/** The state of the sync, short, for the top right corner. */
data class SyncLine(val text: String, val running: Boolean = false, val blocked: Boolean = false, val stale: Boolean = false)

/** One night value against the personal normal (floors as flags.py). */
data class Vital(val name: String, val value: Double?, val normal: Scores.Base?, val text: String) {
    val outside get() = value != null && normal != null && (value < normal.low || value > normal.high)
}

/** Everything the screen shows for one date. */
data class DayView(
    val date: LocalDate,
    val scores: ScoreRow?,
    val night: Night?,
    /** The night to the next date: its start can be before midnight. */
    val nextNight: Night?,
    val vitals: List<Vital>,
    val day: Today?,
    /** Energy of the date; for today until 23:59, for the screen to take the current minute. */
    val energy: Energy.Result? = null,
)

data class TodayState(
    val now: LocalDateTime,
    val sync: SyncLine,
    /** The last 7 dates, oldest first; null while loading. */
    val week: List<DayView>?,
    /** The planned read for a night of today that the band did not give yet ([NightWait]); null: no wait. */
    val nightRead: LocalDateTime? = null,
    /** The live heart rate and skin temperature while the app is open; null: no live connection. */
    val live: LiveNow? = null,
)

object TodayData {
    const val DAYS = 7

    private class VitalDef(val name: String, val floor: Double, val get: (Scores.NightIn) -> Double?, val format: (Double, Scores.Base?) -> String)

    private val VITALS = listOf(
        VitalDef("HRV", 3.0, { it.hrvRmssdMs }) { v, _ -> v.roundToInt().toString() },
        VitalDef("RHR", 1.5, { it.hrAvg }) { v, _ -> v.roundToInt().toString() },
        VitalDef("RESP", 0.4, { it.breathingRate }) { v, _ -> String.format(EN, "%.1f", v) },
        // Skin temperature: the difference with the normal value, when there is one.
        VitalDef("SKIN", 0.15, { it.skinTempC }) { v, n -> if (n == null) String.format(EN, "%.1f", v) else signed(v - n.median) },
        VitalDef("SLEEP", 0.4, { n -> n.asleepS?.let { it / 3600 } }) { v, _ -> hm((v * 3600).roundToLong()) },
    )

    /** Reads the local copy and the score rows; call off the main thread. */
    fun load(store: LocalStore, scores: ScoreStore, today: LocalDate, body: BodyData): List<DayView> {
        val rows = scores.all()
        val energy = Energy.inputs(store)
        val first = today.minusDays(DAYS - 1L)
        val nightsByDate = (0..DAYS + Scores.WINDOW_DAYS).mapNotNull { Days.night(store, today.plusDays(1).minusDays(it.toLong()), withHr = false) }
            .associateBy { it.date }
        val ins = nightsByDate.mapValues { Scores.nightIn(it.value) }
        return (0 until DAYS).map { i ->
            val d = first.plusDays(i.toLong())
            val night = ins[d]
            val hist = Scores.window(ins, d)
            val vitals = VITALS.map { v ->
                val value = night?.let(v.get)
                val normal = Scores.normal(hist.map(v.get), v.floor)
                Vital(v.name, value, normal, value?.let { v.format(it, normal) } ?: "–")
            }
            // The rest heart rate and raised limit of the score row: the screen does not read the 28 days again.
            val e = runCatching {
                Energy.day(d, energy, rows[d]?.hrMax, until = if (d == today) today.atTime(23, 59) else null,
                    restHr = rows[d]?.restDayHr, raisedLimit = rows[d]?.hrRaisedLimit, vo2max = ScoreRows.vo2max(body.on(d)))
            }.getOrNull()
            DayView(d, rows[d], nightsByDate[d], nightsByDate[d.plusDays(1)], vitals, Days.today(store, d), e)
        }
    }
}

/** Why today has no Sleep yet, and when the app reads the band again. */
fun nightNote(read: LocalDateTime, now: LocalDateTime): String =
    "The Loop has not finished last night yet. The app reads it again " +
        (if (read.isAfter(now)) "at ${read.format(HHMM)}." else "soon.")

fun signed(v: Double): String {
    val s = String.format(EN, "%.1f", abs(v))
    return when {
        s == "0.0" -> s
        v > 0 -> "+$s"
        else -> "−$s"
    }
}

fun hm(seconds: Long): String {
    val m = (seconds / 60.0).roundToLong()
    return "${m / 60}:${(m % 60).toString().padStart(2, '0')}"
}

fun thousands(n: Int): String = String.format(EN, "%,d", n)

internal val figure = TextStyle(fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp)

@Composable
fun TodayScreen(
    state: TodayState,
    onFix: () -> Unit,
    onOpen: ((Score, LocalDate) -> Unit)? = null,
    /** The chosen day, held by the caller so it stays after a detail screen. Null: today. */
    day: LocalDate? = null,
    onDay: ((LocalDate) -> Unit)? = null,
) {
    val week = state.week
    var own by remember(week?.lastOrNull()?.date) { mutableStateOf<LocalDate?>(null) }
    val chosen = day ?: own
    val picked = week?.indexOfFirst { it.date == chosen }?.takeIf { it >= 0 } ?: ((week?.size ?: 1) - 1)
    val view = week?.getOrNull(picked)
    val isToday = view == null || view.date == state.now.toLocalDate()
    GrownText { Column(
        Modifier.fillMaxSize().background(Dk.bg).verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
    ) {
        Header(if (isToday) "Today" else view!!.date.format(SHORT), state.sync)
        if (state.sync.blocked) Blocked(onFix)
        else if (isToday && state.live != null) LiveCard(state.live)
        if (week != null) {
            DateStrip(week, picked, state.now.toLocalDate()) { i -> week[i].date.let { if (onDay != null) onDay(it) else own = it } }
            if (view != null) {
                val open = onOpen?.let { o -> { score: Score -> o(score, view.date) } }
                Dials(view.scores, isToday, open)
                EnergyCard(view, if (isToday) state.now else null, open?.let { o -> { o(Score.ENERGY) } })
                if (view.night == null && view.day == null) {
                    Note(if (state.sync.running) "Reading the Loop. The first read can take a few minutes." else "No data from the Loop for this day.")
                } else {
                    if (view.night != null) Vitals(view)
                    else if (isToday && state.nightRead != null) Note(nightNote(state.nightRead, state.now))
                    DayCard(view, if (isToday) state.now else null)
                }
            }
        }
    } }
}

// ── Parts ───────────────────────────────────────────────────────────────────

@Composable
private fun Header(title: String, sync: SyncLine) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = figure, fontSize = 22.sp, color = Dk.ink, modifier = Modifier.weight(1f))
        val dot = when {
            sync.blocked || sync.stale -> Dk.amber
            sync.running -> Dk.ink2
            else -> Dk.ready
        }
        Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
        Text(sync.text, fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(start = 6.dp))
    }
}

/** The live heart rate and skin temperature of the band (docs/phone-app.md, "Live data"). */
@Composable
private fun LiveCard(live: LiveNow) {
    val status = when (live.phase) {
        LivePhase.LIVE -> "Live"
        LivePhase.PAUSED -> "Paused during a sync"
        LivePhase.CONNECTING -> "Connecting to the Loop…"
        LivePhase.AWAY -> "The Loop is not near"
        LivePhase.OFF -> ""
    }
    val ink = if (live.fresh) Dk.ink else Dk.ink2
    val desc = listOfNotNull(
        status,
        live.hr?.let { "heart rate $it beats per minute" },
        live.skinC?.let { "skin temperature ${String.format(EN, "%.1f", it)} degrees" },
    ).joinToString(", ")
    val state: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(if (live.phase == LivePhase.LIVE) Dk.load else Dk.ink2))
                Text(
                    if (live.phase == LivePhase.LIVE) "LIVE" else "NOW", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp,
                    color = Dk.ink2, modifier = Modifier.padding(start = 6.dp),
                )
            }
            if (live.phase != LivePhase.LIVE) Text(status, fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(top = 4.dp))
        }
    }
    val skin = live.skinC?.let { String.format(EN, "%.1f", it) }
    val card = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp).fillMaxWidth().panel(22.dp)
        .padding(horizontal = 16.dp, vertical = 12.dp).semantics(mergeDescendants = true) { contentDescription = desc }
    if (largeText()) {
        Column(card) {
            state(Modifier)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                LiveValue(live.hr?.toString(), "bpm", "HEART RATE", ink, side = Alignment.Start)
                LiveValue(skin, "°C", "SKIN", ink, side = Alignment.Start)
            }
        }
    } else {
        Row(card, verticalAlignment = Alignment.CenterVertically) {
            state(Modifier.weight(1f))
            LiveValue(live.hr?.toString(), "bpm", "HEART RATE", ink)
            LiveValue(skin, "°C", "SKIN", ink, Modifier.padding(start = 20.dp))
        }
    }
}

@Composable
private fun LiveValue(value: String?, unit: String, label: String, ink: Color, modifier: Modifier = Modifier, side: Alignment.Horizontal = Alignment.End) {
    Column(modifier, horizontalAlignment = side) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value ?: "–", style = figure, fontSize = 26.sp, color = ink)
            Text(unit, fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(start = 3.dp, bottom = 4.dp))
        }
        Text(label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.ink2)
    }
}

@Composable
private fun Blocked(onFix: () -> Unit) {
    Column(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().panel(22.dp).padding(16.dp),
    ) {
        Text("The app cannot reach the Loop", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Dk.amber)
        Text("Bluetooth is off, or the app may not use it.", fontSize = 13.sp, color = Dk.ink2, modifier = Modifier.padding(top = 4.dp))
        Button(
            onClick = onFix, modifier = Modifier.padding(top = 12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Dk.amber, contentColor = Dk.bg),
        ) { Text("Fix", fontWeight = FontWeight.Bold) }
    }
}

@Composable
private fun DateStrip(week: List<DayView>, picked: Int, today: LocalDate, onPick: (Int) -> Unit) {
    val grown = grownText()
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        week.forEachIndexed { i, d ->
            val on = i == picked
            val label = (if (d.date == today) "Today, " else "") + d.date.format(FULL)
            Column(
                Modifier.weight(1f).then(if (grown) Modifier.heightIn(min = 70.dp) else Modifier.height(70.dp)).clip(RoundedCornerShape(16.dp)).background(if (on) Dk.picked else Color.Transparent)
                    .clickable(role = Role.Tab, onClickLabel = label) { onPick(i) }
                    .semantics { contentDescription = label }.padding(vertical = if (grown) 6.dp else 0.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                Row(Modifier.height(24.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    val s = d.scores
                    listOf(s?.sleep to Dk.sleep, s?.readiness to Dk.ready, s?.load to Dk.load).forEach { (v, c) ->
                        val h = if (v == null) 3 else maxOf(3, (v / 100.0 * 24).roundToInt())
                        Box(Modifier.width(4.dp).height(h.dp).clip(RoundedCornerShape(2.dp)).background(if (v == null) Dk.empty else c))
                    }
                }
                Text(d.date.dayOfMonth.toString(), style = figure, fontSize = 15.sp, color = if (on) Dk.now.pickedInk else Dk.label, modifier = Modifier.padding(top = 5.dp))
                Text(d.date.format(WD).lowercase(EN).take(3), fontSize = 10.sp, letterSpacing = if (grown) 0.sp else 0.6.sp, color = Dk.ink2, modifier = Modifier.padding(top = 3.dp))
            }
        }
    }
}

/** The scores of a day: three dials and the Energy card. A tap opens the details. */
enum class Score(val label: String) {
    SLEEP("Sleep"), READINESS("Readiness"), LOAD("Load"), ENERGY("Energy");

    val color: Color get() = when (this) { SLEEP -> Dk.sleep; READINESS -> Dk.ready; LOAD -> Dk.load; ENERGY -> Dk.energy }

    /** Energy: the value 2 hours after the wake-up. Energy has no arc. */
    fun value(r: ScoreRow?) = when (this) { SLEEP -> r?.sleep; READINESS -> r?.readiness; LOAD -> r?.load; ENERGY -> r?.energy }
    fun low(r: ScoreRow?) = when (this) { SLEEP -> r?.sleepLow; READINESS -> r?.readinessLow; LOAD -> r?.loadLow; ENERGY -> null }
    fun high(r: ScoreRow?) = when (this) { SLEEP -> r?.sleepHigh; READINESS -> r?.readinessHigh; LOAD -> r?.loadHigh; ENERGY -> null }

    /** Where the value arc starts. Readiness: 50 is the normal of the user, thus its arc starts at the top. */
    val origin: Float get() = if (this == READINESS) 0.5f else 0f

    /** Readiness only: the nights so far while the early normal is building (fewer than 3), else null. */
    fun building(r: ScoreRow?): Int? = r?.readinessNights?.takeIf { this == READINESS && r.readiness == null && it < Scores.EARLY_MIN_NIGHTS }

    /** Readiness only: an early score (fewer than 14 nights, docs/scores.md "Early Readiness"). */
    fun early(r: ScoreRow?): Boolean = this == READINESS && r?.readiness != null && r.readinessEarly == true

    companion object {
        val DIALS = listOf(SLEEP, READINESS, LOAD)
    }
}

@Composable
private fun Dials(row: ScoreRow?, today: Boolean, onOpen: ((Score) -> Unit)?) {
    val open = { score: Score -> onOpen?.takeIf { row != null }?.let { { it(score) } } }
    if (largeText()) {
        // The name and the word do not fit under a dial: they go next to it.
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (score in Score.DIALS) Dial(score, row, 116, open(score), Modifier.fillMaxWidth(), today = today, beside = true)
        }
        return
    }
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 22.dp, bottom = 4.dp)) {
        for (score in Score.DIALS) Dial(score, row, 116, open(score), Modifier.weight(1f), today = today)
    }
}

/**
 * A 270° dial. The thin outer arc is the normal range of the score. Readiness shows "n/3" while it builds and
 * "early" under an early score; its value arc starts at the top, at the normal of the user. With [label], the
 * word of the value shows under the name. [beside]: the name and the word are at the right of the dial.
 */
@Composable
internal fun Dial(score: Score, row: ScoreRow?, sizeDp: Int, onClick: (() -> Unit)?, modifier: Modifier = Modifier, label: Boolean = true, today: Boolean = false,
    beside: Boolean = false) {
    val value = score.value(row)
    val low = score.low(row)
    val high = score.high(row)
    val building = score.building(row)
    val word = Reading.of(score, row, today)
    val early = score.early(row)
    val text = when {
        building != null -> "$building/${Scores.EARLY_MIN_NIGHTS}"
        value != null -> value.toString()
        else -> "–"
    }
    val desc = when {
        building != null -> "${score.label}: building the normal range, $building of ${Scores.EARLY_MIN_NIGHTS} nights"
        early -> "${score.label} $value, early score"
        value == null -> "${score.label}: no score"
        low != null && high != null -> "${score.label} $value, normal range ${low.roundToInt()} to ${high.roundToInt()}"
        else -> "${score.label} $value"
    } + (word?.let { ", ${it.text}" } ?: "")
    val click = if (onClick != null) Modifier.clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClickLabel = "Open ${score.label}") { onClick() } else Modifier
    val circle: @Composable () -> Unit = {
        Box(Modifier.size(sizeDp.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val frac = when {
                    building != null -> building.toFloat() / Scores.EARLY_MIN_NIGHTS
                    value != null -> value / 100f
                    else -> 0f
                }
                val origin = if (building == null && value != null) score.origin else 0f
                dial(score.color, frac, if (building == null) low else null, high, stroke = if (sizeDp > 130) 7f else 8f, origin = origin)
            }
            val big = if (sizeDp > 130) 48.sp else 36.sp
            Text(text, style = figure, fontSize = if (building != null || value == null) big * 0.66f else big, color = Dk.ink, modifier = Modifier.padding(top = 2.dp))
            if (early) {
                Text("early", fontSize = if (sizeDp > 130) 12.sp else 10.sp, letterSpacing = 0.8.sp, color = Dk.ink2,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = (sizeDp * 0.08f).dp))
            }
        }
    }
    val frame = modifier.then(click).semantics(mergeDescendants = true) { contentDescription = desc }
    if (beside) {
        Row(frame, verticalAlignment = Alignment.CenterVertically) {
            circle()
            Column(Modifier.padding(start = 18.dp)) {
                Text(score.label.uppercase(EN), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, color = score.color)
                word?.let { Text(it.text, fontSize = 12.sp, color = if (it.warn) Dk.amber else Dk.ink2, modifier = Modifier.padding(top = 2.dp)) }
            }
        }
    } else Column(frame, horizontalAlignment = Alignment.CenterHorizontally) {
        circle()
        if (label) {
            Text(score.label.uppercase(EN), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, color = score.color, modifier = Modifier.padding(top = 6.dp))
            Text(word?.text ?: " ", fontSize = 12.sp, color = if (word?.warn == true) Dk.amber else Dk.ink2, maxLines = 1, modifier = Modifier.padding(top = 3.dp, bottom = 4.dp))
        }
    }
}

/**
 * The dial on a canvas of any size: track, range arc (when [low] is given), value arc with a soft glow. The value
 * arc goes from [origin] to [frac]. With an origin above 0, a short mark shows the origin on the track.
 */
internal fun DrawScope.dial(color: Color, frac: Float, low: Double?, high: Double?, stroke: Float = 8f, origin: Float = 0f) {
    val u = size.minDimension / 100f
    fun arc(r: Float, from: Float, sweep: Float, w: Float, c: Color) = drawArc(
        c, startAngle = 135f + from, sweepAngle = sweep, useCenter = false,
        topLeft = Offset((50 - r) * u, (50 - r) * u), size = Size(2 * r * u, 2 * r * u),
        style = Stroke(w * u, cap = StrokeCap.Round),
    )
    arc(40f, 0f, 270f, stroke, Dk.track)
    if (low != null && high != null) {
        arc(47.5f, (low * 2.7).toFloat(), ((high - low) * 2.7).toFloat().coerceAtLeast(1f), stroke * 0.37f, Dk.past(color, 0.45f))
    }
    val from = 270f * minOf(origin, frac)
    val sweep = 270f * abs(frac - origin)
    if (sweep > 0f) {
        if (Dk.now.dark) {
            arc(40f, from, sweep, stroke + 6f, color.copy(alpha = 0.10f))
            arc(40f, from, sweep, stroke + 3f, color.copy(alpha = 0.16f))
        }
        arc(40f, from, sweep, stroke, color)
    }
    if (origin > 0f) {
        val a = Math.toRadians(135.0 + 270.0 * origin)
        val dir = Offset(kotlin.math.cos(a).toFloat(), kotlin.math.sin(a).toFloat())
        val c = Offset(50 * u, 50 * u)
        drawLine(Dk.ink.copy(alpha = 0.75f), c + dir * ((40f - stroke / 2 - 3f) * u), c + dir * ((40f + stroke / 2 + 3f) * u), 1.4f * u, cap = StrokeCap.Round)
    }
}

/** A card; with [onClick], a tap on the card opens a screen. */
@Composable
internal fun Card(top: Int = 12, onClick: (() -> Unit)? = null, clickLabel: String? = null, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.padding(start = 16.dp, end = 16.dp, top = top.dp).fillMaxWidth().clip(RoundedCornerShape(22.dp))
        .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = clickLabel) { onClick() } else Modifier)
        .panel(22.dp).padding(14.dp),
    content = content,
)

/** The night values as vertical gauges: the light band is the normal range, the dot is the night. */
@Composable
private fun Vitals(view: DayView) = Card(top = 14) {
    if (largeText()) {
        // Five columns are too narrow: one row for each value, with a horizontal gauge.
        for (v in view.vitals) Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).semantics(mergeDescendants = true) { contentDescription = spoken(v) },
            verticalAlignment = Alignment.CenterVertically) {
            val color = if (v.outside) Dk.amber else Dk.ink
            Text(v.name, fontSize = 10.sp, letterSpacing = 0.8.sp, color = Dk.ink2, modifier = Modifier.weight(0.3f))
            Canvas(Modifier.weight(0.4f).height(14.dp)) { rangeBar(v.value, v.normal?.low, v.normal?.high, color) }
            Text(v.text, style = figure, fontSize = 16.sp, color = if (v.value == null) Dk.ink2 else color, textAlign = TextAlign.End, modifier = Modifier.weight(0.3f))
        }
        return@Card
    }
    Row(Modifier.fillMaxWidth()) {
        for (v in view.vitals) {
            val color = if (v.outside) Dk.amber else Dk.ink
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) { contentDescription = spoken(v) }, horizontalAlignment = Alignment.CenterHorizontally) {
                Canvas(Modifier.width(16.dp).height(64.dp)) { gauge(v, color) }
                Text(v.text, style = figure, fontSize = 16.sp, color = if (v.value == null) Dk.ink2 else color, modifier = Modifier.padding(top = 8.dp))
                Text(v.name, fontSize = 10.sp, letterSpacing = 0.8.sp, color = Dk.ink2, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

private fun spoken(v: Vital) = "${v.name} ${v.text}" + when {
    v.value == null -> ", no value"
    v.normal == null -> ""
    v.outside -> ", outside your normal range"
    else -> ", inside your normal range"
}

private fun DrawScope.gauge(v: Vital, dot: Color) {
    val w = 6.dp.toPx()
    val cx = size.width / 2
    drawRoundRect(Dk.track, Offset(cx - w / 2, 0f), Size(w, size.height), CornerRadius(w / 2))
    val value = v.value ?: return
    val n = v.normal
    // The scale: the normal range in the middle, with room for the value.
    val (a, b) = if (n != null) {
        val pad = (n.high - n.low) * 0.6
        minOf(n.low - pad, value) to maxOf(n.high + pad, value)
    } else value * 0.8 to value * 1.2
    fun y(x: Double) = (size.height - ((x - a) / (b - a)).coerceIn(0.0, 1.0) * size.height).toFloat()
    if (n != null) {
        val top = y(n.high)
        drawRoundRect(Dk.range(0.22f), Offset(cx - w / 2 - 3.dp.toPx(), top), Size(w + 6.dp.toPx(), y(n.low) - top), CornerRadius(4.dp.toPx()))
    }
    val r = 5.dp.toPx()
    drawCircle(Dk.card, r + 2.dp.toPx(), Offset(cx, y(value).coerceIn(r, size.height - r)))
    drawCircle(dot, r, Offset(cx, y(value).coerceIn(r, size.height - r)))
}

/** Steps, active time, the heart rate of the day and a lane with the sleep and the trainings. */
@Composable
private fun DayCard(view: DayView, now: LocalDateTime?) = Card {
    val day = view.day
    val figures: @Composable () -> Unit = {
        Figure(day?.steps?.let(::thousands) ?: "–", "steps")
        Figure(day?.activeS?.let(::hm) ?: "–", "active")
    }
    if (largeText()) Column { figures() }
    else Row(horizontalArrangement = Arrangement.spacedBy(22.dp), verticalAlignment = Alignment.Bottom) { figures() }
    val start = view.date.atStartOfDay()
    fun x(t: LocalDateTime, width: Float) = (Duration.between(start, t).seconds / 86400f).coerceIn(0f, 1f) * width
    val hr = day?.hr.orEmpty()
    Canvas(Modifier.fillMaxWidth().height(92.dp).padding(top = 10.dp).semantics { contentDescription = "Heart rate over the day" }) {
        fun y(bpm: Float) = size.height - ((bpm - 40f) / 130f).coerceIn(0f, 1f) * (size.height - 4.dp.toPx())
        for (run in Days.runs(hr)) {
            if (run.size < 2) continue
            val line = Path()
            run.forEachIndexed { i, p -> if (i == 0) line.moveTo(x(p.ts, size.width), y(p.bpm)) else line.lineTo(x(p.ts, size.width), y(p.bpm)) }
            val area = Path().apply {
                addPath(line)
                lineTo(x(run.last().ts, size.width), size.height)
                lineTo(x(run.first().ts, size.width), size.height)
                close()
            }
            drawPath(area, Dk.load.copy(alpha = 0.14f))
            drawPath(line, Dk.load, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        if (now != null) {
            val nx = x(now, size.width)
            drawLine(Dk.ink.copy(alpha = 0.55f), Offset(nx, 0f), Offset(nx, size.height), 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 3.dp.toPx())))
        }
    }
    Canvas(Modifier.fillMaxWidth().padding(top = 8.dp).height(8.dp)) {
        val r = CornerRadius(size.height / 2)
        drawRoundRect(Dk.track, cornerRadius = r)
        val blocks = listOfNotNull(
            view.night?.let { Triple(it.start, it.end, Dk.sleep) },
            view.nextNight?.takeIf { it.start.toLocalDate() == view.date }?.let { Triple(it.start, it.end, Dk.sleep) },
        ) + day?.trainings.orEmpty().map { Triple(it.start, it.end, Dk.load) }
        for ((a, b, c) in blocks) {
            val l = x(a, size.width)
            val w = maxOf(x(b, size.width) - l, size.width * 0.012f)
            drawRoundRect(c, Offset(l, 0f), Size(w, size.height), r)
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        listOf("00", "06", "12", "18", "24").forEach { Text(it, fontSize = 10.sp, color = Dk.ink2) }
    }
    val lines = listOfNotNull(
        view.night?.let { "Asleep ${hm(it.sleepS)} · ${it.start.format(HHMM)}–${it.end.format(HHMM)}" },
        day?.trainings?.takeIf { it.isNotEmpty() }?.joinToString("\n") { t ->
            "Training ${t.start.format(HHMM)}, ${hm(t.durationS)}" + (t.hrAvg?.let { ", $it bpm" } ?: "")
        },
    )
    if (lines.isNotEmpty()) Text(lines.joinToString("\n"), fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(top = 10.dp))
}

/** A rounded value with its sign: +3, −5 or 0. */
fun signedInt(v: Double): String {
    val r = Scores.roundHalfUp(v)
    return when {
        r > 0 -> "+$r"
        r < 0 -> "−${-r}"
        else -> "0"
    }
}

/**
 * The Energy minute that a screen shows, [point]: this minute for today, else the last awake minute before the sleep of
 * the next night. The number, the curve with its dot, [low] and the split all end at this minute.
 */
internal class EnergyShown(val e: Energy.Result, val point: Energy.Point, val wake: LocalDateTime, val now: Boolean) {
    val value: Int get() = Scores.roundHalfUp(point.energy)

    /** The minutes of the graph, from the wake-up to [point]. */
    val curve: List<Energy.Point> get() = e.curve.filter { !it.ts.isBefore(wake) && !it.ts.isAfter(point.ts) }

    /**
     * The lowest awake value of [curve]. For a past day it can be higher than `energy_low` of the score row, which also
     * counts the wake moments after the start of the next night (docs/phone-app.md, "The split of the battery").
     */
    val low: Int? get() = curve.filter { it.awake }.minOfOrNull { it.energy }?.let(Scores::roundHalfUp)

    val time: String get() = if (now) "now" else "at ${point.ts.format(HHMM)}"
}

internal fun energyShown(e: Energy.Result?, date: LocalDate, now: LocalDateTime?): EnergyShown? {
    if (e == null) return null
    val wake = e.night?.end ?: date.atStartOfDay()
    // Without a minute after the wake-up, a past day has no value: a wake moment in the night is not its end.
    val point = (if (now != null) e.curve.lastOrNull { !it.ts.isAfter(now) }
        else e.curve.dropWhile { it.ts.isBefore(wake) }.takeWhile { it.awake }.lastOrNull()) ?: return null
    return EnergyShown(e, point, wake, now != null)
}

/** The night is known, but the app has no data after the wake-up: the band was off, or its battery was empty. */
internal const val NO_DAY_DATA = "No data from the Loop for this day after you woke up."

/**
 * The Energy battery: 5 bars of 20% (docs/scores.md, "The bars"). With 1 bar or none, the bars are amber: consider
 * going to bed.
 */
@Composable
internal fun Battery(value: Int, widthDp: Int, modifier: Modifier = Modifier) {
    val bars = Reading.bars(value)
    val fill = if (value <= Reading.ENERGY_LOW) Dk.amberMark else Dk.energy
    Canvas(modifier.size(widthDp.dp, (widthDp * 0.46f).dp)) {
        val line = size.height * 0.07f
        val cap = size.width * 0.06f
        val body = Size(size.width - cap - line, size.height - line)
        drawRoundRect(Dk.ink2, topLeft = Offset(line / 2, line / 2), size = body, cornerRadius = CornerRadius(size.height * 0.16f), style = Stroke(line))
        drawRoundRect(Dk.ink2, topLeft = Offset(size.width - cap, size.height * 0.32f), size = Size(cap, size.height * 0.36f), cornerRadius = CornerRadius(cap / 2))
        val pad = line * 2f
        val gap = size.width * 0.03f
        val w = (body.width - line - 2 * pad - 4 * gap) / 5
        val h = body.height - line - 2 * pad
        for (i in 0 until 5) {
            drawRoundRect(if (i < bars) fill else Dk.track, topLeft = Offset(line + pad + i * (w + gap), line + pad), size = Size(w, h),
                cornerRadius = CornerRadius(w * 0.18f))
        }
    }
}

/** The Energy curve from the wake-up to the shown minute. [guides]: dashed lines at the limits of the words. */
@Composable
internal fun EnergyCurve(s: EnergyShown, date: LocalDate, heightDp: Int, guides: Boolean = false, marks: List<LocalDateTime> = emptyList()) {
    val start = date.atStartOfDay()
    fun x(t: LocalDateTime, width: Float) = (Duration.between(start, t).seconds / 86400f).coerceIn(0f, 1f) * width
    val pts = s.curve
    // The battery scale: 0 to 100%.
    val bottom = 0.0
    Canvas(Modifier.fillMaxWidth().height(heightDp.dp).padding(top = 6.dp)) {
        fun y(v: Double) = size.height - ((v - bottom) / (100 - bottom)).toFloat().coerceIn(0f, 1f) * (size.height - 3.dp.toPx())
        drawLine(Dk.track, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
        if (guides) {
            // The limits of the words: 4 bars and more (above 60%) and 1 bar or none (20% and less).
            for (g in listOf(Reading.ENERGY_PLENTY - 1, Reading.ENERGY_LOW)) {
                if (g <= bottom) continue
                drawLine(Dk.range(0.22f), Offset(0f, y(g.toDouble())), Offset(size.width, y(g.toDouble())), 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())))
            }
        }
        if (pts.size >= 2) {
            val line = Path()
            pts.forEachIndexed { i, p -> if (i == 0) line.moveTo(x(p.ts, size.width), y(p.energy)) else line.lineTo(x(p.ts, size.width), y(p.energy)) }
            val area = Path().apply {
                addPath(line)
                lineTo(x(pts.last().ts, size.width), size.height)
                lineTo(x(pts.first().ts, size.width), size.height)
                close()
            }
            drawPath(area, Dk.energy.copy(alpha = 0.12f))
            drawPath(line, Dk.energy, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        // The stress periods while still (method version 6): a mark of 5 minutes on the base line.
        for (m in marks) {
            val x0 = x(m, size.width)
            val w = maxOf(2.dp.toPx(), x(m.plusMinutes(Stress.PERIOD_MIN.toLong()), size.width) - x0)
            drawRoundRect(Dk.amberMark, Offset(x0, size.height - 5.dp.toPx()), Size(w, 5.dp.toPx()), CornerRadius(1.dp.toPx()))
        }
        val dot = Offset(x(s.point.ts, size.width), y(s.point.energy))
        drawCircle(Dk.card, 5.dp.toPx(), dot)
        drawCircle(Dk.energy, 3.5.dp.toPx(), dot)
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        listOf("00", "06", "12", "18", "24").forEach { Text(it, fontSize = 10.sp, color = Dk.ink2) }
    }
}

/**
 * Energy (docs/scores.md, "Energy"): the value of this minute with its word, and the curve from the wake-up.
 * For a past date: the last awake minute. The parts are on the detail screen.
 */
@Composable
private fun EnergyCard(view: DayView, now: LocalDateTime?, onOpen: (() -> Unit)?) {
    val s = energyShown(view.energy, view.date, now)
    if (s == null) {
        if (view.energy?.night != null) Note(NO_DAY_DATA)
        return
    }
    val word = Reading.energy(s.value)
    val desc = "Energy ${s.value} percent, ${Reading.bars(s.value)} of 5 bars, ${s.time}" + (word?.let { ", ${it.text}" } ?: "")
    Card(onClick = onOpen, clickLabel = "Open Energy") {
        Column(Modifier.semantics(mergeDescendants = true) { contentDescription = desc }) {
            val large = largeText()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("ENERGY", fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, color = Dk.energy, modifier = if (large) Modifier.weight(1f) else Modifier)
                if (large) Text(s.time, fontSize = 12.sp, color = Dk.ink2)
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                Battery(s.value, 64)
                Text("${s.value}%", style = figure, fontSize = 28.sp, color = Dk.ink, modifier = Modifier.padding(start = 12.dp))
                if (word != null) {
                    Text(word.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = if (word.warn) Dk.amber else Dk.energy,
                        modifier = Modifier.padding(start = 10.dp))
                }
                Spacer(Modifier.weight(1f))
                if (!large) Text(s.time, fontSize = 12.sp, color = Dk.ink2)
            }
            EnergyCurve(s, view.date, 56)
        }
    }
}

@Composable
private fun Figure(value: String, unit: String) = Text(
    buildAnnotatedString {
        withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Dk.ink)) { append(value) }
        withStyle(SpanStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Dk.ink2)) { append(" $unit") }
    },
)

@Composable
internal fun Note(text: String) {
    if (text.isBlank()) return
    Text(text, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, textAlign = TextAlign.Start, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp))
}
