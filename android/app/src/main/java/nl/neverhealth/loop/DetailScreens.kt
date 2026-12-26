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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The detail screens behind the three dials and the Energy card (design canvas, artboards Sleep, Readiness and
 * Load). Each screen shows the word of its score with the reason, the parts or inputs of the score, as
 * docs/scores.md calculates them, and the last 30 days.
 */

private val EN = Locale.UK
private val DAY = DateTimeFormatter.ofPattern("EEE d MMM", EN)
private val SHORT = DateTimeFormatter.ofPattern("d MMM", EN)
private val HHMM = DateTimeFormatter.ofPattern("HH:mm")

private object St {
    val wake get() = Dk.now.stageWake
    val rem get() = Dk.now.stageRem
    val light get() = Dk.now.stageLight
    val deep get() = Dk.now.stageDeep
}

/** Heart rate zones on the heart rate reserve (Karvonen), as the training mode: 50, 60, 70, 80 and 90 %. */
val ZONE_COLORS: List<Color> get() = Dk.now.zones

data class SleepPart(val name: String, val weight: Double, val score: Double?, val text: String)

data class InputView(
    val name: String,
    val weight: Double,
    /** In the units of the screen (HRV in ms, skin temperature as the difference with the normal value). */
    val value: Double?,
    val low: Double?,
    val high: Double?,
    val text: String,
    val points: Double?,
)

/**
 * The real share of each part in its score, in whole percents with the sum 100: the weight divided by the sum of the
 * weights used, as in Scores.kt. Null: [used] is false, thus the score does not count the part.
 */
internal fun shares(parts: List<Pair<Double, Boolean>>): List<Int?> {
    val sum = parts.sumOf { (weight, used) -> if (used) weight else 0.0 }
    if (sum <= 0) return parts.map { null }
    val whole = EnergySplit.whole(parts.map { (weight, used) -> if (used) 100 * weight / sum else 0.0 }, 100)
    return parts.mapIndexed { i, (_, used) -> whole[i].takeIf { used } }
}

internal fun sleepShares(parts: List<SleepPart>) = shares(parts.map { it.weight to (it.score != null) })

internal fun inputShares(inputs: List<InputView>) = shares(inputs.map { it.weight to (it.points != null) })

private fun shareText(share: Int?) = share?.let { "$it%" } ?: "–"

private fun shareSpoken(share: Int?) = share?.let { "$it percent of the score" } ?: "not in the score"

data class ZoneTime(val name: String, val fromBpm: Int, val minutes: Double) {
    val color: Color get() = ZONE_COLORS[name.drop(1).toInt() - 1]
}

data class TrainingView(val training: Training, val points: Int)

/** Everything the three detail screens show for one date. */
data class Detail(
    val date: LocalDate,
    val row: ScoreRow?,
    /** The 30 dates up to [date], oldest first, with their rows. */
    val days: List<Pair<LocalDate, ScoreRow?>>,
    val night: Night?,
    val sleepParts: List<SleepPart>,
    val inputs: List<InputView>,
    val nightHrBand: Pair<Double, Double>?,
    val loadCurve: List<Pair<LocalDateTime, Int>>,
    val zones: List<ZoneTime>,
    val trainings: List<TrainingView>,
    val steps: Int?,
    val activeS: Long?,
    /** Energy of the date; for today until 23:59, for the screen to take the current minute. */
    val energy: Energy.Result? = null,
    /** The VO2max of [energy], for its split. */
    val vo2max: Double? = null,
    /** The run of nights of [energy] starts with the night of [date]: the battery then starts full. */
    val firstNight: Boolean = false,
    /** The body values of the date that the app estimated. Not the maximum heart rate when a training showed a higher one. */
    val estimated: Set<String> = emptySet(),
) {
    companion object {
        /** Reads the local copy and the score rows; call off the main thread. */
        fun load(store: LocalStore, scores: ScoreStore, date: LocalDate, body: BodyData, today: LocalDate = LocalDate.now()): Detail {
            val rows = scores.all()
            val row = rows[date]
            val nights = (0..Scores.WINDOW_DAYS).mapNotNull { Days.night(store, date.minusDays(it), withHr = it == 0L) }.associateBy { it.date }
            val night = nights[date]
            val ins = nights.mapValues { Scores.nightIn(it.value) }
            val hist = Scores.window(ins, date)
            val dayData = Days.today(store, date)

            val sleepParts = night?.let { sleepParts(ins.getValue(date), hist, row) }.orEmpty()
            val (inputs, band) = night?.let { readinessInputs(ins.getValue(date), hist) } ?: (emptyList<InputView>() to null)

            // As the Today screen: the rest heart rate and raised limit of the score row, thus no second read of 28 days
            // of heart rate. The result also holds the effort of each MET sample for the Load curve.
            val energyIn = Energy.inputs(store)
            val values = body.on(date)
            val vo2max = ScoreRows.vo2max(values)
            val energy = runCatching {
                Energy.day(date, energyIn, row?.hrMax, until = if (date == today) date.atTime(23, 59) else null,
                    restHr = row?.restDayHr, raisedLimit = row?.hrRaisedLimit, vo2max = vo2max)
            }.getOrNull()
            val eff = energy?.efforts.orEmpty()
            fun loadOf(a: Double) = Scores.roundHalfUp(100 * a / Energy.LOAD_FULL_MET_H).coerceIn(0, 100)
            fun above(f: Energy.Effort) = maxOf(0.0, f.e - 1) * f.dt / 3600

            // Load through the day (docs/scores.md, Load): the activity above rest so far, one point each 5 minutes.
            var curve = emptyList<Pair<LocalDateTime, Int>>()
            if (eff.isNotEmpty()) {
                val pts = mutableListOf(date.atStartOfDay() to 0)
                var a = 0.0
                eff.forEachIndexed { i, f ->
                    a += above(f)
                    if (i % 10 == 9 || i == eff.lastIndex) pts.add(f.ts.plusSeconds(f.dt.roundToLong()) to loadOf(a))
                }
                curve = pts
            }
            val trainings = dayData?.trainings.orEmpty().map { t ->
                TrainingView(t, loadOf(eff.filter { !it.ts.isBefore(t.start) && it.ts.isBefore(t.end) }.sumOf(::above)))
            }
            var zones = emptyList<ZoneTime>()
            val rest = row?.hrRest
            val max = row?.hrMax
            if (rest != null && max != null && dayData != null) {
                val phys = Scores.Physical(rest, max, values.sex == "FEMALE")
                val steps = Scores.trimpSteps(Scores.daySamples(Days.hr247(store, date), dayData.trainings), date, phys)
                zones = (0 until 5).map { z ->
                    val lo = 0.5 + z * 0.1
                    val minutes = steps.filter { it.hrr >= lo && (z == 4 || it.hrr < lo + 0.1) }.sumOf { it.minutes }
                    ZoneTime("Z${z + 1}", (rest + lo * (max - rest)).roundToInt(), minutes)
                }
            }
            val days = (29 downTo 0).map { date.minusDays(it.toLong()) }.map { it to rows[it] }
            return Detail(date, row, days, night, sleepParts, inputs, band, curve, zones, trainings, dayData?.steps, dayData?.activeS, energy,
                vo2max, runCatching { Energy.firstNight(date, energyIn)?.date == date }.getOrDefault(false),
                body.estimatedOn(date).filter { it != "maxHr" || (row?.hrMax ?: 0.0) <= (values.maxHr ?: 0.0) }.toSet())
        }

        private fun sleepParts(n: Scores.NightIn, hist: List<Scores.NightIn>, row: ScoreRow?): List<SleepPart> {
            val s = Scores.sleep(n, hist)
            val a = n.asleepS ?: 0.0
            val mid = n.midpointMin
            val nMid = Scores.normal(hist.map { it.midpointMin }, 0.0)
            val shift = if (mid != null && nMid != null) (mid - nMid.median).roundToInt() else null
            return listOf(
                SleepPart("Duration", 0.45, row?.sleepDuration ?: s.duration, "${hm(a.toLong())} of ${hm((s.needS ?: 0.0).toLong())}"),
                SleepPart("Continuity", 0.20, row?.sleepContinuity ?: s.continuity, n.awakeS?.let { "${(it / 60).roundToInt()} min awake" } ?: "–"),
                SleepPart("Restoration", 0.20, row?.sleepRestoration ?: s.restoration,
                    if (n.deepS != null && n.remS != null && a > 0) "${((n.deepS + n.remS) / a * 100).roundToInt()} % deep + REM" else "–"),
                SleepPart("Regularity", 0.15, row?.sleepRegularity ?: s.regularity, when {
                    shift == null -> "after 14 nights"
                    abs(shift) < 5 -> "on time"
                    shift < 0 -> "${-shift} min earlier"
                    else -> "$shift min later"
                }),
                // Method version 5: the settle time of the night heart rate (docs/scores.md, "The settle time").
                SleepPart("Settle", 0.20, row?.sleepSettle ?: s.settle,
                    (row?.settleMin ?: n.settleMin)?.let { "calm after ${hm((it * 60).toLong())}" } ?: "–"),
            )
        }

        /** The four inputs in the units of the screen, and the normal band of the night heart rate. */
        private fun readinessInputs(n: Scores.NightIn, hist: List<Scores.NightIn>): Pair<List<InputView>, Pair<Double, Double>?> {
            val result = Scores.readiness(n, hist)
            val points = result.inputs.associate { it.name to it.points }
            var band: Pair<Double, Double>? = null
            val views = Scores.READINESS_INPUTS.map { inp ->
                val v = inp.get(n)
                // An early score (docs/scores.md, "Early Readiness") has a normal only for HRV and RHR.
                val variation = Scores.EARLY_VARIATION[inp.name]
                val b = when {
                    !result.early -> Scores.normal(hist.map(inp.get), inp.floor)
                    variation != null -> Scores.earlyNormal(hist.map(inp.get), inp.floor, variation)
                    else -> null
                }
                when (inp.name) {
                    "hrv" -> InputView("HRV", inp.weight, v?.let(::exp), b?.low?.let(::exp), b?.high?.let(::exp), v?.let { "${exp(it).roundToInt()} ms" } ?: "–", points["hrv"])
                    "rhr" -> {
                        band = b?.let { it.low to it.high }
                        InputView("RHR", inp.weight, v, b?.low, b?.high, v?.let { "${it.roundToInt()} bpm" } ?: "–", points["rhr"])
                    }
                    // Skin temperature: the difference with the normal value, when there is one.
                    "skin" -> InputView("SKIN", inp.weight, v?.let { it - (b?.median ?: 0.0) }, b?.let { it.low - it.median }, b?.let { it.high - it.median },
                        v?.let { if (b != null) "${signed(it - b.median)} °C" else String.format(EN, "%.1f °C", it) } ?: "–", points["skin"])
                    else -> InputView("RESP", inp.weight, v, b?.low, b?.high, v?.let { String.format(EN, "%.1f /min", it) } ?: "–", points["resp"])
                }
            }
            return views to band
        }
    }
}

// ── The screens ─────────────────────────────────────────────────────────────

/**
 * [now]: the current time; for today the screens show the Energy of this minute and the Load "so far".
 * [methodOpen]: the start state of the full method on the Energy screen. [usual]: the earlier days for its headline.
 */
@Composable
fun DetailScreen(score: Score, detail: Detail?, now: LocalDateTime? = null, methodOpen: Boolean = false,
    usual: EnergyUsual.Days? = null, onBack: () -> Unit) {
    GrownText { Column(Modifier.fillMaxSize().background(Dk.bg).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        DetailHeader(score, detail?.date, onBack)
        if (detail == null) return@Column
        val today = now?.toLocalDate() == detail.date
        when (score) {
            Score.SLEEP -> SleepDetail(detail)
            Score.READINESS -> ReadinessDetail(detail)
            Score.LOAD -> LoadDetail(detail, today)
            Score.ENERGY -> EnergyDetail(detail, now?.takeIf { today }, methodOpen, usual)
        }
        TrendCard(score, detail)
    } }
}

@Composable
private fun DetailHeader(score: Score, date: LocalDate?, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 20.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Back to today") { onBack() }
                .semantics { contentDescription = "Back to today" },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(24.dp)) {
                val p = Path().apply { moveTo(size.width * 0.62f, size.height * 0.21f); lineTo(size.width * 0.33f, size.height * 0.5f); lineTo(size.width * 0.62f, size.height * 0.79f) }
                drawPath(p, Dk.ink, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        val large = largeText()
        Column(Modifier.padding(start = 4.dp).weight(1f)) {
            Text(score.label, style = figure, fontSize = 22.sp, color = score.color)
            if (large && date != null) Text(date.format(DAY), fontSize = 12.sp, color = Dk.ink2)
        }
        if (!large && date != null) Text(date.format(DAY), fontSize = 12.sp, color = Dk.ink2)
    }
}

/** The big dial with two figures next to it. */
@Composable
private fun Top(score: Score, row: ScoreRow?, figures: List<Pair<String, String>>, dial: @Composable () -> Unit = { Dial(score, row, 150, null, label = false) }) {
    if (largeText()) {
        // The figures do not fit next to the dial: they go under it, each with its name in one row.
        Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            dial()
            for ((value, label) in figures) Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Kicker(label, Modifier.weight(1f))
                Text(value, style = figure, fontSize = 18.sp, color = Dk.ink)
            }
        }
        return
    }
    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        dial()
        Column(Modifier.padding(start = 26.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            figures.forEachIndexed { i, (value, label) ->
                Column {
                    Text(value, style = figure, fontSize = if (i == 0) 32.sp else 18.sp, color = Dk.ink)
                    Kicker(label, Modifier.padding(top = 5.dp))
                }
            }
        }
    }
}

/** A quiet line when the score uses an estimated body value. Load and Energy measure the resting heart rate, thus they do not name it. */
@Composable
private fun Estimated(names: Set<String>) {
    estimateLine(names)?.let { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 6.dp)) }
}

/** The word of the score and one sentence with the reason (docs/scores.md, "Words on the screen"). */
@Composable
private fun Verdict(word: Reading.Word?, text: String?) {
    if (word == null && text == null) return
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 6.dp, bottom = 2.dp)) {
        word?.let { Text(it.text, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = if (it.warn) Dk.amber else Dk.ink) }
        text?.let { Text(it, fontSize = 13.sp, lineHeight = 18.sp, color = Dk.ink2, modifier = Modifier.padding(top = 3.dp)) }
    }
}

@Composable
private fun Kicker(text: String, modifier: Modifier = Modifier) =
    Text(text.uppercase(EN), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.ink2, modifier = modifier)

// ── Sleep ───────────────────────────────────────────────────────────────────

@Composable
private fun SleepDetail(d: Detail) {
    val n = d.night
    Top(Score.SLEEP, d.row, listOf(
        (n?.let { hm(it.sleepS) } ?: "–") to "Asleep",
        (n?.let { "${it.start.format(HHMM)}–${it.end.format(HHMM)}" } ?: "–") to "In bed",
    ))
    val word = Reading.sleep(d.row)
    // The part that the word names, with its value: "Duration: 6:10 of 7:20."
    val part = d.sleepParts.getOrNull(Reading.SLEEP_PARTS.map { it.first }.indexOf(word?.text))
    Verdict(word, part?.let { "${it.name}: ${it.text}." })
    if (n == null) {
        Note("No sleep from the Loop for this night.")
        return
    }
    Card {
        Hypnogram(n)
        val parts = listOf(n.deepS to St.deep, n.remS to St.rem, n.lightS to St.light, n.wakeS to St.wake).filter { it.first > 0 }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp).height(8.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            for ((s, c) in parts) Box(Modifier.weight(s.toFloat()).fillMaxSize().clip(RoundedCornerShape(4.dp)).background(c))
        }
        val legend = listOf(Triple(n.deepS, St.deep, "Deep"), Triple(n.remS, St.rem, "REM"), Triple(n.lightS, St.light, "Light"), Triple(n.wakeS, St.wake, "Awake"))
        for (line in legend.chunked(if (largeText()) 2 else 4)) Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
            for ((s, c, name) in line) {
                Column(Modifier.weight(1f)) {
                    Text(hm(s), style = figure, fontSize = 16.sp, color = Dk.ink)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                        Box(Modifier.size(7.dp).clip(RoundedCornerShape(2.dp)).background(c))
                        Kicker(name, Modifier.padding(start = 5.dp))
                    }
                }
            }
        }
    }
    Card {
        Kicker("How the score is made", Modifier.padding(bottom = 6.dp))
        d.sleepParts.zip(sleepShares(d.sleepParts)).forEach { (p, share) -> PartRow(p, share) }
        d.row?.sleep?.let { Formula("Each part counts with its weight. Sleep = $it.") }
    }
}

@Composable
private fun Hypnogram(n: Night) {
    val tm = rememberTextMeasurer()
    val label = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.7.sp, color = Dk.ink2)
    val names = listOf("AWAKE", "REM", "LIGHT", "DEEP").map { tm.measure(it, label) }
    // The names set the width of their column and the height of a row, thus they fit at each text size.
    val nameW = with(LocalDensity.current) { names.maxOf { it.size.width }.toDp() }
    val nameH = with(LocalDensity.current) { names[0].size.height.toDp() }
    val row = maxOf(22.dp, nameH + 4.dp)
    Canvas(Modifier.fillMaxWidth().height(row * 4 + maxOf(18.dp, nameH + 4.dp)).semantics { contentDescription = "Sleep stages through the night" }) {
        val left = maxOf(44.dp, nameW + 8.dp).toPx()
        val rowH = row.toPx()
        names.forEachIndexed { i, l -> drawText(l, topLeft = Offset(0f, if (row > 22.dp) i * rowH + (rowH - 2.dp.toPx() - l.size.height) / 2 else i * rowH + 4.dp.toPx())) }
        val total = Duration.between(n.start, n.end).seconds.toFloat().coerceAtLeast(1f)
        fun x(t: LocalDateTime) = left + Duration.between(n.start, t).seconds / total * (size.width - left)
        for (span in n.stages) {
            val (row, c) = when (span.value) {
                Stage.WAKE -> 0 to St.wake
                Stage.REM -> 1 to St.rem
                Stage.LIGHT -> 2 to St.light
                Stage.DEEP -> 3 to St.deep
                Stage.UNKNOWN -> continue
            }
            val x0 = x(span.start)
            drawRoundRect(c, Offset(x0, row * rowH + 2.dp.toPx()), Size(maxOf(x(span.end) - x0, 1.5f), rowH - 6.dp.toPx()), CornerRadius(3.dp.toPx()))
        }
        // A label at each second whole hour.
        var t = n.start.withMinute(0).withSecond(0).withNano(0).plusHours(1)
        if (t.hour % 2 == 0) t = t.plusHours(1)
        var free = 0f // where the next label can start
        while (t.isBefore(n.end)) {
            val l = tm.measure(t.format(HHMM), TextStyle(fontSize = 9.sp, color = Dk.ink2))
            val at = (x(t) - l.size.width / 2).coerceIn(left, size.width - l.size.width)
            if (at >= free) {
                drawText(l, topLeft = Offset(at, size.height - l.size.height))
                free = at + l.size.width + 4.dp.toPx()
            }
            t = t.plusHours(2)
        }
    }
}

@Composable
private fun PartRow(p: SleepPart, share: Int?) {
    val desc = "${p.name}, ${shareSpoken(share)}: ${p.text}" + (p.score?.let { ", ${it.roundToInt()} of 100" } ?: "")
    val bar: @Composable (Modifier) -> Unit = { modifier ->
        Canvas(modifier.height(6.dp)) {
            drawRoundRect(Dk.track, cornerRadius = CornerRadius(size.height / 2))
            p.score?.let { drawRoundRect(Dk.sleep, size = Size(size.width * (it / 100).toFloat(), size.height), cornerRadius = CornerRadius(size.height / 2)) }
        }
    }
    val score = p.score?.roundToInt()?.toString() ?: "–"
    if (grownText()) {
        // The name, the score and the share in one row, the value and the bar under them.
        Column(Modifier.fillMaxWidth().padding(vertical = 7.dp).semantics(mergeDescendants = true) { contentDescription = desc }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(p.name.uppercase(EN), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.label, modifier = Modifier.weight(1f))
                Text(score, style = figure, fontSize = 15.sp, color = Dk.ink)
                Text(shareText(share), fontSize = 10.sp, color = Dk.ink2, textAlign = TextAlign.End, modifier = Modifier.padding(start = 10.dp))
            }
            Text(p.text, fontSize = 11.sp, color = Dk.ink2)
            bar(Modifier.fillMaxWidth().padding(top = 5.dp))
        }
        return
    }
    Row(Modifier.fillMaxWidth().height(50.dp).semantics(mergeDescendants = true) { contentDescription = desc }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(112.dp)) {
            Text(p.name.uppercase(EN), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.label)
            Text(p.text, fontSize = 11.sp, color = Dk.ink2, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
        }
        bar(Modifier.weight(1f))
        Text(score, style = figure, fontSize = 15.sp, color = Dk.ink, textAlign = TextAlign.End, modifier = Modifier.width(40.dp))
        Text(shareText(share), fontSize = 10.sp, color = Dk.ink2, textAlign = TextAlign.End, modifier = Modifier.width(34.dp))
    }
}

@Composable
private fun Formula(text: String) = Text(text, fontSize = 11.sp, lineHeight = 16.sp, color = Dk.ink2, modifier = Modifier.padding(top = 8.dp))

// ── Readiness ───────────────────────────────────────────────────────────────

@Composable
private fun ReadinessDetail(d: Detail) {
    val hrv = d.inputs.firstOrNull { it.name == "HRV" }
    val rhr = d.inputs.firstOrNull { it.name == "RHR" }
    Top(Score.READINESS, d.row, listOf((hrv?.text ?: "–") to "HRV", (rhr?.text ?: "–") to "RHR"))
    val word = Reading.readiness(d.row)
    if (word != null) Verdict(word, readinessReason(d.inputs))
    val n = d.night
    if (n == null) {
        Note("No night from the Loop for this date.")
        return
    }
    if (n.hr.size > 1) {
        Card {
            Kicker("Heart rate overnight", Modifier.padding(bottom = 8.dp))
            NightHr(n, d.nightHrBand)
        }
    }
    Card {
        Kicker("Inputs", Modifier.padding(bottom = 4.dp))
        d.inputs.zip(inputShares(d.inputs)).forEach { (inp, share) -> InputRow(inp, share) }
        val row = d.row
        val nights = row?.readinessNights ?: 0
        Formula(when {
            row?.readiness != null && row.readinessR != null ->
                (if (row.readinessEarly == true) "Early score: fewer than ${Scores.MIN_DAYS} nights. Only HRV and RHR count, and each spread is at least " +
                    "the published night-to-night variation. " else "") +
                    "Each input gives points: its distance from your normal, in spreads. R is the weighted mean: ${signed(row.readinessR)}. " +
                    "Readiness = 50 + 20 × R = ${row.readiness}."
            n.hrvMs == null -> "The Loop gave no HRV for this night. HRV is the required input."
            else -> "Readiness needs ${Scores.EARLY_MIN_NIGHTS} earlier nights with HRV for a first, early score. $nights so far."
        })
    }
}

/** The inputs that are half a spread or more from the normal, in words; the same limit as the amber points. */
internal fun readinessReason(inputs: List<InputView>): String {
    val notes = inputs.mapNotNull { inp ->
        val p = inp.points ?: return@mapNotNull null
        if (abs(p) < 0.5) return@mapNotNull null
        when (inp.name) {
            "HRV" -> if (p < 0) "HRV lower" else "HRV higher"
            "RHR" -> if (p < 0) "resting heart rate higher" else "resting heart rate lower"
            // Skin temperature and breathing rate: only a rise gives points.
            "SKIN" -> "skin temperature higher"
            else -> "breathing faster"
        }
    }
    return if (notes.isEmpty()) "All inputs are close to your normal." else "Against your normal: ${notes.joinToString(", ")}."
}

@Composable
private fun NightHr(n: Night, band: Pair<Double, Double>?) {
    val tm = rememberTextMeasurer()
    val from = n.start.minusMinutes(30)
    val to = n.end.plusMinutes(30)
    Canvas(Modifier.fillMaxWidth().height(96.dp).semantics { contentDescription = "Heart rate through the night against your normal band" }) {
        val axis = maxOf(14.dp.toPx(), tm.measure("00", TextStyle(fontSize = 9.sp)).size.height + 2.dp.toPx())
        val h = size.height - axis
        val values = n.hr.map { it.bpm.toDouble() } + listOfNotNull(band?.first, band?.second)
        val lo = values.min() - 4
        val hi = values.max() + 4
        fun y(v: Double) = (h - (v - lo) / (hi - lo) * h).toFloat()
        val total = Duration.between(from, to).seconds.toFloat()
        fun x(t: LocalDateTime) = Duration.between(from, t).seconds / total * size.width
        band?.let { (a, b) -> normalBand(y(b), y(a), 0.10f) }
        for (run in Days.runs(n.hr)) {
            if (run.size < 2) continue
            val p = Path()
            run.forEachIndexed { i, pt -> if (i == 0) p.moveTo(x(pt.ts), y(pt.bpm.toDouble())) else p.lineTo(x(pt.ts), y(pt.bpm.toDouble())) }
            drawPath(p, Dk.ready, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        timeLabels(tm, from, to, x = ::x)
    }
}

private fun DrawScope.timeLabels(tm: TextMeasurer, from: LocalDateTime, to: LocalDateTime, step: Long = 2, x: (LocalDateTime) -> Float) {
    var t = from.withMinute(0).withSecond(0).withNano(0).plusHours(1)
    if (step == 2L && t.hour % 2 == 0) t = t.plusHours(1)
    var free = 0f // where the next label can start
    while (t.isBefore(to)) {
        val l = tm.measure(t.format(HHMM), TextStyle(fontSize = 9.sp, color = Dk.ink2))
        val at = (x(t) - l.size.width / 2).coerceIn(0f, size.width - l.size.width)
        if (at >= free) {
            drawText(l, topLeft = Offset(at, size.height - l.size.height))
            free = at + l.size.width + 4.dp.toPx()
        }
        t = t.plusHours(step)
    }
}

@Composable
private fun InputRow(inp: InputView, share: Int?) {
    val pts = inp.points
    val color = when {
        pts == null -> Dk.ink2
        pts <= -0.5 -> Dk.amber
        pts >= 0.5 -> Dk.ready
        else -> Dk.ink
    }
    val desc = "${inp.name} ${inp.text}, ${shareSpoken(share)}" +
        (pts?.let { ", ${signed(it)} points" } ?: ", no normal yet")
    val bar: @Composable (Modifier) -> Unit = { modifier ->
        Canvas(modifier.height(14.dp)) { rangeBar(inp.value, inp.low, inp.high, if (pts != null && pts <= -0.5) Dk.amber else Dk.ink) }
    }
    if (grownText()) {
        // As the parts of Sleep: the name, the points and the share in one row, the value and the bar under them.
        Column(Modifier.fillMaxWidth().padding(vertical = 7.dp).semantics(mergeDescendants = true) { contentDescription = desc }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(inp.name, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.label, modifier = Modifier.weight(1f))
                Text(pts?.let { signed(it) } ?: "–", style = figure, fontSize = 15.sp, color = color)
                Text(shareText(share), fontSize = 10.sp, color = Dk.ink2, textAlign = TextAlign.End, modifier = Modifier.padding(start = 10.dp))
            }
            Text(inp.text, fontSize = 11.sp, color = Dk.ink2)
            bar(Modifier.fillMaxWidth().padding(top = 3.dp))
        }
        return
    }
    Row(Modifier.fillMaxWidth().height(50.dp).semantics(mergeDescendants = true) { contentDescription = desc }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(92.dp)) {
            Text(inp.name, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.label)
            Text(inp.text, fontSize = 11.sp, color = Dk.ink2, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
        }
        bar(Modifier.weight(1f))
        Text(pts?.let { signed(it) } ?: "–", style = figure, fontSize = 15.sp, color = color, textAlign = TextAlign.End, modifier = Modifier.width(48.dp))
        Text(shareText(share), fontSize = 10.sp, color = Dk.ink2, textAlign = TextAlign.End, modifier = Modifier.width(34.dp))
    }
}

/** A horizontal track: the light band is the normal range, the dot is the value. */
internal fun DrawScope.rangeBar(value: Double?, low: Double?, high: Double?, dot: Color) {
    val th = 6.dp.toPx()
    val cy = size.height / 2
    drawRoundRect(Dk.track, Offset(0f, cy - th / 2), Size(size.width, th), CornerRadius(th / 2))
    // Without a normal range a position on the track means nothing.
    if (value == null || low == null || high == null) return
    val (a, b) = if (low != null && high != null) {
        val pad = maxOf((high - low) * 0.6, 1e-6)
        minOf(low - pad, value) to maxOf(high + pad, value)
    } else (value - 1) to (value + 1)
    fun x(v: Double) = ((v - a) / (b - a)).toFloat().coerceIn(0f, 1f) * size.width
    if (low != null && high != null) drawRoundRect(Dk.range(0.22f), Offset(x(low), cy - th / 2), Size(x(high) - x(low), th), CornerRadius(th / 2))
    val r = 5.dp.toPx()
    val cx = x(value).coerceIn(r, size.width - r)
    drawCircle(Dk.card, r + 2.dp.toPx(), Offset(cx, cy))
    drawCircle(dot, r, Offset(cx, cy))
}

// ── Load ────────────────────────────────────────────────────────────────────

@Composable
private fun LoadDetail(d: Detail, today: Boolean) {
    Top(Score.LOAD, d.row, listOf((d.activeS?.let(::hm) ?: "–") to "Active", (d.steps?.let(::thousands) ?: "–") to "Steps"))
    val row = d.row
    val a = row?.activeMetH
    if (row?.load != null && a != null) {
        Verdict(Reading.load(row, today),
            String.format(EN, "%.1f MET-hours above rest", a) +
                (row.hrMetH?.let { String.format(EN, ", %.1f from a raised heart rate.", it) } ?: "."))
    }
    Estimated(d.estimated - "restingHr")
    if (d.loadCurve.size < 2) {
        Note("No activity data from the Loop for this day.")
        return
    }
    Card {
        Kicker("Through the day", Modifier.padding(bottom = 8.dp))
        LoadCurve(d)
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("00", "06", "12", "18", "24").forEach { Text(it, fontSize = 10.sp, color = Dk.ink2) }
        }
    }
    Card {
        Kicker("Heart rate zones", Modifier.padding(bottom = 6.dp))
        val most = d.zones.maxOfOrNull { it.minutes }?.takeIf { it > 0 } ?: 1.0
        // With grown text, the texts set the width of their columns.
        val grown = grownText()
        val nameW = if (grown) textWidth(d.zones.map { it.name }, TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold)) + 6.dp else 28.dp
        val fromW = if (grown) textWidth(d.zones.map { "${it.fromBpm}+" }, TextStyle(fontSize = 10.sp)) + 8.dp else 40.dp
        val minW = if (grown) textWidth(d.zones.map { "${it.minutes.roundToInt()} min" }, TextStyle(fontSize = 11.sp)) + 8.dp else 56.dp
        for (z in d.zones.reversed()) {
            Row(Modifier.fillMaxWidth().then(if (grown) Modifier.heightIn(min = 24.dp) else Modifier.height(24.dp)).semantics(mergeDescendants = true) { contentDescription = "${z.name} from ${z.fromBpm} bpm: ${z.minutes.roundToInt()} minutes" },
                verticalAlignment = Alignment.CenterVertically) {
                Text(z.name, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = z.color, modifier = Modifier.width(nameW))
                Text("${z.fromBpm}+", fontSize = 10.sp, color = Dk.ink2, modifier = Modifier.width(fromW))
                Canvas(Modifier.weight(1f).height(8.dp)) {
                    drawRoundRect(Dk.track, cornerRadius = CornerRadius(size.height / 2))
                    if (z.minutes >= 0.5) drawRoundRect(z.color, size = Size(maxOf(size.width * (z.minutes / most).toFloat(), size.height), size.height), cornerRadius = CornerRadius(size.height / 2))
                }
                Text("${z.minutes.roundToInt()} min", fontSize = 11.sp, color = Dk.ink, textAlign = TextAlign.End, modifier = Modifier.width(minW))
            }
        }
        zoneEstimate(d.estimated)?.let { Formula(it) }
    }
    for (t in d.trainings) {
        Card {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Training", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Dk.ink)
                    Text("${t.training.start.format(HHMM)}–${t.training.end.format(HHMM)} · ${hm(t.training.durationS)}" +
                        (t.training.hrAvg?.let { " · $it bpm" } ?: ""), fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(top = 2.dp))
                }
                Text("+${t.points}", style = figure, fontSize = 22.sp, color = Dk.load, modifier = Modifier.padding(start = 10.dp))
            }
        }
    }
    Formula(
        "Each 30 seconds, the Loop measures your movement in MET (1 is rest). When your heart rate is above " +
            (row?.hrRaisedLimit?.let { "${it.roundToInt()} bpm, your raised level," } ?: "your raised level,") +
            " it counts when it shows more effort than the movement. Stress, heat or illness can be the cause. " +
            (a?.let { String.format(EN, "Load = 100 × %.1f / 33.6 = %d. ", it, row?.load ?: 0) } ?: "Load = 100 × MET-hours above rest / 33.6. ") +
            "33.6 MET-hours is a physical activity level of 2.4 (FAO/WHO/UNU 2004). An active day starts at 50 " +
            "(level 1.7), a hard day at 71 (level 2.0).",
        Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp),
    )
}

@Composable
private fun Formula(text: String, modifier: Modifier) = Text(text, fontSize = 11.sp, lineHeight = 16.sp, color = Dk.ink2, modifier = modifier)

@Composable
private fun LoadCurve(d: Detail) {
    val start = d.date.atStartOfDay()
    val low = d.row?.loadLow
    val high = d.row?.loadHigh
    Canvas(Modifier.fillMaxWidth().height(92.dp).semantics { contentDescription = "Load through the day" + if (low != null && high != null) ", against your normal day total" else "" }) {
        val top = maxOf(100.0, d.loadCurve.maxOf { it.second }.toDouble())
        fun x(t: LocalDateTime) = (Duration.between(start, t).seconds / 86400f).coerceIn(0f, 1f) * size.width
        fun y(v: Double) = (size.height - v / top * size.height).toFloat()
        if (low != null && high != null) normalBand(y(high), y(low), 0.08f)
        // The limits of the words: an active day from 50, a hard day from 71.
        for (g in listOf(Reading.LOAD_ACTIVE, Reading.LOAD_HARD)) {
            drawLine(Dk.range(0.22f), Offset(0f, y(g.toDouble())), Offset(size.width, y(g.toDouble())), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())))
        }
        val line = Path()
        d.loadCurve.forEachIndexed { i, (t, v) ->
            if (i == 0) line.moveTo(x(t), y(v.toDouble())) else {
                line.lineTo(x(t), y(d.loadCurve[i - 1].second.toDouble()))
                line.lineTo(x(t), y(v.toDouble()))
            }
        }
        val last = d.loadCurve.last()
        val area = Path().apply { addPath(line); lineTo(x(last.first), size.height); lineTo(0f, size.height); close() }
        drawPath(area, Dk.load.copy(alpha = 0.14f))
        drawPath(line, Dk.load, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
    }
}

// ── Energy ──────────────────────────────────────────────────────────────────

@Composable
private fun EnergyDetail(d: Detail, now: LocalDateTime?, methodOpen: Boolean, usual: EnergyUsual.Days?) {
    val s = energyShown(d.energy, d.date, now)
    Top(Score.ENERGY, d.row, listOf(
        (s?.low?.let { "$it%" } ?: "–") to (if (s?.now == true) "Lowest so far" else "Lowest"),
        (d.energy?.night?.end?.format(HHMM) ?: "–") to "Woke up",
    )) {
        Column(Modifier.width(150.dp).heightIn(min = 150.dp).semantics(mergeDescendants = true) {
            contentDescription = s?.let { "Energy ${it.value} percent, ${Reading.bars(it.value)} of 5 bars, ${it.time}" } ?: "Energy: no value"
        }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Battery(s?.value ?: 0, 130)
            Text(s?.let { "${it.value}%" } ?: "–", style = figure, fontSize = 36.sp, color = Dk.ink, modifier = Modifier.padding(top = 8.dp))
        }
    }
    if (s == null) {
        if (d.energy?.night != null) Note(NO_DAY_DATA)
        else Note("The battery starts with the charge of your night. The app has no night from the Loop for this day" + (if (now != null) " yet" else "") +
            ", thus it cannot calculate the battery.")
        return
    }
    val word = Reading.energy(s.value)
    Verdict(word, "Calculated from your sleep, movement and heart rate. It does not know how you feel." +
        if (word?.warn == true) " 1 bar or none: consider going to bed." else "")
    Estimated(d.estimated - "restingHr")
    val split = EnergySplit.of(s.e, s.point, d.row?.hrMax, d.vo2max)
    if (split != null) UsedCard(split, s, usual)
    Card {
        Kicker("Through the day", Modifier.padding(bottom = 2.dp))
        EnergyCurve(s, d.date, 110, guides = true, marks = Stress.marks(d.row))
    }
    if (split != null) StartCard(d, split)
    StressCard(d.row)
    if (split != null) MethodCard(d, s, split, methodOpen)
}

/** One step of the split: the battery goes [from] one value [to] the next. Null: the input is not known. */
private class UsedStep(val name: String, val text: String, val value: String, val from: Int?, val to: Int?, val total: Boolean = false,
    val warn: Boolean = false)

/** "What used your battery": from the start value to the shown value. The numbers add up (EnergySplit). */
@Composable
private fun UsedCard(split: EnergySplit, s: EnergyShown, usual: EnergyUsual.Days?) = Card {
    Kicker(if (s.now) "What used your battery today" else "What used your battery this day")
    val minutes = comparedMinutes(split, s.point.ts)
    val (title, text) = remember(split.start, split.end, usual, minutes, s.now) { headline(split, usual?.let { EnergyUsual.compare(it, minutes) }, s.now) }
    Text(title, fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold, color = Dk.ink, modifier = Modifier.padding(top = 4.dp))
    Text(text, fontSize = 12.sp, lineHeight = 16.sp, color = Dk.ink2, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
    // Below 0, the track gets longer to the left, so that each bar keeps its true length.
    val low = minOf(0, split.start, split.end)
    for (step in usedSteps(split, s)) StepRow(step, low)
    // The load goes only to the last sample that the app read.
    split.readTo?.takeIf { split.part(EnergySplit.Kind.MOVEMENT).points != null && it.isBefore(s.point.ts.minusMinutes(30)) }?.let {
        Formula("Movement and heart rate count up to ${it.format(HHMM)}, the last read of the Loop.")
    }
}

/** The minutes after the wake-up of the comparison. The effort is known up to the last read, thus not later than that. */
internal fun comparedMinutes(split: EnergySplit, shown: LocalDateTime): Int =
    Duration.between(split.from, split.readTo?.takeIf { it.isBefore(shown) } ?: shown).toMinutes().toInt()

/** The headline and one line under it (docs/phone-app.md, "The headline"). [usual]: null while the app compares. */
internal fun headline(split: EnergySplit, usual: EnergyUsual.Result?, now: Boolean): Pair<String, String> {
    val neutral = "${split.start.coerceIn(0, 100)}% at the start, ${split.shown}% ${if (now) "now" else "at the end"}"
    if (usual == null) return neutral to "Comparing with your earlier days…"
    val top = usual.unusual.firstOrNull()
    if (top != null) {
        val text = when (top.what) {
            EnergyUsual.What.START -> if (top.more) "Started higher than usual" else "Started lower than usual"
            EnergyUsual.What.MOVEMENT -> "Movement used ${if (top.more) "more" else "less"} than usual"
            EnergyUsual.What.HEART -> "Raised heart rate used ${if (top.more) "more" else "less"} than usual"
        }
        val (start, used) = usual.unusual.partition { it.what == EnergyUsual.What.START }
        val sentences = start.map { "Your usual start: ${Scores.roundHalfUp(it.usual.median)}%." } + listOfNotNull(used.takeIf { it.isNotEmpty() }?.joinToString(
            ", ", "Your usual by ${if (now) "now" else "then"}: ", ".") {
            (if (it.what == EnergyUsual.What.MOVEMENT) "movement " else "raised heart rate ") + signedInt(-it.usual.median)
        })
        return text to sentences.joinToString(" ")
    }
    return when {
        usual.complete -> (if (now) "A usual day so far" else "A usual day") to "Compared with ${usual.days} earlier days, at the same time after you woke up."
        usual.missing == EnergyUsual.What.START -> neutral to "Not compared with earlier days: the start is not measured."
        usual.missing != null -> neutral to "Not compared with earlier days: a part of this day is not known."
        else -> neutral to "Compares with your own days after ${Scores.MIN_DAYS} complete days. Now: ${usual.days}."
    }
}

private fun usedSteps(split: EnergySplit, s: EnergyShown): List<UsedStep> {
    val out = mutableListOf(UsedStep("Start", if (split.start < 0) "At ${split.from.format(HHMM)}. Below empty, shows as 0%" else "When you woke up, at ${split.from.format(HHMM)}",
        percentText(split.start), 0, split.start, total = true, warn = split.start < 0))
    var level = split.start
    for (p in split.parts) {
        val n = p.points
        val (name, text) = when (p.kind) {
            EnergySplit.Kind.AWAKE -> "Time awake" to duration(split.awakeMin)
            EnergySplit.Kind.ASLEEP -> if (split.asleepMin == 0) continue else "Asleep again" to duration(split.asleepMin)
            EnergySplit.Kind.MOVEMENT -> "Movement" to when (n) {
                null -> "Not known, thus not counted"
                0 -> "Light movement uses nothing"
                else -> "Effort since you woke up"
            }
            EnergySplit.Kind.HEART -> "Raised heart rate" to when (n) {
                null -> "Not known, thus not counted"
                0 -> "Nothing extra"
                else -> "Effort that movement does not explain"
            }
        }
        out.add(UsedStep(name, text, n?.let { signedInt(it.toDouble()) } ?: "–", n?.let { level }, n?.let { level + it }))
        level += n ?: 0
    }
    out.add(UsedStep(if (s.now) "Now" else "At ${s.point.ts.format(HHMM)}",
        if (split.end < 0) "The sum is ${percentText(split.end)}. The battery stops at 0%" else "What is left",
        "${split.shown}%", 0, split.end, total = true, warn = split.shown <= Reading.ENERGY_LOW))
    return out
}

private fun percentText(n: Int) = if (n < 0) "−${-n}%" else "$n%"

/** "15 h 10 min", "40 min". */
private fun duration(minutes: Int) = listOfNotNull(
    "${minutes / 60} h".takeIf { minutes >= 60 },
    "${minutes % 60} min".takeIf { minutes < 60 || minutes % 60 > 0 },
).joinToString(" ")

@Composable
private fun StepRow(step: UsedStep, low: Int) {
    val desc = "${step.name}: ${step.value.replace("−", "minus ").replace("–", "not known")}. ${step.text.replace("−", "minus ")}"
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).semantics(mergeDescendants = true) { contentDescription = desc }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(step.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink)
                Text(step.text, fontSize = 12.sp, lineHeight = 16.sp, color = Dk.ink2)
            }
            Text(step.value, style = figure, fontSize = 18.sp, color = if (step.warn) Dk.amber else if (step.total) Dk.energy else Dk.ink,
                modifier = Modifier.padding(start = 10.dp))
        }
        // The right end of the track is 100%. The bar of a part hangs between the value before it and the value after it.
        // The amber part is below 0%.
        Canvas(Modifier.fillMaxWidth().padding(top = 5.dp).height(6.dp)) {
            val round = CornerRadius(size.height / 2)
            fun x(v: Int) = size.width * (v - low) / (100 - low)
            fun bar(color: Color, a: Int, b: Int) {
                if (b > a) drawRoundRect(color, Offset(x(a), 0f), Size(x(b) - x(a), size.height), round)
            }
            drawRoundRect(Dk.track, cornerRadius = round)
            if (step.from != null && step.to != null) {
                val a = minOf(step.from, step.to)
                val b = maxOf(step.from, step.to)
                bar(if (step.warn) Dk.amber else if (step.total) Dk.energy else Dk.label, maxOf(a, 0), b)
                bar(Dk.amber, a, minOf(b, 0))
            }
            // The mark of 0%.
            if (low < 0) drawRect(Dk.ink2, Offset(x(0) - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
        }
    }
}

/**
 * Why the battery did not start at 100%. The facts of the night work together (a slower fill counts for each
 * minute asleep, and a low battery fills faster). Thus the card gives no points for each fact.
 */
@Composable
private fun StartCard(d: Detail, split: EnergySplit) = Card {
    Kicker("Why it started at ${split.start.coerceIn(0, 100)}%", Modifier.padding(bottom = 4.dp))
    val facts = startFacts(d)
    if (facts == null) {
        Text("The app has no night before this one. The battery then starts full, also after a short night.",
            fontSize = 13.sp, lineHeight = 18.sp, color = Dk.ink)
        return@Card
    }
    for ((name, text) in facts) FactRow(name, text)
    Formula("These work together, thus they have no points of their own. The nights and days before count too.")
}

/** The facts of the night behind the start value. Null: the first night of a run, where the night has no effect. */
internal fun startFacts(d: Detail): List<Pair<String, String>>? {
    if (d.firstNight) return null
    val night = d.energy?.night ?: return emptyList()
    val out = mutableListOf<Pair<String, String>>()
    val asleep = d.night?.sleepS ?: night.asleep.sumOf { (a, b) -> Duration.between(a, b).seconds }
    out.add("Asleep" to hm(asleep) + (d.row?.sleepNeedS?.let { ". You need ${hm(it.toLong())}" } ?: ""))
    val wakes = longWakes(night)
    out.add("Awake in the night" to when (wakes) {
        0 -> "Never for over 1 minute"
        1 -> "1 time for over 1 minute. The charge then waits 5 minutes"
        else -> "$wakes times for over 1 minute. The charge waits 5 minutes each time"
    })
    // Without a settle point in the night, the settle point is the end of the night (docs/scores.md, "The settle time").
    night.settle?.let {
        out.add("Heart rate calm" to if (it.isBefore(night.end)) "At ${it.format(HHMM)}. Half charge speed until then"
            else "It did not settle in the night. Half charge speed all night")
    }
    val q = Scores.roundHalfUp(Energy.fillFactor(d.row?.readinessR) * 100)
    val r = d.row?.readinessR
    out.add("Body signals" to when {
        r == null -> "Not known. Full charge speed"
        q >= 100 -> "Not below your normal. Full charge speed"
        r > -1 -> "A little below your normal. $q% charge speed"
        else -> "Below your normal. $q% charge speed"
    })
    return out
}

/** The wake moments longer than 1 minute between two stages of sleep: after each one, the charge waits 5 minutes. */
internal fun longWakes(night: Energy.Night): Int {
    var end: LocalDateTime? = null
    var n = 0
    for ((s, e) in night.asleep.sortedBy { it.first }) {
        val last = end
        if (last != null && Duration.between(last, s).toMillis() > Energy.SHORT_WAKE_S * 1000) n++
        end = if (last == null) e else maxOf(last, e)
    }
    return n
}

@Composable
private fun FactRow(name: String, text: String) {
    if (largeText()) {
        Column(Modifier.fillMaxWidth().padding(vertical = 5.dp).semantics(mergeDescendants = true) {}) {
            Text(name, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink)
            Text(text, fontSize = 13.sp, lineHeight = 18.sp, color = Dk.ink2)
        }
        return
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp).semantics(mergeDescendants = true) {}) {
        Text(name, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink, modifier = Modifier.weight(0.42f).padding(end = 8.dp))
        Text(text, fontSize = 13.sp, lineHeight = 18.sp, color = Dk.ink2, modifier = Modifier.weight(0.58f))
    }
}

/** The full method with its inputs (docs/scores.md, "Energy"), closed until a tap. */
@Composable
private fun MethodCard(d: Detail, s: EnergyShown, split: EnergySplit, startOpen: Boolean) {
    var open by rememberSaveable { mutableStateOf(startOpen) }
    Card {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
            .clickable(role = Role.Button, onClickLabel = if (open) "Close the method" else "Open the method") { open = !open }
            .semantics(mergeDescendants = true) { stateDescription = if (open) "Open" else "Closed" }, verticalAlignment = Alignment.CenterVertically) {
            Text("How the battery is calculated", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink, modifier = Modifier.weight(1f))
            Canvas(Modifier.size(20.dp)) {
                val (tip, side) = if (open) 0.35f to 0.65f else 0.65f to 0.35f
                val p = Path().apply { moveTo(size.width * 0.2f, size.height * side); lineTo(size.width * 0.5f, size.height * tip); lineTo(size.width * 0.8f, size.height * side) }
                drawPath(p, Dk.ink2, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        if (open) for ((name, text) in methodText(d, s, split)) {
            Column(Modifier.fillMaxWidth().padding(top = 10.dp).semantics(mergeDescendants = true) {}) {
                Text(name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Dk.label)
                Text(text, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(top = 1.dp))
            }
        }
    }
}

/** The heart rate from which an effort uses battery: the raised limit, or 24% of the reserve when that is higher. */
internal fun heartFrom(row: ScoreRow?): Double? {
    val limit = row?.hrRaisedLimit ?: return null
    val rest = row.restDayHr ?: return null
    val max = row.hrMax?.takeIf { it > rest } ?: return null
    return maxOf(limit, rest + Energy.X_MIN * (max - rest))
}

private fun methodText(d: Detail, s: EnergyShown, split: EnergySplit): List<Pair<String, String>> {
    fun one(v: Double) = String.format(EN, "%.1f", v)
    fun two(v: Double) = String.format(EN, "%.2f", v)
    val p = s.point
    val limit = heartFrom(d.row)?.let { "${it.roundToInt()} bpm" } ?: "your raised level and 24% of your heart rate reserve"
    // The parts of the physical load, in tenths of its own units: 30 units are the full battery. The heart rate part
    // is the remaining part, so that the two numbers add up to the load.
    val moved = split.part(EnergySplit.Kind.MOVEMENT).exact?.let { (abs(it) * 3).roundToInt() }
    val heart = if (moved == null || split.part(EnergySplit.Kind.HEART).exact == null) null else maxOf(0, (p.load * 10).roundToInt() - moved)
    fun tenths(v: Int?) = v?.let { one(it / 10.0) } ?: "not known"
    return listOf(
        "Formula" to "(reservoir − physical load − 70) / 30 × 100 = (${two(p.reservoir)} − ${two(p.load)} − 70) / 30 × 100 = ${percentText(split.end)}" +
            if (split.end < 0) ", shown as 0%." else ".",
        "Scale" to "100% is a full reservoir. 0% is like 29 hours awake. 4 or 5 bars: plenty. 2 or 3 bars: fair. 1 bar or none: low.",
        "Reservoir: ${one(p.reservoir)}" to "Your store of sleep, from the SAFTE model (Hursh et al. 2004). Each hour awake uses 3.5% of the battery. " +
            "The app follows up to 7 nights in a row.",
        "Charge in the night" to "Nothing in the first 5 minutes asleep, and in the 5 minutes after a wake moment longer than 1 minute. " +
            "Half speed until your heart rate is calm. Slower when your body signals are below your normal.",
        "Physical load: ${if (moved == null) "not known" else one(p.load)}" to
            "Movement ${tenths(moved)}, raised heart rate ${tenths(heart)}. An effort counts from 24% of your reserve (Wu and Wang 2002).",
        "Raised heart rate" to "It counts above $limit, and only for the effort that your movement does not explain. Sport, stress, heat or illness can be the cause." +
            (d.row?.raisedHrMin?.let { " Above your raised level${d.row.hrRaisedLimit?.let { l -> " of ${l.roundToInt()} bpm" } ?: ""} while you sat still: ${it.roundToInt()} min." } ?: ""),
        "Not in the battery" to "How you feel, and the time of day. Alertness often has a dip after lunch and a lift in the early evening.",
        "Provisional" to "No study gives the weight of the physical load, the slower charge after low body signals, or the half speed before your heart rate is calm.",
    )
}

/** Stress while still (docs/scores.md, method version 6). Information only: the minutes do not drain the battery. */
@Composable
private fun StressCard(row: ScoreRow?) {
    val still = row?.stillMin ?: return
    val grown = grownText()
    val stress = row.stressMin
    val text = when {
        stress == null -> "Learning your calm level"
        still <= 0 -> "No still time yet"
        else -> "${Scores.roundHalfUp(stress / still * 100)}% of ${hm((still * 60).toLong())} still"
    }
    Card {
        Row(Modifier.fillMaxWidth().then(if (grown) Modifier.heightIn(min = 48.dp) else Modifier.height(48.dp)).semantics(mergeDescendants = true) {
            contentDescription = "Stress while still: " + (stress?.let { "${it.roundToInt()} minutes, " } ?: "") + text
        }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("STRESS WHILE STILL", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = Dk.label)
                Text(text, fontSize = 11.sp, color = Dk.ink2, maxLines = if (grown) 2 else 1, modifier = Modifier.padding(top = 2.dp))
            }
            Text(stress?.let { "${it.roundToInt()} min" } ?: "–", style = figure, fontSize = 18.sp, color = Dk.ink,
                textAlign = TextAlign.End, modifier = if (grown) Modifier.padding(start = 10.dp) else Modifier.width(80.dp))
        }
        val calmHr = row.calmHr
        val calmRmssd = row.calmRmssd
        Formula(
            if (calmHr == null || calmRmssd == null) {
                "The calm level needs 8 hours of still time in 28 days. Until then, the app counts no stress minutes."
            } else {
                "A 5-minute period counts when you are awake and still, your heart rate is more than " +
                    "${Stress.HR_MARGIN.roundToInt()} bpm above your calm level (${calmHr.roundToInt()} bpm) and your HRV is " +
                    "below ${(Stress.RMSSD_FACTOR * 100).roundToInt()}% of your calm level (${calmRmssd.roundToInt()} ms). " +
                    "The calm level is the calmest quarter of your still periods in 28 days. The amber marks on the curve " +
                    "show when. Stress itself does not drain the battery. A clearly raised heart rate can. The limits are provisional."
            },
        )
    }
}

// ── 30 days ─────────────────────────────────────────────────────────────────

@Composable
private fun TrendCard(score: Score, d: Detail) = Card {
    Kicker(if (score == Score.ENERGY) "30 days · at wake-up" else "30 days", Modifier.padding(bottom = 8.dp))
    val low = score.low(d.row)
    val high = score.high(d.row)
    val values = d.days.map { score.value(it.second) }
    val shown = values.count { it != null }
    // Each bar starts at the origin of the dial: 0, or 50 for Readiness (the normal of the user).
    val base = score.origin * 100.0
    Canvas(Modifier.fillMaxWidth().height(48.dp).semantics { contentDescription = "${score.label}, last 30 days: $shown days with a score" }) {
        fun y(v: Double) = size.height - (v / 100).toFloat() * size.height
        if (low != null && high != null) normalBand(y(high), y(low), 0.11f)
        if (base > 0) drawLine(Dk.range(0.35f), Offset(0f, y(base)), Offset(size.width, y(base)), 1.dp.toPx())
        val gap = 3.dp.toPx()
        val w = (size.width - gap * (values.size - 1)) / values.size
        val stub = 3.dp.toPx()
        values.forEachIndexed { i, v ->
            val c = when {
                v == null -> Dk.empty
                i == values.lastIndex -> score.color
                else -> Dk.past(score.color, 0.33f)
            }
            val (top, h) = when {
                v == null -> (if (base > 0) y(base) - stub / 2 else size.height - stub) to stub
                base > 0 -> {
                    val a = y(maxOf(v.toDouble(), base))
                    val b = y(minOf(v.toDouble(), base))
                    if (b - a < stub) (if (v >= base) y(base) - stub else y(base)) to stub else a to (b - a)
                }
                else -> maxOf(stub, v / 100f * size.height).let { size.height - it to it }
            }
            drawRoundRect(c, Offset(i * (w + gap), top), Size(w, h), CornerRadius(2.dp.toPx()))
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(d.days.first().first.format(SHORT), fontSize = 10.sp, color = Dk.ink2)
        Text(d.date.format(SHORT), fontSize = 10.sp, color = Dk.ink2)
    }
}
