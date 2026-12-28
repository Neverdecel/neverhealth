package nl.neverhealth.loop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The setup wizard. The app runs without Polar Flow: it finds the Loop, lets Android pair it, sets up a
 * band that has no setup, and reads it. Pure: [MainActivity] runs the steps and gives the state.
 */

data class FindView(
    /** The name of the Loop in the Android pairings of this phone; null when not paired. */
    val pairedName: String?,
    val busy: Boolean,
    val progress: String?,
    val failure: String?,
    val gaveUp: Boolean,
    /** The devices to choose from, while the app has no band yet. */
    val choices: List<FoundBand> = emptyList(),
)

data class WizardState(
    /** Null: the user did not choose a band yet. */
    val deviceId: String?,
    val steps: List<Step>,
    val current: Step,
    val flowInstalled: Boolean,
    val btPermission: Boolean,
    val notifyPermission: Boolean,
    val btOn: Boolean,
    val permissionsAsked: Boolean,
    val find: FindView,
    val probeSummary: String?,
    val ftu: Ftu?,
    val ftuBusy: Boolean,
    val ftuFailure: String?,
    val associated: Boolean,
    val associationMessage: String?,
    val reading: Boolean,
    val readProgress: String?,
    val readFailure: String?,
    /** The values of [ftu] that the app estimated. */
    val estimated: Set<String> = emptySet(),
    /** False: the data stays on this phone. */
    val storage: Boolean = true,
    /** The app has no body value yet. */
    val noBody: Boolean = false,
)

class WizardActions(
    val start: () -> Unit = {},
    val allow: () -> Unit = {},
    val openAppSettings: () -> Unit = {},
    val openFlow: () -> Unit = {},
    val retryFind: () -> Unit = {},
    val retryFtu: () -> Unit = {},
    val associate: () -> Unit = {},
    val skipBackground: () -> Unit = {},
    val aboutYou: () -> Unit = {},
    val choose: (FoundBand) -> Unit = {},
    val chooseAgain: () -> Unit = {},
    val shareLog: () -> Unit = {},
    val restore: () -> Unit = {},
)

private val TITLES = mapOf(
    Step.INTRO to "How it works",
    Step.PERMISSIONS to "Permissions",
    Step.FIND to "Find the Loop",
    Step.FTU to "Set up the Loop",
    Step.BACKGROUND to "Read in the background",
    Step.FIRST_READ to "First read",
    Step.DONE to "Done",
)

@Composable
fun SetupScreen(s: WizardState, a: WizardActions) {
    GrownText { Column(Modifier.fillMaxSize().background(Dk.bg).verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
        Text("Set up your Loop", style = figure, fontSize = 24.sp, color = Dk.ink,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp).semantics { heading() })
        val index = s.steps.indexOf(s.current)
        Text("Step ${index + 1} of ${s.steps.size}", fontSize = 13.sp, color = Dk.ink2, modifier = Modifier.padding(start = 20.dp, top = 4.dp, bottom = 4.dp))
        s.steps.forEachIndexed { i, step ->
            StepCard(i + 1, TITLES.getValue(step), done = i < index, active = step == s.current, summary = summary(step, s)) {
                when (step) {
                    Step.INTRO -> Intro(s, a)
                    Step.PERMISSIONS -> Permissions(s, a)
                    Step.FIND -> Find(s, a)
                    Step.FTU -> FirstTimeUse(s, a)
                    Step.BACKGROUND -> Background(s, a)
                    Step.FIRST_READ -> FirstRead(s, a)
                    Step.DONE -> {}
                }
            }
        }
        Note("Uses the Polar BLE SDK, © Polar Electro Oy, under the Polar SDK license.")
    } }
}

private fun summary(step: Step, s: WizardState): String? = when (step) {
    Step.FIND -> s.probeSummary
    Step.BACKGROUND -> if (s.associated) "Reads by itself when the Loop is near" else "Skipped: reads every ${SyncWorker.SYNC_HOURS} hours"
    else -> null
}

@Composable
private fun Intro(s: WizardState, a: WizardActions) {
    if (s.storage) Para("neverhealth reads your Loop directly and keeps the data encrypted in your own storage. Only your laptop can read it.")
    else {
        Para("neverhealth reads your Loop directly and keeps all data on this phone. You need no account and no computer.")
        Para("After the setup, you can turn on an encrypted backup in the Loop tab.")
    }
    Para("The app looks after the Loop by itself. It reads the Loop, sets its clock, and sets it up again after a reset. You do not need Polar Flow.")
    if (s.flowInstalled) FlowWarning(a)
    Warning("Never remove the Loop from the Bluetooth settings of Android. The Loop can then need a factory reset, and a reset deletes the data on the Loop.")
    Para("Put the Loop next to the phone.")
    Primary("Start", a.start)
    if (!s.storage) Secondary("Restore a backup", a.restore)
}

@Composable
private fun Permissions(s: WizardState, a: WizardActions) {
    Para("Android asks for permission a few times. Tap Allow each time.")
    Check("Nearby devices", "to find and read the Loop", s.btPermission)
    Check("Notifications", "while the app reads the Loop, and when the battery of the Loop is low", s.notifyPermission)
    Check("Bluetooth on", null, s.btOn)
    Primary("Allow", a.allow)
    if (s.permissionsAsked && !s.btPermission) {
        Para("No question from Android? In the app settings, tap Permissions, then Nearby devices, then Allow.")
        Secondary("Open app settings", a.openAppSettings)
    }
}

@Composable
private fun Find(s: WizardState, a: WizardActions) {
    val f = s.find
    if (s.deviceId == null) return Choose(s, a)
    if (f.pairedName != null) {
        Check("${f.pairedName} is paired with this phone", null, true)
    } else {
        Check("Loop ${s.deviceId} is not paired yet", "When Android asks to pair with the Loop, tap Pair.", false)
    }
    if (f.busy || f.failure == null) {
        Working()
        Para(f.progress ?: "Looking for your Loop. This can take a minute.")
    }
    f.failure?.let {
        Para(if (f.gaveUp) "It did not work: $it." else "Not yet: $it. The app tries again in a moment.")
        Para("Put the Loop directly next to the phone.")
        if (s.flowInstalled) FlowWarning(a)
        if (f.gaveUp) {
            Primary("Try again", a.retryFind)
            if (!s.storage) {
                Secondary("Choose a different Loop", a.chooseAgain)
                Secondary("Share the app log", a.shareLog)
            }
        }
    }
}

/** No band yet: the user taps their own one, because the Loop of a neighbour can also be near. */
@Composable
private fun Choose(s: WizardState, a: WizardActions) {
    val f = s.find
    if (f.choices.isNotEmpty()) {
        Para("Tap your Loop. The last 8 characters are its device ID.")
        for (b in f.choices) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Dk.track)
                    .clickable(role = Role.Button) { a.choose(b) }.padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Text(b.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink)
                if (b.paired) Text("Paired with this phone", fontSize = 12.sp, color = Dk.ink2)
                else if (!b.isLoop) Text("Not a Loop", fontSize = 12.sp, color = Dk.ink2)
            }
        }
    }
    if (f.gaveUp) {
        if (f.choices.isEmpty()) Para("The app did not find a Loop. Charge the Loop for some minutes, and put it directly next to the phone.")
        f.failure?.let { Para("The search stopped: $it.") }
        if (s.flowInstalled) FlowWarning(a)
        Primary("Search again", a.retryFind)
        Secondary("Share the app log", a.shareLog)
    } else {
        Working()
        Para(if (f.choices.isEmpty()) "Looking for your Loop. Put it next to the phone." else "Still looking for other devices.")
    }
}

@Composable
private fun FirstTimeUse(s: WizardState, a: WizardActions) {
    Para("The Loop has no setup, for example after a factory reset. The app writes your body data and the clock to the Loop.")
    val ftu = s.ftu
    if (ftu == null) {
        Para("First, give your body values. Then the app sets up the Loop by itself.")
        Primary("About you", a.aboutYou)
        return
    }
    fun mark(name: String) = if (name in s.estimated) " (estimated)" else ""
    Text(
        "${if (ftu.sex == "MALE") "Male" else "Female"} · born ${ftu.birthDate} · ${ftu.heightCm.toInt()} cm · ${ftu.weightKg} kg\n" +
            "Max heart rate ${ftu.maxHr}${mark("maxHr")} · resting ${ftu.restingHr}${mark("restingHr")} · VO2max ${ftu.vo2Max}${mark("vo2Max")} · sleep goal ${hm(ftu.sleepGoalMinutes * 60L)}",
        fontSize = 13.sp, lineHeight = 19.sp, color = Dk.label,
    )
    if (s.ftuBusy) {
        Working()
        Para("Writing to the Loop…")
    }
    s.ftuFailure?.let {
        Warning("It did not work: $it.")
        Primary("Try again", a.retryFtu)
    }
}

@Composable
private fun Background(s: WizardState, a: WizardActions) {
    Para("Last permission. Then the app reads the Loop by itself when the Loop is near. Android shows your Loop: tap Allow.")
    Primary("Allow", a.associate)
    s.associationMessage?.let {
        Para("$it Without this permission, the app reads the Loop every ${SyncWorker.SYNC_HOURS} hours.")
        Secondary("Continue without", a.skipBackground)
    }
}

@Composable
private fun FirstRead(s: WizardState, a: WizardActions) {
    Para("The app now reads what the Loop still has of the last 30 days. This takes a few minutes. You can close the app.")
    if (s.noBody) {
        Para("Load and Energy need your body values. You can give them now, or later in the Loop tab.")
        Secondary("About you", a.aboutYou)
    }
    if (s.reading || s.readFailure == null) {
        Working()
        Para(s.readProgress ?: "Reading…")
    } else {
        Para("Not yet: ${s.readFailure}. The app tries again in a moment.")
        if (s.flowInstalled) FlowWarning(a)
    }
}

@Composable
private fun FlowWarning(a: WizardActions) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Dk.track).padding(12.dp)) {
        Text("Polar Flow is on this phone", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Dk.amber)
        Text("Flow can hold the connection to the Loop, and it deletes the data on the Loop after it reads it. " +
            "Uninstall Flow to let this app look after the Loop.",
            fontSize = 13.sp, lineHeight = 18.sp, color = Dk.ink2, modifier = Modifier.padding(top = 4.dp))
        Secondary("Open Polar Flow in the settings", a.openFlow)
    }
}

// ── Building blocks ─────────────────────────────────────────────────────────

/** True in the screen images: an animation that never ends keeps the image test waiting. */
val LocalStill = staticCompositionLocalOf { false }

@Composable
private fun Working() =
    if (LocalStill.current) LinearProgressIndicator(progress = { 0.4f }, modifier = Modifier.fillMaxWidth(), color = Dk.ready, trackColor = Dk.track, drawStopIndicator = {})
    else LinearProgressIndicator(Modifier.fillMaxWidth(), color = Dk.ready, trackColor = Dk.track)

@Composable
private fun StepCard(number: Int, title: String, done: Boolean, active: Boolean, summary: String?, content: @Composable ColumnScope.() -> Unit) {
    // The circle grows with the number in it.
    val circle = with(LocalDensity.current) { maxOf(28.dp, 14.sp.toDp() * 1.5f) }
    Column(
        Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(if (active) Dk.card else Dk.bg).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(circle).clip(CircleShape).background(when {
                    done -> Dk.ready
                    active -> Dk.ink
                    else -> Dk.track
                }),
                contentAlignment = Alignment.Center,
            ) {
                Text(if (done) "✓" else "$number", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (done || active) Dk.bg else Dk.ink2)
            }
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = if (done || active) Dk.ink else Dk.ink2)
        }
        if (active) content()
        else if (done && summary != null) Text(summary, fontSize = 12.sp, color = Dk.ink2, modifier = Modifier.padding(start = circle + 12.dp))
    }
}

@Composable
private fun Check(title: String, detail: String?, ok: Boolean) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (ok) "✓" else "•", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = if (ok) Dk.ready else Dk.ink2)
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, color = Dk.ink)
            detail?.let { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Dk.ink2) }
        }
    }
}

@Composable
private fun Para(text: String) = Text(text, fontSize = 14.sp, lineHeight = 20.sp, color = Dk.label)

@Composable
private fun Warning(text: String) = Text(text, fontSize = 13.sp, lineHeight = 19.sp, color = Dk.amber)

@Composable
private fun Primary(text: String, onClick: () -> Unit) =
    Button(onClick = onClick, colors = ButtonDefaults.buttonColors(containerColor = Dk.ink, contentColor = Dk.bg)) {
        Text(text, fontWeight = FontWeight.Bold)
    }

@Composable
private fun Secondary(text: String, onClick: () -> Unit) =
    TextButton(onClick = onClick) { Text(text, color = Dk.ink, fontWeight = FontWeight.SemiBold) }
