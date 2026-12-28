package nl.neverhealth.loop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.roundToInt

/** The tabs of the bottom menu (design canvas, artboards Trends, Training and Loop). Training: TrainingScreens.kt. */

private val EN = Locale.UK
private val SHORT = DateTimeFormatter.ofPattern("d MMM", EN)
private val HHMM = DateTimeFormatter.ofPattern("HH:mm")

enum class Tab(val label: String) { TODAY("Today"), TRENDS("Trends"), TRAINING("Training"), LOOP("Loop") }

@Composable
fun BottomBar(tab: Tab, onTab: (Tab) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Dk.bg).navigationBarsPadding().padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 10.dp)) {
        for (t in Tab.entries) {
            val on = t == tab
            val c = if (on) Dk.ink else Dk.ink2
            Column(
                Modifier.weight(1f).height(52.dp).clip(RoundedCornerShape(16.dp))
                    .clickable(role = Role.Tab) { onTab(t) }.semantics { contentDescription = t.label; selected = on },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                Canvas(Modifier.size(24.dp)) { icon(t, c) }
                Box(Modifier.padding(top = 5.dp).size(4.dp).clip(CircleShape).background(if (on) Dk.ink else Color.Transparent))
            }
        }
    }
}

/** The icons of the design, on a 24 × 24 grid. */
private fun DrawScope.icon(t: Tab, c: Color) {
    val u = size.width / 24f
    val stroke = Stroke(2 * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
    when (t) {
        Tab.TODAY -> {
            drawArc(c, 180f, 180f, false, Offset(4 * u, 8 * u), Size(16 * u, 16 * u), style = stroke)
            drawLine(c, Offset(12 * u, 16 * u), Offset(16 * u, 11 * u), 2 * u, StrokeCap.Round)
        }
        Tab.TRENDS -> {
            val p = Path().apply { moveTo(3 * u, 17 * u); lineTo(8 * u, 12 * u); lineTo(12 * u, 15 * u); lineTo(21 * u, 6 * u) }
            drawPath(p, c, style = stroke)
            val h = Path().apply { moveTo(15 * u, 6 * u); lineTo(21 * u, 6 * u); lineTo(21 * u, 12 * u) }
            drawPath(h, c, style = stroke)
        }
        Tab.TRAINING -> pulse(c)
        Tab.LOOP -> {
            drawRoundRect(c, Offset(7 * u, 3 * u), Size(10 * u, 18 * u), CornerRadius(5 * u), style = stroke)
            drawCircle(c, 2 * u, Offset(12 * u, 12 * u), style = stroke)
        }
    }
}

@Composable
private fun Title(text: String) =
    Text(text, style = figure, fontSize = 22.sp, color = Dk.ink, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 4.dp))

@Composable
private fun Kicker(text: String, modifier: Modifier = Modifier) =
    Text(text.uppercase(EN), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.ink2, modifier = modifier)

// ── Trends ──────────────────────────────────────────────────────────────────

enum class TrendRange(val label: String) { WEEK("Week"), MONTH("Month"), HALF_YEAR("6 months") }

private class Series(val label: String, val tint: () -> Color, val unit: String, val floor: Double, val get: (ScoreRow) -> Double?)

private val SERIES = listOf(
    Series("Sleep", { Dk.sleep }, "", 2.0) { it.sleep?.toDouble() },
    Series("Readiness", { Dk.ready }, "", 2.0) { it.readiness?.toDouble() },
    Series("Load", { Dk.load }, "", 2.0) { it.load?.toDouble() },
    Series("HRV", { Dk.label }, "ms", 3.0) { it.hrvMs },
    Series("RHR", { Dk.label }, "bpm", 1.5) { it.rhrBpm },
)

/** The score rows; the graphs need nothing else. */
data class TrendsState(val today: LocalDate, val rows: Map<LocalDate, ScoreRow>?)

/** [unusual]: the line of the card "Unusual periods" ([periodsLine]); null while loading. */
@Composable
fun TrendsScreen(state: TrendsState, unusual: String? = null, onUnusual: () -> Unit = {}) {
    var span by remember { mutableStateOf(TrendRange.MONTH) }
    val grown = grownText()
    GrownText { Column(Modifier.fillMaxSize().background(Dk.bg).verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        Title("Trends")
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp).fillMaxWidth().panel(14.dp).padding(4.dp)) {
            for (s in TrendRange.entries) {
                val on = s == span
                Box(
                    // With grown text, a longer name gets more room.
                    Modifier.weight(if (grown) s.label.length + 3f else 1f).then(if (grown) Modifier.heightIn(min = 36.dp) else Modifier.height(36.dp)).clip(RoundedCornerShape(10.dp)).background(if (on) Dk.now.chosen else Color.Transparent)
                        .clickable(role = Role.Tab) { span = s }.semantics { selected = on },
                    contentAlignment = Alignment.Center,
                ) { Text(s.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (on) Dk.now.chosenInk else Dk.ink2) }
            }
        }
        val rows = state.rows ?: return@Column
        if (rows.isEmpty()) {
            Note("The trends start after the first night with the new app.")
            return@Column
        }
        val buckets = buckets(state.today, span)
        for (s in SERIES) SeriesCard(s, buckets, rows, state.today)
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(buckets.first().first.format(SHORT), fontSize = 10.sp, color = Dk.ink2)
            Text(if (span == TrendRange.HALF_YEAR) "This week" else "Today", fontSize = 10.sp, color = Dk.ink2)
        }
        unusual?.let { PeriodsCard(it, onUnusual) }
    } }
}

/** The periods of a span, oldest first: days, or weeks (Monday to Sunday) for 6 months. */
private fun buckets(today: LocalDate, span: TrendRange): List<Pair<LocalDate, LocalDate>> = when (span) {
    TrendRange.WEEK -> (6 downTo 0).map { today.minusDays(it.toLong()).let { d -> d to d } }
    TrendRange.MONTH -> (29 downTo 0).map { today.minusDays(it.toLong()).let { d -> d to d } }
    TrendRange.HALF_YEAR -> {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        (25 downTo 0).map { monday.minusWeeks(it.toLong()).let { m -> m to m.plusDays(6) } }
    }
}

@Composable
private fun SeriesCard(s: Series, buckets: List<Pair<LocalDate, LocalDate>>, rows: Map<LocalDate, ScoreRow>, today: LocalDate) {
    val values = buckets.map { (a, b) ->
        generateSequence(a) { it.plusDays(1) }.takeWhile { !it.isAfter(b) }.mapNotNull { rows[it]?.let(s.get) }.toList()
            .takeIf { it.isNotEmpty() }?.average()
    }
    val shown = values.filterNotNull()
    // The normal range of the last 28 days before today, as everywhere else.
    val normal = Scores.normal(Scores.window(rows, today).map(s.get), s.floor)
    val avg = shown.takeIf { it.isNotEmpty() }?.average()
    val avgText = avg?.let { if (s.label == "RHR" || s.unit.isEmpty() || s.label == "HRV") it.roundToInt().toString() else String.format(EN, "%.1f", it) } ?: "–"
    Card(top = 10) {
        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = "${s.label}, average $avgText ${s.unit}".trim() + (normal?.let { ", normal range ${it.low.roundToInt()} to ${it.high.roundToInt()}" } ?: "")
        }, verticalAlignment = Alignment.Bottom) {
            Text(s.label.uppercase(EN), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp,
                color = if (s.unit.isEmpty()) s.tint() else Dk.ink2, modifier = Modifier.weight(1f))
            Text(avgText, style = figure, fontSize = 16.sp, color = Dk.ink)
            if (s.unit.isNotEmpty()) Text(" ${s.unit}", fontSize = 11.sp, color = Dk.ink2)
        }
        Canvas(Modifier.fillMaxWidth().height(44.dp).padding(top = 8.dp)) {
            val (lo, hi) = if (s.unit.isEmpty()) 0.0 to 100.0 else {
                val all = shown + listOfNotNull(normal?.low, normal?.high)
                if (all.isEmpty()) 0.0 to 1.0 else (all.min() - (all.max() - all.min()) * 0.4 - 1) to (all.max() + 1)
            }
            fun y(v: Double) = (size.height - ((v - lo) / (hi - lo)).coerceIn(0.0, 1.0) * size.height).toFloat()
            normal?.let { normalBand(y(it.high), y(it.low), 0.06f) }
            val gap = (if (values.size <= 7) 10 else 3).dp.toPx()
            val w = (size.width - gap * (values.size - 1)) / values.size
            values.forEachIndexed { i, v ->
                val h = if (v == null) 2.dp.toPx() else maxOf(2.dp.toPx(), size.height - y(v))
                val c = when {
                    v == null -> Dk.empty
                    i == values.lastIndex -> s.tint()
                    else -> Dk.past(s.tint(), 0.35f)
                }
                drawRoundRect(c, Offset(i * (w + gap), size.height - h), Size(w, h), CornerRadius(2.dp.toPx()))
            }
        }
    }
}

// ── Loop ────────────────────────────────────────────────────────────────────

/** A read of the band today: the time and whether it went well. */
data class SyncMark(val time: LocalTime, val ok: Boolean)

data class LoopState(
    val deviceId: String,
    val sync: SyncLine,
    /** Percent; known only after a connection in this session of the app. */
    val battery: Int?,
    val syncsToday: List<SyncMark>,
    /** Null: not counted yet. */
    val localDays: Int?,
    val pending: Int,
    /** Free and total bytes on the band at the last read. */
    val storage: Pair<Long, Long>?,
    /** Polar Flow is back on the phone: then Flow looks after the band, and the app only reads. */
    val flowInstalled: Boolean,
    val footer: String,
    /** Why old data stays on the band ([BandCleanup.notice]); normally null. */
    val cleanup: String? = null,
    /** The last firmware version that the band gave; null: not read yet. */
    val firmware: BandFirmware? = null,
    /** All that the phone holds; null: not counted yet. */
    val history: Stored? = null,
    /** The line of the card "About you" ([aboutLine]). */
    val about: String = "",
    /** False: the data stays on this phone, and there is no upload. */
    val bucket: Boolean = true,
    /** The backup file of an app without a bucket. */
    val backup: BackupView = BackupView(),
) {
    companion object {
        private val SYNC = Regex("""^(\d{2}:\d{2}):\d{2} (Sync vanaf .*: \d+ nieuw.*?(\d+) fouten|Uitlezen mislukt)""")

        /** A line of the app log that [syncs] uses: the log must not hide it ([Repeats]). */
        fun isMark(text: String) = SYNC.containsMatchIn("00:00:00 $text")

        /** The reads of the band in the day log of the app (the lines of SyncWorker). */
        fun syncs(lines: List<String>): List<SyncMark> = lines.mapNotNull { line ->
            val m = SYNC.find(line) ?: return@mapNotNull null
            val errors = m.groupValues[3].toIntOrNull()
            SyncMark(LocalTime.parse(m.groupValues[1]), errors == 0)
        }
    }
}

@Composable
fun LoopScreen(state: LoopState, onAbout: () -> Unit = {}, onShareLog: () -> Unit = {}, onBackup: () -> Unit = {}, onFix: () -> Unit) {
    GrownText { Column(Modifier.fillMaxSize().background(Dk.bg).verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        Title("Loop")
        Card(top = 8) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.width(44.dp).height(64.dp)) { band(if (state.sync.blocked) Dk.amber else Dk.ready) }
                Column(Modifier.padding(start = 16.dp).weight(1f)) {
                    Text("Loop ${state.deviceId}", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Dk.ink)
                    val (text, color) = when {
                        state.sync.blocked -> "Bluetooth is off or not allowed" to Dk.amber
                        state.sync.running -> "Reading the Loop" to Dk.ink2
                        state.sync.stale -> "No read for a while · ${state.sync.text}" to Dk.amber
                        else -> "Last read ${state.sync.text}" to Dk.ready
                    }
                    Text(text, fontSize = 12.sp, color = color, modifier = Modifier.padding(top = 3.dp))
                    state.battery?.let { b ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp).semantics(mergeDescendants = true) { contentDescription = "Battery $b percent" }) {
                            Canvas(Modifier.width(90.dp).height(6.dp)) {
                                drawRoundRect(Dk.track, cornerRadius = CornerRadius(size.height / 2))
                                drawRoundRect(if (b <= 15) Dk.amber else Dk.ink, size = Size(size.width * b / 100f, size.height), cornerRadius = CornerRadius(size.height / 2))
                            }
                            Text("$b%", fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                    state.firmware?.let { Text(it.line(), fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(top = 8.dp)) }
                }
            }
            if (state.sync.blocked) {
                Button(onClick = onFix, modifier = Modifier.padding(top = 12.dp), colors = ButtonDefaults.buttonColors(containerColor = Dk.amber, contentColor = Dk.bg)) {
                    Text("Fix", fontWeight = FontWeight.Bold)
                }
            }
        }
        Card {
            Kicker("Reads today", Modifier.padding(bottom = 10.dp))
            val desc = if (state.syncsToday.isEmpty()) "No reads today" else
                "${state.syncsToday.size} reads today: " + state.syncsToday.joinToString { it.time.format(HHMM) + if (it.ok) "" else " with errors" }
            Canvas(Modifier.fillMaxWidth().height(14.dp).semantics { contentDescription = desc }) {
                val cy = size.height / 2
                drawLine(Dk.track, Offset(0f, cy), Offset(size.width, cy), 2.dp.toPx(), StrokeCap.Round)
                for (m in state.syncsToday) {
                    val x = m.time.toSecondOfDay() / 86400f * size.width
                    drawCircle(if (m.ok) Dk.ready else Dk.amber, 5.dp.toPx(), Offset(x.coerceIn(5.dp.toPx(), size.width - 5.dp.toPx()), cy))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf("00", "06", "12", "18", "24").forEach { Text(it, fontSize = 10.sp, color = Dk.ink2) }
            }
        }
        Card {
            Kicker("Where your data goes", Modifier.padding(bottom = 12.dp))
            val way = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                contentDescription = "From the Loop to this phone${state.localDays?.let { ", ${dayCount(it)}" }.orEmpty()}." + if (state.bucket) " Then encrypted to your bucket, all data." else ""
            }
            // With large text, the three places do not fit next to each other: they go under each other.
            if (largeText()) Column(way, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StopRow("Loop", "band") {}
                StopRow("Phone", state.localDays?.let(::dayCount) ?: "…") { Arrow() }
                if (state.bucket) StopRow("Bucket", "all") { Arrow(lock = true) }
            } else Row(way, verticalAlignment = Alignment.CenterVertically) {
                Stop("Loop", "band", Modifier.weight(1f))
                Arrow()
                Stop("Phone", state.localDays?.let(::dayCount) ?: "…", Modifier.weight(1f))
                if (state.bucket) {
                    Arrow(lock = true)
                    Stop("Bucket", "all", Modifier.weight(1f))
                }
            }
            if (state.bucket) Row(Modifier.fillMaxWidth().padding(top = 14.dp)) {
                Text("Waiting to upload", fontSize = 13.sp, color = Dk.ink2, modifier = Modifier.weight(1f))
                Text(if (state.pending == 0) "nothing" else "${state.pending} files", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink,
                    modifier = Modifier.padding(start = 10.dp))
            }
            state.history?.let { HistoryLine(it) }
            state.storage?.let { (free, total) ->
                val used = (total - free).coerceAtLeast(0)
                val frac = if (total > 0) used.toFloat() / total else 0f
                val grown = grownText()
                val line = Modifier.fillMaxWidth().padding(top = 8.dp).semantics(mergeDescendants = true) {
                    contentDescription = "Storage on the Loop: ${mb(used)} of ${mb(total)} megabytes used"
                }
                val name: @Composable (Modifier) -> Unit = { Text("Storage on the Loop", fontSize = 13.sp, color = Dk.ink2, modifier = it) }
                val value: @Composable (Modifier) -> Unit = { modifier ->
                    Canvas(modifier.height(5.dp)) {
                        drawRoundRect(Dk.track, cornerRadius = CornerRadius(size.height / 2))
                        drawRoundRect(if (frac >= 0.8f) Dk.amber else Dk.ink2, size = Size(size.width * frac.coerceIn(0f, 1f), size.height),
                            cornerRadius = CornerRadius(size.height / 2))
                    }
                    Text("${mb(used)} / ${mb(total)} MB", fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        color = if (frac >= 0.8f) Dk.amber else Dk.ink, modifier = Modifier.padding(start = 10.dp))
                }
                if (grown) Column(line) {
                    name(Modifier)
                    Row(verticalAlignment = Alignment.CenterVertically) { value(Modifier.weight(1f)) }
                } else Row(line, verticalAlignment = Alignment.CenterVertically) {
                    name(Modifier.weight(1f))
                    value(Modifier.width(56.dp))
                }
            }
        }
        if (!state.bucket) BackupCard(state.backup, onBackup)
        AboutCard(state.about, onAbout)
        // The card below says more, when the band is almost full.
        state.cleanup?.takeIf { !BandCleanup.almostFull(state.storage) }?.let {
            Card { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.amber) }
        }
        if (BandCleanup.almostFull(state.storage)) {
            Card {
                Text("The Loop is almost full", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Dk.amber)
                Text("A full Loop cannot store new data. " + if (state.bucket) "The app could not delete enough old data from it. On your laptop, run: " +
                    "uv run neverhealth phone-log. The lines with \"Opruimen\" give the reason."
                    else if (state.backup.file == null || state.backup.onPhone) "The app deletes old data from the Loop only when it is in a backup outside this phone. To set this up, tap Backup."
                    else "The app deletes old data from the Loop when it is in your backup for more than one day. It tries this again by itself.",
                    fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(top = 6.dp))
            }
        }
        if (state.flowInstalled) {
            Card {
                Text("Polar Flow is on this phone", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Dk.amber)
                Text("Flow reads the Loop and then deletes the data on the Loop, so this app does not get everything. " +
                    "While Flow is here, the app only reads. Uninstall Flow to let the app look after the Loop again.",
                    fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(top = 6.dp))
            }
        }
        Note(state.footer)
        // With a bucket, `neverhealth phone-log` gives the log.
        if (!state.bucket) TextButton(onClick = onShareLog, modifier = Modifier.padding(start = 8.dp)) {
            Text("Share the app log", fontSize = 13.sp, color = Dk.ink2, fontWeight = FontWeight.SemiBold)
        }
    } }
}

private fun mb(bytes: Long) = String.format(EN, "%.1f", bytes / 1_000_000.0)

@Composable
private fun Stop(name: String, sub: String, modifier: Modifier) = Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
    Text(name.uppercase(EN), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = Dk.ink)
    Text(sub, fontSize = 11.sp, color = Dk.ink2, modifier = Modifier.padding(top = 3.dp))
}

/** A place with large text: the arrow to it, its name and what it holds, in one row. */
@Composable
private fun StopRow(name: String, sub: String, arrow: @Composable () -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.width(40.dp).height(32.dp)) { arrow() }
    Text(name.uppercase(EN), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = Dk.ink, modifier = Modifier.weight(1f))
    Text(sub, fontSize = 11.sp, color = Dk.ink2)
}

@Composable
private fun Arrow(lock: Boolean = false) = Canvas(Modifier.width(28.dp).height(32.dp)) {
    val cy = size.height * 0.75f
    drawLine(Dk.ink2, Offset(0f, cy), Offset(size.width - 2.dp.toPx(), cy), 1.5.dp.toPx(), StrokeCap.Round)
    val p = Path().apply { moveTo(size.width - 7.dp.toPx(), cy - 4.dp.toPx()); lineTo(size.width - 2.dp.toPx(), cy); lineTo(size.width - 7.dp.toPx(), cy + 4.dp.toPx()) }
    drawPath(p, Dk.ink2, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    if (lock) {
        val w = 8.dp.toPx()
        val x = size.width / 2 - w / 2 - 2.dp.toPx()
        // The lock above the line: the data leaves the phone encrypted.
        val top = cy - 17.dp.toPx()
        drawArc(Dk.ready, 180f, 180f, false, Offset(x + 1.5.dp.toPx(), top), Size(w - 3.dp.toPx(), 7.dp.toPx()), style = Stroke(1.5.dp.toPx()))
        drawRoundRect(Dk.ready, Offset(x, top + 4.dp.toPx()), Size(w, 6.dp.toPx()), CornerRadius(1.5.dp.toPx()))
    }
}

/** The band, seen from the side of the sensor. */
private fun DrawScope.band(status: Color) {
    val w = size.width
    drawRoundRect(Dk.track, Offset(w * 0.18f, 0f), Size(w * 0.64f, size.height), CornerRadius(w * 0.32f))
    drawRoundRect(Dk.label, Offset(w * 0.18f, 0f), Size(w * 0.64f, size.height), CornerRadius(w * 0.32f), style = Stroke(1.5.dp.toPx()))
    drawCircle(status, 4.dp.toPx(), Offset(w / 2, size.height / 2))
}
