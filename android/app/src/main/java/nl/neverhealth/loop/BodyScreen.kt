package nl.neverhealth.loop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate

/** The body values of today. Null: no value. [first]: nobody gave a value yet, thus the first ones apply to all days. */
data class BodyNow(
    val sex: String?,
    val birthDate: String?,
    val heightCm: Float?,
    val weightKg: Float?,
    val maxHr: Int?,
    val restingHr: Int?,
    val vo2Max: Int?,
    val estimated: Set<String> = emptySet(),
    val first: Boolean = false,
    /** The first values are of today: a correction replaces them for all days. */
    val firstDay: Boolean = false,
    /** The highest heart rate that a training showed. */
    val peak: Int? = null,
    /** A stored change is unreadable ([BodyStore.unseen]). */
    val unseen: Boolean = false,
)

/** What the user typed. [unknown]: the fields with "I don't know". [again]: the user
 * chose "I don't know" on this screen, thus the app makes a new estimate. [tried]: after a tap on Save, the screen shows the errors. */
data class BodyForm(
    val sex: String? = null,
    val day: String = "",
    val month: String = "",
    val year: String = "",
    val height: String = "",
    val weight: String = "",
    val maxHr: String = "",
    val restingHr: String = "",
    val vo2Max: String = "",
    val unknown: Set<String> = emptySet(),
    val tried: Boolean = false,
    val again: Set<String> = emptySet(),
) {
    /** For the saved state of the activity. */
    fun toList() = listOf(sex.orEmpty(), day, month, year, height, weight, maxHr, restingHr, vo2Max, unknown.joinToString(","), "$tried", again.joinToString(","))

    /** [change]: what to store, only the values that are different; null when nothing changed or when there is an error. */
    class Checked(val errors: Map<String, String>, val estimates: Map<String, Int>, val change: BodySetting?)

    fun check(now: BodyNow, today: LocalDate): Checked {
        val errors = mutableMapOf<String, String>()
        /** An empty field is an error only at the first use, or when there was a value. */
        fun missing(name: String, had: Boolean, text: String) { if (had || now.first) errors[name] = text }

        if (sex == null) missing("sex", now.sex != null, "Choose one.")

        var born: LocalDate? = null
        if (listOf(day, month, year).all { it.isBlank() }) missing("birthDate", now.birthDate != null, "Give your birth date.")
        else {
            born = runCatching { LocalDate.of(year.trim().toInt(), month.trim().toInt(), day.trim().toInt()) }.getOrNull()
            if (born == null) errors["birthDate"] = "This date does not exist."
            else if ("$born" != now.birthDate && Body.age(born, today) !in AGES) {
                errors["birthDate"] = "Your age must be ${AGES.first} to ${AGES.last} years."
                born = null
            }
        }

        fun number(name: String, text: String, old: Float?, range: IntRange, unit: String, what: String): Float? {
            if (text.isBlank()) { missing(name, old != null, "Give your $what."); return null }
            val v = text.trim().replace(',', '.').toFloatOrNull()
            if (v != null && v == old) return v // a value of before these limits can stay
            if (v == null || v < range.first || v > range.last) errors[name] = "Give a number from ${range.first} to ${range.last}$unit."
            return v.takeIf { name !in errors }
        }
        val h = number("heightCm", height, now.heightCm, HEIGHT, " cm", "height")
        val w = number("weightKg", weight, now.weightKg, WEIGHT, " kg", "weight")

        val estimates = mutableMapOf<String, Int>()
        val age = born?.let { Body.age(it, today) }
        // A corrected birth date or sex, and on the first day a corrected weight: the estimate was from a wrong value.
        val newAge = born?.toString() != now.birthDate
        val stale = again + (if (newAge) setOf("maxHr") else emptySet()) +
            (if (newAge || sex != now.sex || now.firstDay && w != now.weightKg) setOf("vo2Max") else emptySet())
        /** Without such a correction, the stored estimate stays: a birthday or a later weight does not change it. */
        fun whole(name: String, text: String, old: Int?, range: IntRange, what: String, guess: () -> Int?): Int? {
            if (name in unknown) {
                val v = old?.takeIf { name in now.estimated && name !in stale } ?: guess()
                if (v == null) errors[name] = when {
                    name == "vo2Max" && (born == null || sex == null || w == null) -> "The app needs your sex, birth date and weight for this."
                    born == null -> "The app needs your birth date for this."
                    age !in Body.ESTIMATE_AGES -> "The app can estimate this only for age ${Body.ESTIMATE_AGES.first} to ${Body.ESTIMATE_AGES.last}. Give a value."
                    else -> "The app cannot estimate this for you. Give a value."
                } else estimates[name] = v
                return v
            }
            if (text.isBlank()) { missing(name, old != null, "Give your $what, or choose \"I don't know\"."); return null }
            val v = text.trim().toIntOrNull()
            if (v != null && v == old) return v
            if (v == null || v !in range) errors[name] = "Give a whole number from ${range.first} to ${range.last}."
            return v.takeIf { name !in errors }
        }
        val rest = whole("restingHr", restingHr, now.restingHr, REST, "resting heart rate") { Body.RESTING_HR }
        val max = whole("maxHr", maxHr, now.maxHr, MAX, "maximum heart rate") { age?.let(Body::estimateMaxHr) }
        val vo2 = whole("vo2Max", vo2Max, now.vo2Max, VO2, "VO2max") {
            if (age == null || sex == null || w == null) null else Body.estimateVo2max(age, sex == "FEMALE", w)
        }
        if (max != null && rest != null && max <= rest && (max != now.maxHr || rest != now.restingHr)) {
            errors["maxHr"] = "Your maximum must be higher than your resting heart rate."
        }

        fun <T> T.ifNew(name: String, old: T): T? = takeIf { it != old || (name in unknown) != (name in now.estimated) }
        val change = BodySetting(
            from = "$today", sex = sex.ifNew("sex", now.sex), birthDate = born?.toString().ifNew("birthDate", now.birthDate),
            heightCm = h.ifNew("heightCm", now.heightCm), weightKg = w.ifNew("weightKg", now.weightKg),
            maxHr = max.ifNew("maxHr", now.maxHr), restingHr = rest.ifNew("restingHr", now.restingHr), vo2Max = vo2.ifNew("vo2Max", now.vo2Max),
        )
        return Checked(errors, estimates, change.takeIf { errors.isEmpty() && it.fields().isNotEmpty() }
            ?.let { it.copy(estimated = it.fields().filter { f -> f in unknown }.ifEmpty { null }) })
    }

    companion object {
        // The limits of `neverhealth body` (body.py), and for the last two those that the Loop accepts.
        val AGES = 10..110
        val HEIGHT = 100..240
        val WEIGHT = 30..300
        val MAX = 100..230
        val REST = 30..120
        val VO2 = 10..95

        fun of(now: BodyNow): BodyForm {
            val born = now.birthDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            fun text(v: Float?) = v?.let { if (it == it.toInt().toFloat()) "${it.toInt()}" else "$it" }.orEmpty()
            fun text(name: String, v: Int?) = v?.takeIf { name !in now.estimated }?.toString().orEmpty()
            return BodyForm(
                now.sex, born?.dayOfMonth?.toString().orEmpty(), born?.monthValue?.toString().orEmpty(), born?.year?.toString().orEmpty(),
                text(now.heightCm), text(now.weightKg), text("maxHr", now.maxHr), text("restingHr", now.restingHr), text("vo2Max", now.vo2Max),
                now.estimated,
            )
        }

        fun of(l: List<String>) = BodyForm(l[0].ifEmpty { null }, l[1], l[2], l[3], l[4], l[5], l[6], l[7], l[8],
            names(l[9]), l[10].toBoolean(), names(l[11]))

        private fun names(text: String) = text.split(",").filter { it.isNotEmpty() }.toSet()
    }
}

/** The names of the estimated values in a sentence. */
private val ESTIMATE_NAMES = linkedMapOf("maxHr" to "maximum heart rate", "restingHr" to "resting heart rate", "vo2Max" to "VO2max")

/** One line for the screens that use an estimated value; null without one. */
internal fun estimateLine(estimated: Set<String>): String? {
    val names = ESTIMATE_NAMES.filterKeys { it in estimated }.values.toList()
    if (names.isEmpty()) return null
    val list = if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()
    return "Your $list ${if (names.size == 1) "is" else "are"} estimated. To give your own value, open About you in the Loop tab."
}

/** The same for the heart rate zones, which use only the two heart rates. */
internal fun zoneEstimate(estimated: Set<String>): String? = when {
    "maxHr" in estimated && "restingHr" in estimated -> "These zones use an estimated maximum and an estimated resting heart rate."
    "maxHr" in estimated -> "These zones use an estimated maximum heart rate."
    "restingHr" in estimated -> "These zones use an estimated resting heart rate."
    else -> null
}

/** The line on the Loop tab under "About you". Not the weight: another person can see this tab. */
internal fun aboutLine(now: BodyNow): String {
    if (now.first) return "No values yet. With them, your heart rate counts in Load and Energy."
    return now.maxHr?.let { "Maximum heart rate $it" + if ("maxHr" in now.estimated) ", estimated" else "" } ?: "Your body values"
}

/** "About you": the body values, from the Loop tab. Pure: [MainActivity] holds [form] and stores the change. */
@Composable
fun BodyScreen(now: BodyNow, form: BodyForm, today: LocalDate, failed: Boolean = false, onForm: (BodyForm) -> Unit, onSave: () -> Unit, onBack: () -> Unit) {
    val checked = form.check(now, today)
    val errors = if (form.tried) checked.errors else emptyMap()
    GrownText { Column(Modifier.fillMaxSize().background(Dk.bg)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Header(onBack)
            Text(
                if (now.first) "The app needs these values for Load, Energy and your heart rate zones. They apply to all days. You can correct them today. From tomorrow, a change applies from the day on which you make it."
                else if (now.firstDay) "You gave these values today. A correction applies to all days."
                else "A change applies from today. Your earlier scores stay the same.",
                fontSize = 13.sp, lineHeight = 18.sp, color = Dk.ink2, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp),
            )
            if (now.unseen) Text("The app cannot read one of your saved changes, thus it does not count. Check your values, then tap Save.",
                fontSize = 13.sp, lineHeight = 18.sp, color = Dk.amber, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp))
            Card {
                Name("Sex")
                Row(Modifier.padding(top = 8.dp).clip(RoundedCornerShape(14.dp)).background(Dk.track).padding(3.dp)) {
                    for ((key, label) in listOf("FEMALE" to "Female", "MALE" to "Male")) {
                        val on = form.sex == key
                        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (on) Dk.bg else Dk.label,
                            modifier = Modifier.clip(RoundedCornerShape(11.dp)).background(if (on) Dk.ink else Color.Transparent)
                                .clickable(role = Role.RadioButton) { onForm(form.copy(sex = key)) }.semantics { selected = on }
                                .padding(horizontal = 18.dp, vertical = 11.dp))
                    }
                }
                Error(errors["sex"])

                Name("Birth date", Modifier.padding(top = 18.dp))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val bad = "birthDate" in errors
                    Field(form.day, "Day", Modifier.weight(1f), bad, small = "Day", max = 2) { onForm(form.copy(day = it)) }
                    Field(form.month, "Month", Modifier.weight(1.15f), bad, small = "Month", max = 2) { onForm(form.copy(month = it)) }
                    Field(form.year, "Year", Modifier.weight(1.5f), bad, small = "Year", max = 4) { onForm(form.copy(year = it)) }
                }
                Error(errors["birthDate"])

                Name("Height", Modifier.padding(top = 18.dp))
                Field(form.height, "Height in centimeters", Modifier.padding(top = 8.dp), "heightCm" in errors, unit = "cm", decimal = true) { onForm(form.copy(height = it)) }
                Error(errors["heightCm"])

                Name("Weight", Modifier.padding(top = 18.dp))
                Field(form.weight, "Weight in kilograms", Modifier.padding(top = 8.dp), "weightKg" in errors, unit = "kg", decimal = true) { onForm(form.copy(weight = it)) }
                Error(errors["weightKg"])
                Hint("These four values do not change your scores directly. The app uses them for the estimates below, and to set up the Loop after a factory reset.")
            }
            Card {
                Known("maxHr", "Maximum heart rate", "bpm", form.maxHr, "From your age.", form, checked, errors, onForm) { onForm(form.copy(maxHr = it)) }
                Hint("For Load, Energy and your heart rate zones." + (now.peak?.let { " A training showed $it bpm. The app uses the higher of the two." } ?: ""))
            }
            Card {
                Known("restingHr", "Resting heart rate", "bpm", form.restingHr, "A usual value.", form, checked, errors, onForm) { onForm(form.copy(restingHr = it)) }
                Hint("For your heart rate zones. Load and Energy use the value that the Loop measures.")
            }
            Card {
                Known("vo2Max", "VO2max", "ml/kg/min", form.vo2Max, "From your sex, age and weight.", form, checked, errors, onForm) { onForm(form.copy(vo2Max = it)) }
                Hint("How much oxygen your body can use. For Load and Energy.")
            }
            Note("An estimate can be far from your real value. When you correct your birth date or sex, the app calculates it again. A later change of your weight does not change it.")
        }
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp)) {
            val text = if (failed) "The app could not save this. Try again." else if (errors.isNotEmpty()) "Not saved. Look at the values in amber." else null
            text?.let { Text(it, fontSize = 13.sp, lineHeight = 18.sp, color = Dk.amber, modifier = Modifier.padding(bottom = 8.dp)) }
            Button(onClick = onSave, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Dk.ink, contentColor = Dk.bg)) { Text("Save", fontWeight = FontWeight.Bold) }
        }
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
    Text("About you", style = figure, fontSize = 22.sp, color = Dk.ink, modifier = Modifier.padding(start = 4.dp).semantics { heading() })
}

/** A value that the user can leave to the app: the field, or the estimate, and "I don't know". */
@Composable
private fun Known(
    name: String, title: String, unit: String, text: String, source: String, form: BodyForm, checked: BodyForm.Checked, errors: Map<String, String>,
    onForm: (BodyForm) -> Unit, onText: (String) -> Unit,
) {
    val unknown = name in form.unknown
    Name(title)
    if (!unknown) Field(text, title, Modifier.padding(top = 8.dp), name in errors, unit = unit, onText = onText)
    else checked.estimates[name].let { v ->
        Column(Modifier.padding(top = 8.dp).semantics(mergeDescendants = true) {}) {
            if (v != null) {
                Text("$v $unit", style = figure, fontSize = 20.sp, color = Dk.ink)
                Text("Estimated. $source", fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2)
            } else if (name !in errors) Text(checked.errors[name].orEmpty(), fontSize = 13.sp, lineHeight = 18.sp, color = Dk.ink2)
        }
    }
    Error(errors[name])
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(unknown, role = Role.Checkbox) { on ->
        onForm(form.copy(unknown = if (on) form.unknown + name else form.unknown - name, again = if (on) form.again + name else form.again))
    }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(unknown, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Dk.ink, checkmarkColor = Dk.bg, uncheckedColor = Dk.ink2))
        Text("I don't know", fontSize = 14.sp, color = Dk.label, modifier = Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun Name(text: String, modifier: Modifier = Modifier) = Text(text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink, modifier = modifier)

@Composable
private fun Hint(text: String) = Text(text, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(top = 8.dp))

@Composable
private fun Error(text: String?) {
    text?.let { Text(it, fontSize = 13.sp, lineHeight = 18.sp, color = Dk.amber, modifier = Modifier.padding(top = 6.dp)) }
}

@Composable
private fun Field(text: String, spoken: String, modifier: Modifier = Modifier, bad: Boolean = false, small: String? = null, unit: String? = null,
    max: Int = 6, decimal: Boolean = false, onText: (String) -> Unit) = Column(modifier) {
    small?.let { Text(it, fontSize = 11.sp, color = Dk.ink2, modifier = Modifier.padding(bottom = 4.dp)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            text, onValueChange = { new -> onText(new.filter { it.isDigit() || decimal && it in ".," }.take(max)) }, singleLine = true,
            textStyle = LocalTextStyle.current.merge(figure).copy(fontSize = 18.sp, color = Dk.ink), cursorBrush = SolidColor(Dk.ink),
            keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number, imeAction = ImeAction.Next),
            modifier = (if (small == null) Modifier.weight(1f, fill = false).fillMaxWidth(if (unit == "ml/kg/min") 0.55f else 0.4f) else Modifier.fillMaxWidth())
                .semantics { contentDescription = spoken; if (bad) error("Not correct") },
            decorationBox = { inner ->
                val shape = RoundedCornerShape(12.dp)
                Box(Modifier.heightIn(min = 48.dp).clip(shape).background(Dk.bg).border(if (bad) 2.dp else 1.dp, if (bad) Dk.amber else Dk.ink2, shape)
                    .padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) { inner() }
            },
        )
        unit?.let { Text(it, fontSize = 14.sp, color = Dk.ink2, modifier = Modifier.padding(start = 10.dp)) }
    }
}

/** The card on the Loop tab that opens [BodyScreen]. */
@Composable
internal fun AboutCard(line: String, onOpen: () -> Unit) = Card(onClick = onOpen, clickLabel = "Open About you") {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("About you", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Dk.ink)
            Text(line, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2, modifier = Modifier.padding(top = 3.dp))
        }
        Canvas(Modifier.padding(start = 10.dp).size(20.dp)) {
            val p = Path().apply { moveTo(size.width * 0.38f, size.height * 0.2f); lineTo(size.width * 0.68f, size.height * 0.5f); lineTo(size.width * 0.38f, size.height * 0.8f) }
            drawPath(p, Dk.ink2, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
