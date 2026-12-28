package nl.neverhealth.loop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The backup that comes in, for the screen. */
sealed class ImportView {
    data object None : ImportView()
    /** [part]: from 0 to 1; null: not known. */
    data class Running(val part: Float?) : ImportView()
    data class Done(val result: Imported) : ImportView()
    /** [password]: the user can try a different one for the same file. */
    data class Failed(val why: String, val password: Boolean = false) : ImportView()

    companion object {
        fun why(e: Throwable): String = when (e) {
            is BadBackup.NotABackup -> "This is not a neverhealth backup file."
            is BadBackup.WrongPassword -> "The password is not correct for this file."
            is BadBackup.TooNew -> "A newer version of the app made this file. Update the app first."
            is BadBackup.Damaged -> "The file is damaged or not complete. Nothing changed on this phone."
            is NoSpace -> "The phone has too little free space for this file."
            is NoMemory -> "The app had too little memory. Try again."
            else -> "The app could not read the file. Try again."
        }

        private val DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)

        fun done(r: Imported): String {
            val days = if (r.first != null && r.last != null) "The file has data from ${r.first.format(DAY)} to ${r.last.format(DAY)}. " else ""
            return days + (if (r.added == 0) "All of it was here already." else "The app added what was not here yet.") +
                if (r.damaged > 0) " It skipped ${r.damaged} damaged ${if (r.damaged == 1) "part" else "parts"}." else ""
        }
    }
}

/** What the backup does, for the Loop tab and [BackupScreen]. All null: there is no backup. */
data class BackupView(
    /** The name of the file; null: the user did not choose a place yet. */
    val file: String? = null,
    /** "14:05" or "10 Nov 14:05"; null: no good backup yet. */
    val last: String? = null,
    val size: Long = 0,
    /** The file is in the storage of this phone. */
    val onPhone: Boolean = false,
    /** From 0 to 1 while a backup runs. */
    val saving: Float? = null,
    /** What the user must know; normally null. */
    val problem: String? = null,
    /** Only a new place helps. */
    val gone: Boolean = false,
) {
    /** The line on the Loop tab, and true when it asks for attention. */
    fun line(): Pair<String, Boolean> = when {
        file == null -> "No backup yet. If you uninstall the app or lose the phone, the data is gone." to true
        problem != null -> problem to true
        last != null -> "Last backup $last" to false
        else -> "The first backup is running" to false
    }
}

/** What the user types. Never in the saved state of the activity: a password must not go to the disk. */
data class PasswordForm(val password: String = "", val again: String = "", val show: Boolean = false, val tried: Boolean = false) {
    /** The errors of a new password, for the two fields. */
    fun errors(): Pair<String?, String?> =
        (if (password.length < Backup.MIN_PASSWORD) "Use ${Backup.MIN_PASSWORD} or more characters." else null) to
            (if (password != again) "The two passwords are not the same." else null)
}

/** The user chose a file, and the app needs the password. [new]: a new backup; otherwise a file to take in. */
data class PasswordAsk(val new: Boolean, val file: String, val onPhone: Boolean = false, val failed: String? = null, val busy: Boolean = false)

class BackupActions(
    val choosePlace: () -> Unit = {},
    val chooseFile: () -> Unit = {},
    val form: (PasswordForm) -> Unit = {},
    val confirm: () -> Unit = {},
    val again: () -> Unit = {},
    val back: () -> Unit = {},
)

/** "Backup", from the Loop tab and from the first step of the setup ([setup]: only to take in a file). Pure: [MainActivity] does the work. */
@Composable
fun BackupScreen(v: BackupView, import: ImportView, ask: PasswordAsk?, form: PasswordForm, a: BackupActions, setup: Boolean = false, notice: String? = null) {
    GrownText { Column(Modifier.fillMaxSize().background(Dk.bg).verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        Head(if (setup) "Restore a backup" else "Backup", a.back)
        when {
            ask != null -> Password(ask, form, a)
            else -> {
                notice?.let { Card { Line(it, warn = true) } }
                if (!setup) Card {
                    if (v.file == null) {
                        Heading("Keep your data safe")
                        Line("Choose a place once, such as Google Drive, and set a password. The app then keeps one file there up to date by itself.")
                        Line("The app encrypts the file on this phone. Without your password, nobody can read it.")
                        Main("Choose a place", a.choosePlace)
                    } else {
                        Heading(if (v.problem != null) "The backup needs attention" else if (v.last == null) "The first backup is running" else "The backup is on")
                        v.problem?.let { Line(it, warn = true) }
                        Line(v.file + (v.last?.let { "\nLast backup $it, ${size(v.size)}. The app opened the file again and checked it." } ?: ""))
                        if (v.onPhone) Line("This file is on the phone itself. If you lose the phone, you also lose the backup. The app also deletes nothing from the Loop, and the Loop can become full. Google Drive is a better place.")
                        v.saving?.let { Bar(it) }
                        if (v.gone) Main("Choose a new place", a.choosePlace)
                        else {
                            if (v.problem != null && v.saving == null) Main("Try again", a.again)
                            Other("Choose a different place or password", a.choosePlace)
                        }
                    }
                }
                Card {
                    Heading(if (setup) "Bring back your data" else "Bring in earlier data")
                    when (import) {
                        is ImportView.Running -> {
                            Line("Reading the file. Keep the app open. This can take some minutes.")
                            Bar(import.part)
                        }
                        is ImportView.Done -> {
                            Line(ImportView.done(import.result))
                            if (setup) Main("Continue", a.back) else Other("Choose another file", a.chooseFile)
                        }
                        else -> {
                            if (import is ImportView.Failed) Line(import.why, warn = true)
                            Line("Choose a backup file of this app, for example from your earlier phone. The app adds what is not here yet. It replaces nothing.")
                            Main("Choose a file", a.chooseFile, quiet = !setup)
                        }
                    }
                }
            }
        }
    } }
}

@Composable
private fun Password(ask: PasswordAsk, form: PasswordForm, a: BackupActions) = Card {
    val errors = if (ask.new && form.tried) form.errors() else null to null
    Heading(if (ask.new) "Set a password" else "Give the password of the backup")
    Line(ask.file)
    if (ask.new) {
        Line("Keep this password in a safe place that is not on this phone. Without it, nobody can open the backup, and nobody can reset it.", warn = true)
        if (ask.onPhone) Line("This place is on the phone itself. If you lose the phone, you also lose the backup. A place such as Google Drive is safer.")
    }
    Secret(form.password, "Password", form.show, errors.first, last = !ask.new) { a.form(form.copy(password = it)) }
    if (ask.new) Secret(form.again, "The same password again", form.show, errors.second, last = true) { a.form(form.copy(again = it)) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(form.show, role = Role.Checkbox) { a.form(form.copy(show = it)) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(form.show, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Dk.ink, checkmarkColor = Dk.bg, uncheckedColor = Dk.ink2))
        Text("Show the password", fontSize = 14.sp, color = Dk.label, modifier = Modifier.padding(start = 10.dp))
    }
    ask.failed?.let { Line(it, warn = true) }
    if (ask.busy) Bar(null)
    else Main(if (ask.new) "Start the backup" else "Bring in the data", a.confirm)
}

@Composable
private fun Head(title: String, onBack: () -> Unit) = Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 20.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button) { onBack() }.semantics { contentDescription = "Back" }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(24.dp)) {
            val p = Path().apply { moveTo(size.width * 0.62f, size.height * 0.21f); lineTo(size.width * 0.33f, size.height * 0.5f); lineTo(size.width * 0.62f, size.height * 0.79f) }
            drawPath(p, Dk.ink, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
    Text(title, style = figure, fontSize = 22.sp, color = Dk.ink, modifier = Modifier.padding(start = 4.dp).semantics { heading() })
}

private fun size(bytes: Long) = if (bytes < 1_000_000) "${(bytes / 1000).coerceAtLeast(1)} kB" else String.format(Locale.UK, "%.1f MB", bytes / 1e6)

@Composable
private fun Heading(text: String) = Text(text, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Dk.ink)

@Composable
private fun Line(text: String, warn: Boolean = false) =
    Text(text, fontSize = 13.sp, lineHeight = 18.sp, color = if (warn) Dk.amber else Dk.ink2, modifier = Modifier.padding(top = 8.dp))

@Composable
private fun ColumnScope.Main(text: String, onClick: () -> Unit, quiet: Boolean = false) =
    if (quiet) Other(text, onClick)
    else Button(onClick = onClick, modifier = Modifier.padding(top = 12.dp).heightIn(min = 48.dp), colors = ButtonDefaults.buttonColors(containerColor = Dk.ink, contentColor = Dk.bg)) {
        Text(text, fontWeight = FontWeight.Bold)
    }

@Composable
private fun Other(text: String, onClick: () -> Unit) = TextButton(onClick = onClick, modifier = Modifier.padding(top = 4.dp).heightIn(min = 48.dp)) {
    Text(text, fontSize = 14.sp, color = Dk.ink, fontWeight = FontWeight.SemiBold)
}

/** Without a known part, an animation; the screen images show a fixed one ([LocalStill]). */
@Composable
private fun Bar(part: Float?) {
    val modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp)
    val known = part ?: 0.4f.takeIf { LocalStill.current }
    if (known == null) LinearProgressIndicator(modifier, color = Dk.ready, trackColor = Dk.track)
    else LinearProgressIndicator(progress = { known }, modifier = modifier, color = Dk.ready, trackColor = Dk.track, drawStopIndicator = {})
}

@Composable
private fun Secret(text: String, name: String, show: Boolean, wrong: String?, last: Boolean, onText: (String) -> Unit) = Column(Modifier.padding(top = 14.dp)) {
    Text(name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink)
    BasicTextField(
        text, onValueChange = { onText(it.take(200)) }, singleLine = true,
        textStyle = LocalTextStyle.current.copy(fontSize = 17.sp, color = Dk.ink), cursorBrush = SolidColor(Dk.ink),
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        // The type also tells the keyboard not to learn the text.
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = if (last) ImeAction.Done else ImeAction.Next),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).semantics { contentDescription = name; if (!show) password(); wrong?.let { error(it) } },
        decorationBox = { inner ->
            val shape = RoundedCornerShape(12.dp)
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape).background(Dk.bg).border(if (wrong != null) 2.dp else 1.dp, if (wrong != null) Dk.amber else Dk.ink2, shape)
                .padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) { inner() }
        },
    )
    wrong?.let { Text(it, fontSize = 13.sp, lineHeight = 18.sp, color = Dk.amber, modifier = Modifier.padding(top = 6.dp)) }
}

/** The card on the Loop tab that opens [BackupScreen]. */
@Composable
internal fun BackupCard(v: BackupView, onOpen: () -> Unit) = Card(onClick = onOpen, clickLabel = "Open Backup") {
    val (text, warn) = v.line()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Backup", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Dk.ink)
            Text(text, fontSize = 12.sp, lineHeight = 17.sp, color = if (warn) Dk.amber else Dk.ink2, modifier = Modifier.padding(top = 3.dp))
        }
        Canvas(Modifier.padding(start = 10.dp).size(20.dp)) {
            val p = Path().apply { moveTo(size.width * 0.38f, size.height * 0.2f); lineTo(size.width * 0.68f, size.height * 0.5f); lineTo(size.width * 0.38f, size.height * 0.8f) }
            drawPath(p, Dk.ink2, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
