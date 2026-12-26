package nl.neverhealth.loop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val EN = Locale.UK
private val DAY = DateTimeFormatter.ofPattern("EEE d MMM", EN)
private val DAY_YEAR = DateTimeFormatter.ofPattern("EEE d MMM yyyy", EN)

/** The periods with their notes, for the card on the Trends tab and for [PeriodsScreen]. [nights]: see [Periods.nights]. */
data class PeriodsState(val today: LocalDate, val periods: List<Periods.Period>, val notes: List<PhoneNote>, val nights: Int) {
    fun notesOf(p: Periods.Period) = notes.filter { it.covers(p.start, p.end) }

    companion object {
        fun of(today: LocalDate, rows: Map<LocalDate, ScoreRow>, notes: List<PhoneNote>) =
            PeriodsState(today, Periods.of(rows), notes, Periods.nights(rows))
    }
}

/** The note that the user writes now, for the days [from] to [to]. Null in the caller: no note is open. */
data class NoteDraft(val from: LocalDate, val to: LocalDate, val text: String = "", val tags: Set<String> = emptySet(), val existing: Boolean = false) {
    /** A sync can make the period longer while the user writes. */
    fun isFor(p: Periods.Period) = from <= p.end && p.start <= to

    /** For the saved state of the activity. */
    fun toList() = listOf("$from", "$to", text, tags.joinToString(","), "$existing")

    companion object {
        fun of(l: List<String>) = NoteDraft(LocalDate.parse(l[0]), LocalDate.parse(l[1]), l[2], l[3].split(",").filter { it.isNotEmpty() }.toSet(), l[4].toBoolean())

        fun of(p: Periods.Period, notes: List<PhoneNote>) = NoteDraft(p.start, p.end, notes.map { it.text }.filter { it.isNotEmpty() }.joinToString(" "),
            notes.flatMap { it.tags }.toSet(), notes.isNotEmpty())
    }
}

/** "Sat 3 Oct", or "Sat 3 Oct – Mon 5 Oct". With the year when it is not this year. */
internal fun periodDates(p: Periods.Period, today: LocalDate): String {
    fun day(d: LocalDate) = d.format(if (d.year == today.year) DAY else DAY_YEAR)
    return if (p.start == p.end) day(p.start) else "${day(p.start)} – ${day(p.end)}"
}

/** The line on the Trends tab. It tells what is there, and never asks for a note. */
internal fun periodsLine(state: PeriodsState): String = when {
    state.periods.isNotEmpty() -> "Last: ${periodDates(state.periods.last(), state.today)}"
    state.nights < Scores.MIN_DAYS -> "Your normal range needs ${Scores.MIN_DAYS} nights."
    else -> "None so far"
}

private fun name(s: Periods.Sign) = when (s) {
    Periods.Sign.HRV -> "HRV"
    Periods.Sign.HEART_RATE -> "Resting heart rate"
    Periods.Sign.BREATHING -> "Breathing rate"
    Periods.Sign.SLEEP -> "Sleep score"
    Periods.Sign.SLEEP_TIME -> "Sleep time"
    Periods.Sign.SKIN -> "Skin temperature"
}

private fun number(s: Periods.Sign, v: Double) = when (s) {
    Periods.Sign.HRV, Periods.Sign.HEART_RATE, Periods.Sign.SLEEP -> v.roundToInt().toString()
    Periods.Sign.BREATHING, Periods.Sign.SKIN -> String.format(EN, "%.1f", v)
    Periods.Sign.SLEEP_TIME -> hm((v * 3600).roundToLong())
}

private fun unit(s: Periods.Sign) = when (s) {
    Periods.Sign.HRV -> " ms"
    Periods.Sign.HEART_RATE -> " bpm"
    Periods.Sign.BREATHING -> " /min"
    Periods.Sign.SKIN -> " °C"
    Periods.Sign.SLEEP, Periods.Sign.SLEEP_TIME -> ""
}

/** The card on the Trends tab that opens [PeriodsScreen]. */
@Composable
internal fun PeriodsCard(line: String, onOpen: () -> Unit) = Card(top = 14, onClick = onOpen, clickLabel = "Open Unusual periods") {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Unusual periods", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Dk.ink)
            Text(line, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(top = 3.dp))
        }
        Canvas(Modifier.padding(start = 10.dp).size(20.dp)) {
            val p = Path().apply { moveTo(size.width * 0.38f, size.height * 0.2f); lineTo(size.width * 0.68f, size.height * 0.5f); lineTo(size.width * 0.38f, size.height * 0.8f) }
            drawPath(p, Dk.ink2, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/**
 * The periods that differed from the normal of the user, the newest first, each with an optional note. Pure:
 * [MainActivity] holds [draft] and stores the note. [state] null: still loading. The screen never asks for a note.
 */
@Composable
fun PeriodsScreen(state: PeriodsState?, draft: NoteDraft?, failed: Boolean = false, onDraft: (NoteDraft?) -> Unit, onSave: (NoteDraft) -> Unit, onBack: () -> Unit) {
    GrownText { Column(Modifier.fillMaxSize().background(Dk.bg).verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        Header(onBack)
        Text("Nights that were less good than your own normal. A note is optional.",
            fontSize = 13.sp, lineHeight = 18.sp, color = Dk.ink2, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp))
        if (state == null) return@Column
        if (state.periods.isEmpty()) {
            Note(if (state.nights < Scores.MIN_DAYS) "Your normal range needs ${Scores.MIN_DAYS} nights. The app has ${state.nights} now." else "No unusual periods so far.")
            return@Column
        }
        for (p in state.periods.asReversed()) PeriodCard(p, state, draft?.takeIf { it.isFor(p) }, failed, onDraft, onSave)
        Note("Each date is the day on which you woke up. The app does not know the cause: illness, alcohol, stress, heat and hard training can all give the same signals. " +
            "Your notes also go to your laptop. Notes that you make on the laptop do not show here.")
    } }
}

@Composable
private fun Header(onBack: () -> Unit) = Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 20.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button) { onBack() }.semantics { contentDescription = "Back" }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(24.dp)) {
            val p = Path().apply { moveTo(size.width * 0.62f, size.height * 0.21f); lineTo(size.width * 0.33f, size.height * 0.5f); lineTo(size.width * 0.62f, size.height * 0.79f) }
            drawPath(p, Dk.ink, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
    Text("Unusual periods", style = figure, fontSize = 22.sp, color = Dk.ink, modifier = Modifier.padding(start = 4.dp).semantics { heading() })
}

@Composable
private fun PeriodCard(p: Periods.Period, state: PeriodsState, draft: NoteDraft?, failed: Boolean, onDraft: (NoteDraft?) -> Unit, onSave: (NoteDraft) -> Unit) = Card {
    Text(periodDates(p, state.today), fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Dk.ink, modifier = Modifier.semantics { heading() })
    if (p.days > 1) Text("${p.days} days, the largest difference of each value", fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(top = 2.dp))
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { for (f in p.worst) Difference(f) }
    val notes = state.notesOf(p)
    if (draft != null) {
        Editor(draft, failed, onDraft, onSave)
        return@Card
    }
    if (notes.isNotEmpty()) Column(Modifier.padding(top = 12.dp)) {
        for (n in notes) {
            if (n.text.isNotEmpty()) Text(n.text, fontSize = 14.sp, lineHeight = 20.sp, color = Dk.label)
            if (n.tags.isNotEmpty()) Text(n.tags.joinToString(" · ") { NoteTag.label(it) }, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2)
        }
    }
    Action(if (notes.isEmpty()) "Add a note" else "Change the note", Dk.ink2) { onDraft(NoteDraft.of(p, notes)) }
}

/** One value of the period and the normal of that night. With large text, they go under each other. */
@Composable
private fun Difference(f: Periods.Flag) {
    val line = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
    val title: @Composable (Modifier) -> Unit = { Text(name(f.sign), fontSize = 13.sp, color = Dk.label, modifier = it) }
    val value: @Composable () -> Unit = {
        Text(number(f.sign, f.value) + unit(f.sign), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink)
        Text("normal ${number(f.sign, f.normal)}", fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(start = 8.dp))
    }
    if (largeText()) Column(line) {
        title(Modifier)
        Row(verticalAlignment = Alignment.CenterVertically) { value() }
    } else Row(line, verticalAlignment = Alignment.CenterVertically) {
        title(Modifier.weight(1f))
        value()
    }
}

@Composable
private fun Action(text: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Box(modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { onClick() }, contentAlignment = Alignment.CenterStart) {
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = color)
    }

/** The note of one period: the causes to tap, and a free text. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Editor(draft: NoteDraft, failed: Boolean, onDraft: (NoteDraft?) -> Unit, onSave: (NoteDraft) -> Unit) = Column(Modifier.padding(top = 14.dp)) {
    val shape = RoundedCornerShape(12.dp)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (t in NoteTag.entries) {
            val on = t.tag in draft.tags
            // The chip is 48 dp high for the finger, and lower for the eye.
            Box(Modifier.heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox) { onDraft(draft.copy(tags = if (it) draft.tags + t.tag else draft.tags - t.tag)) },
                contentAlignment = Alignment.Center) {
                Text(t.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (on) Dk.bg else Dk.label,
                    modifier = Modifier.clip(shape).background(if (on) Dk.ink else Dk.track).padding(horizontal = 12.dp, vertical = 9.dp))
            }
        }
    }
    BasicTextField(
        draft.text, onValueChange = { onDraft(draft.copy(text = it.take(Notes.MAX_TEXT))) },
        textStyle = LocalTextStyle.current.copy(fontSize = 15.sp, lineHeight = 21.sp, color = Dk.ink), cursorBrush = SolidColor(Dk.ink),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp).semantics { contentDescription = "Note" },
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape).background(Dk.bg).border(1.dp, Dk.ink2, shape).padding(12.dp), contentAlignment = Alignment.CenterStart) {
                if (draft.text.isEmpty()) Text("What was different?", fontSize = 15.sp, color = Dk.ink2)
                inner()
            }
        },
    )
    if (failed) Text("The app could not save this. Try again.", fontSize = 13.sp, lineHeight = 18.sp, color = Dk.amber, modifier = Modifier.padding(top = 8.dp))
    FlowRow(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
        Button(onClick = { onSave(draft) }, modifier = Modifier.heightIn(min = 48.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Dk.ink, contentColor = Dk.bg)) { Text("Save", fontWeight = FontWeight.Bold) }
        Action("Cancel", Dk.label) { onDraft(null) }
        if (draft.existing) Action("Remove the note", Dk.label) { onSave(draft.copy(text = "", tags = emptySet())) }
    }
}
