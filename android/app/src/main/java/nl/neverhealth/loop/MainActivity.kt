package nl.neverhealth.loop

import android.Manifest
import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanFilter
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkManager
import com.polar.sdk.api.PolarCompanionDeviceApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Logs.init(this)
        // A crash ends up in the app log, which goes to the bucket with the next run.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(SdkCrash.handler(previous, Logs::app))
        // The changes of "About you" and the notes that did not get to the outbox.
        Thread {
            runCatching { BodyStore.queueAtStart(this) }
            runCatching { NoteStore.queueAtStart(this) }
            runCatching { BackupWorker.schedule(this) }
        }.start()
        Loop.init(this)
        // A training that Android stopped: save what its journal holds.
        Thread { TrainingState.recover(this) }.start()
        // Background sync only once the wizard is done; before that it would race the wizard's steps.
        try {
            if (Config.load(this) != null && Setup(this).finished) SyncWorker.schedule(this)
            else WorkManager.getInstance(this).cancelUniqueWork("periodic")
        } catch (e: NotRead) { // not "no settings": the planned sync stays as it is
            Logs.app("Start: ${e.message}, de geplande sync blijft staan")
        }
    }
}

private val NL = Locale("nl")
private val SHORT = DateTimeFormatter.ofPattern("d MMM HH:mm", NL)

private fun local(instant: String?): String =
    instant?.let { runCatching { Instant.parse(it).atZone(ZoneId.systemDefault()).format(SHORT) }.getOrNull() } ?: "nog nooit"

/** "14:05" today, else "10 Nov 14:05": for the screens in English. */
private fun updatedEn(instant: String): String = runCatching {
    val t = Instant.parse(instant).atZone(ZoneId.systemDefault())
    if (t.toLocalDate() == LocalDate.now()) t.format(DateTimeFormatter.ofPattern("HH:mm"))
    else t.format(DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.UK))
}.getOrDefault(instant)

/** After this long without a good read, the screen says so. Shorter gaps are normal (band out of range). */
private const val STALE_MIN = 6 * 60L

private fun olderThan(instant: String?, minutes: Long): Boolean =
    instant == null || runCatching { Duration.between(Instant.parse(instant), Instant.now()).toMinutes() >= minutes }.getOrDefault(true)

/**
 * One screen: the wizard until the band is read once, then a quiet overview. Everything that can run by
 * itself does (connection test, first read, retries, logs); a button only where Android needs the user.
 */
class MainActivity : ComponentActivity() {
    private var permissionsAsked by mutableStateOf(false)
    private var associationMessage by mutableStateOf<String?>(null)
    /** Counts each time the app comes to the front, so a return to the app also starts a sync. */
    private var resumes by mutableIntStateOf(0)
    /** Counts each change of "About you": the screens then load the configuration again. */
    private var bodyChanges by mutableIntStateOf(0)

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsAsked = true
        // One tap does it all: after the permissions, switch Bluetooth on if it is off.
        if (Setup(this).bluetoothPermission()) enableBluetoothIfOff()
    }
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
    /** A ride without location still records the heart rate; the live screen then says that the speed is missing. */
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        TrainingService.start(this, Sport.RIDE, Status(this).trainingPlacement)
    }
    private val association = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode != Activity.RESULT_OK) associationMessage = "Not allowed."
    }

    /** The document that the user chose for the backup, and true for a new one. The password comes next ([Backup]). */
    private var backupFile by mutableStateOf<Pair<Uri, Boolean>?>(null)
    private var backupNotice by mutableStateOf<String?>(null)
    private val newBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) lifecycleScope.launch {
            // The user can also tap a file that is there. It can be the backup of an earlier phone.
            val taken = withContext(Dispatchers.IO) { runCatching { Backups.taken(this@MainActivity, uri) } }
            if (taken.getOrDefault(true)) backupNotice = if (taken.isSuccess) "This file has content. The app never writes over it. Choose a place again and keep the new name."
                else "The app cannot use this place. Choose a different one."
            else backupFile = uri to true
        }
    }
    private val oldBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) backupFile = uri to false }

    override fun onResume() {
        super.onResume()
        resumes++
    }

    // The live heart rate and skin temperature only while the app is in front (docs/phone-app.md, "Live data").
    override fun onStart() {
        super.onStart()
        val setup = Setup(this)
        if (setup.finished && setup.bluetoothPermission() && setup.bluetoothOn()) LiveBand.start(this)
    }

    override fun onStop() {
        LiveBand.stop()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        followPhone(resources.configuration)
        setContent {
            NhTheme {
                Surface(Modifier.fillMaxSize(), color = Dk.bg) {
                    Box(Modifier.safeDrawingPadding()) { Root() }
                }
            }
        }
    }

    /**
     * The user changes the dark or light setting while the app is open. The manifest has `configChanges="uiMode"`: Android
     * does not start the activity again. Thus all state stays, and the live connection to the Loop too.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        followPhone(newConfig)
    }

    /** Take the dark or light setting of the phone for the screens, the system bars and the window behind the screens. */
    private fun followPhone(config: Configuration) {
        val dark = config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        Dk.now = if (dark) DarkPalette else LightPalette
        // Android 15+ draws every app edge to edge. The icons of the bars are light on the dark screens and dark on the light ones.
        val clear = android.graphics.Color.TRANSPARENT
        val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        window.setBackgroundDrawable(ColorDrawable(Dk.bg.toArgb()))
    }

    // ── Actions ─────────────────────────────────────────────────────────────

    /** Ask for what is missing: permissions first, then Bluetooth on (see the permission callback). */
    private fun fixBluetooth() {
        val setup = Setup(this)
        val stoppedAsking = permissionsAsked && !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)
        when {
            !setup.bluetoothPermission() && stoppedAsking -> openAppSettings() // the switch is in the app settings now
            !setup.bluetoothPermission() || (!setup.notificationPermission() && !permissionsAsked) -> permissions.launch(
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS),
            )
            else -> enableBluetoothIfOff()
        }
    }

    /** One tap starts the training. Only a ride needs a question from Android, the first time: location. */
    private fun startTraining(sport: Sport) {
        if (TrainingState.running.value) return
        if (sport.gps && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else {
            TrainingService.start(this, sport, Status(this).trainingPlacement)
        }
    }

    /** Store a change of "About you" and send it to the bucket. The screens calculate the scores of today again. */
    private fun saveBody(cfg: Config, change: BodySetting): Boolean {
        val status = Status(this)
        return runCatching {
            BodyStore.of(this).save(cfg, change) { SharedOutbox.get(this, cfg) }
            bodyChanges++
            SyncWorker.sendLogs(this)
        }.onFailure { status.log("Lichaamsgegevens opslaan mislukt: ${it.javaClass.simpleName}") }.isSuccess
    }

    /** The screen "About you" with its state: the typed values stay when Android recreates the activity. */
    @Composable
    private fun AboutYou(cfg: Config, close: () -> Unit) {
        val today = LocalDate.now()
        val peak by produceState<Int?>(null, cfg) {
            value = withContext(Dispatchers.IO) { runCatching { SharedScores.get(this@MainActivity).all().values.mapNotNull { it.peakHr }.maxOrNull() }.getOrNull() }
                ?.takeIf { it > 0 }?.roundToInt()
        }
        val now = remember(cfg, peak, today) { cfg.bodyNow(today, peak) }
        var form by rememberSaveable(stateSaver = listSaver<BodyForm, String>({ it.toList() }, { BodyForm.of(it) })) { mutableStateOf(BodyForm.of(now)) }
        var failed by remember { mutableStateOf(false) }
        BackHandler { close() }
        BodyScreen(now, form, today, failed, onForm = { form = it; failed = false }, onBack = close, onSave = {
            val c = form.check(now, today)
            when {
                c.errors.isNotEmpty() -> form = form.copy(tried = true)
                c.change == null -> {
                    val done = !now.unseen || runCatching { BodyStore.of(this).seen(); bodyChanges++ }.isSuccess
                    if (done) close() else failed = true
                }
                saveBody(cfg, c.change) -> close()
                else -> failed = true
            }
        })
    }

    /** The present state of the backup, for the screens. */
    @Composable
    private fun backupView(tick: Int): BackupView {
        val saving by Backups.saving.collectAsState()
        val state = remember { BackupState(this) }
        return remember(tick, saving) {
            if (state.uri == null) return@remember BackupView()
            // One failure says nothing: the app tries again by itself. Without any good backup, the user must know.
            val late = state.last == null || olderThan("${state.last}", Backup.LATE_HOURS * 60)
            val problem = when {
                saving != null -> null
                state.gone -> "The app can no longer use this file. Choose a new place."
                state.failure != null && late -> state.failure + " The app tries again by itself."
                state.last != null && late -> "The last backup is more than ${Backup.LATE_HOURS / 24} days old."
                else -> null
            }
            BackupView(state.name, state.last?.let { updatedEn("$it") }, state.size, Backups.onPhone(state.uri), saving, problem, state.gone)
        }
    }

    /** The screen "Backup" with its state. The typed password goes away when Android recreates the activity. */
    @Composable
    private fun BackupPage(tick: Int, setup: Boolean = false, close: () -> Unit) {
        val import by Backups.importing.collectAsState()
        val scope = rememberCoroutineScope()
        var form by remember { mutableStateOf(PasswordForm()) }
        var busy by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf<String?>(null) }
        /** The file that comes in now: after a wrong password, the app asks again for the same one. */
        var tried by remember { mutableStateOf<Uri?>(null) }
        val chosen = backupFile
        LaunchedEffect(import) {
            val f = import as? ImportView.Failed ?: return@LaunchedEffect
            val file = tried
            if (f.password && file != null) {
                failed = f.why
                backupFile = file to false
                Backups.importing.value = ImportView.None
            }
        }
        val back = {
            if (chosen == null) {
                if (import !is ImportView.Running) Backups.importing.value = ImportView.None
                backupNotice = null
                close()
            } else if (!busy) {
                if (chosen.second) scope.launch(Dispatchers.IO) { Backups.discard(this@MainActivity, chosen.first) }
                backupFile = null
                form = PasswordForm()
                failed = null
            }
        }
        BackHandler { back() }
        val ask = chosen?.let { (uri, new) ->
            PasswordAsk(new, remember(uri) { Backups.nameOf(this, uri) } ?: "The chosen file", onPhone = new && Backups.onPhone(uri), failed = failed, busy = busy)
        }
        BackupScreen(backupView(tick), import, ask, form, setup = setup, notice = backupNotice, a = BackupActions(
            choosePlace = { backupNotice = null; pick { newBackup.launch("neverhealth-${LocalDate.now()}.nhb") } },
            chooseFile = { backupNotice = null; Backups.importing.value = ImportView.None; pick { oldBackup.launch(arrayOf("*/*")) } },
            form = { form = it; failed = null },
            confirm = {
                val (uri, new) = chosen!!
                if (!new) {
                    if (form.password.isNotEmpty()) {
                        tried = uri
                        backupFile = null
                        Backups.load(this, uri, form.password)
                        form = PasswordForm()
                    }
                } else if (form.errors() != (null to null)) form = form.copy(tried = true)
                else scope.launch {
                    busy = true
                    runCatching { Backups.start(this@MainActivity, uri, form.password) }
                        .onSuccess { backupFile = null; form = PasswordForm() }
                        .onFailure {
                            failed = "The app cannot use this place. Go back and choose a different one."
                            Status(this@MainActivity).log("Back-up instellen mislukt: ${it.javaClass.simpleName} ${it.message}")
                        }
                    busy = false
                }
            },
            again = { BackupWorker.runNow(this) },
            back = back,
        ))
    }

    /** Open the file screen of Android. A phone without one gives an error. */
    private fun pick(open: () -> Unit) {
        runCatching(open).onFailure { backupNotice = "This phone cannot open the file screen of Android." }
    }

    /** Store the note of a period and send it to the bucket. */
    private fun saveNote(cfg: Config, d: NoteDraft): Boolean {
        val status = Status(this)
        val store = NoteStore.of(this)
        return runCatching { store.save(d.from, d.to, d.text, d.tags.toList()) }
            .onSuccess {
                // The note is safe now. When only this fails, the next start of the app queues it.
                runCatching {
                    store.queue(SharedOutbox.get(this, cfg))
                    SyncWorker.sendLogs(this)
                }.onFailure { status.log("Notitie nog niet klaar voor de upload: ${it.javaClass.simpleName}") }
            }
            .onFailure { status.log("Notitie opslaan mislukt: ${it.javaClass.simpleName}") }.isSuccess
    }

    /** The screen "Unusual periods" with its state: the typed note stays when Android recreates the activity. */
    @Composable
    private fun UnusualPeriods(cfg: Config, state: PeriodsState?, onSaved: () -> Unit, close: () -> Unit) {
        var draft by rememberSaveable(stateSaver = listSaver<NoteDraft?, String>({ it?.toList().orEmpty() }, { NoteDraft.of(it) })) { mutableStateOf(null) }
        var failed by remember { mutableStateOf(false) }
        BackHandler { if (draft != null) draft = null else close() }
        PeriodsScreen(state, draft, failed, onDraft = { draft = it; failed = false }, onBack = close, onSave = {
            failed = !saveNote(cfg, it)
            if (!failed) { draft = null; onSaved() }
        })
    }

    private fun enableBluetoothIfOff() {
        if (!Setup(this).bluetoothOn()) enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
    }

    private fun openAppSettings(pkg: String = packageName) =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))

    /** Companion association for exactly this band (by address when known), then presence and battery. */
    private fun associate(setup: Setup, status: Status) {
        associationMessage = null
        val mac = setup.address
        val request = if (mac != null) {
            AssociationRequest.Builder()
                .addDeviceFilter(
                    BluetoothLeDeviceFilter.Builder()
                        .setScanFilter(ScanFilter.Builder().setDeviceAddress(mac.uppercase()).build())
                        .build(),
                )
                .setSingleDevice(true)
                .build()
        } else {
            Loop.api.createAssociationRequest("Polar")
        }
        val callback = object : PolarCompanionDeviceApi.PolarCompanionDeviceCallback {
            override fun onAssociationSucceeded(macAddress: String) {
                setup.address = macAddress
                status.log("Gekoppeld als begeleidend apparaat ($macAddress)")
                runCatching { Loop.api.startObservingDevicePresence(macAddress, this) }
                    .onFailure { status.log("Aanwezigheid volgen mislukt: ${it.message}") }
                // Usually the association lifts the battery limit; if not, ask right away.
                runOnUiThread {
                    if (!setup.batteryUnrestricted()) {
                        @Suppress("BatteryLife") // private app; the band sync must survive Doze
                        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    }
                }
            }

            override fun onError(message: String?) {
                associationMessage = "It did not work: ${message ?: "unknown error"}."
                status.log("Koppelen als begeleidend apparaat mislukt: $message")
                SyncWorker.sendLogs(this@MainActivity)
            }
        }
        runCatching {
            Loop.api.associate(request, onIntentSender = { association.launch(IntentSenderRequest.Builder(it).build()) }, callback = callback)
        }.onFailure { associationMessage = "It did not work: ${it.message}." }
    }

    // ── Screens ─────────────────────────────────────────────────────────────

    @Composable
    private fun Root() {
        var tries by remember { mutableIntStateOf(0) }
        val held = remember { arrayOfNulls<Config>(1) }
        // Too little memory or a disk error is not "no settings": the last configuration stays, and the app tries again.
        val notRead = remember(bodyChanges, tries) {
            try { held[0] = Config.load(this); false } catch (e: NotRead) { true }
        }
        if (notRead) LaunchedEffect(bodyChanges, tries) { delay(5_000); tries++ }
        val cfg = held[0]
        if (cfg == null && notRead) {
            Column(Modifier.padding(24.dp)) {
                Text("neverhealth", style = MaterialTheme.typography.headlineMedium, color = Dk.ink)
                Text("The app cannot read its settings at this moment. It tries again by itself.", color = Dk.label)
            }
            return
        }
        val setup = remember { Setup(this) }
        val status = remember { Status(this) }
        var tick by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) {
            while (true) {
                delay(1000)
                tick++
            }
        }
        val finished = remember(tick) { setup.finished }
        if (finished && cfg != null) {
            HomeScreen(cfg, setup, status, tick)
            return
        }
        Wizard(cfg, setup, status, tick)
    }

    /** Let the user send the app log with an app of their choice ([LogShare]). */
    private fun shareLog(deviceId: String?) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Logs.share(BuildConfig.VERSION_NAME, deviceId))
        startActivity(Intent.createChooser(send, "Share the app log"))
    }

    /** Store the band that the user chose. The screens load the configuration again. */
    private fun chooseBand(band: FoundBand, status: Status) {
        runCatching { Config.choose(this, band.id) }
            .onSuccess { status.log("Loop gekozen op de telefoon${if (band.paired) " (al gekoppeld)" else ""}"); bodyChanges++ }
            .onFailure { status.log("Loop kiezen mislukt: ${it.javaClass.simpleName} ${it.message}") }
    }

    /** The setup wizard: the steps run here, the screen is [SetupScreen]. [cfg] null: the user did not choose a band yet. */
    @Composable
    private fun Wizard(cfg: Config?, setup: Setup, status: Status, tick: Int) {
        val state = remember(tick, cfg) { setup.state(status).let { if (cfg == null) it.copy(probeOk = false) else it } }
        val steps = visibleSteps(state).filter { it != Step.DONE }
        val current = currentStep(state)
        val flow = remember(tick / 5) { setup.flowInstalled() }
        val paired = remember(tick) { cfg?.let { setup.pairedLoop(it.deviceId) } }
        // Without a band there is nothing to follow, and the first steps do not need the Polar SDK.
        val progress = if (cfg == null) null else Loop.progress.collectAsState().value
        val running by SyncWorker.running.collectAsState()
        val scope = rememberCoroutineScope()
        // The first read is the last step: once it is done, the wizard closes by itself.
        var about by rememberSaveable { mutableStateOf(false) }
        // Not while the user types their body values: the wizard would take the screen away.
        LaunchedEffect(current, about) {
            if (current == Step.DONE && !about) {
                setup.finished = true
                SyncWorker.schedule(this@MainActivity)
            }
        }

        // Find: test by itself, and keep trying for a few minutes. A Loop that is not paired yet gets paired by
        // Android on the first connection: Android asks the user, the wizard says to tap Pair.
        var findBusy by remember { mutableStateOf(false) }
        var findFailure by remember { mutableStateOf<String?>(null) }
        var attempts by remember { mutableIntStateOf(0) }
        var round by remember { mutableIntStateOf(0) }
        // No band yet: show the Polar devices. The only Loop in the pairings of this phone needs no question.
        var near by remember { mutableStateOf(emptyList<FoundBand>()) }
        var searched by remember { mutableStateOf(false) }
        var ask by rememberSaveable { mutableStateOf(false) }
        val known = remember(tick, cfg) { if (cfg == null) setup.pairedBands() else emptyList() }
        if (current == Step.FIND && cfg == null) LaunchedEffect(round) {
            searched = false
            findFailure = null
            val sure = FoundBand.certain(setup.pairedBands())
            if (sure != null && !ask) {
                chooseBand(sure, status)
                return@LaunchedEffect
            }
            try {
                withTimeoutOrNull(SEARCH_MS) { Loop.search { b -> if (near.none { it.id == b.id }) near = near + b } }
            } catch (e: Exception) {
                rethrowIfStopped(e)
                findFailure = readable(e)
                status.log("Zoeken naar de Loop mislukt: ${e.javaClass.simpleName} ${e.message}")
            }
            status.log("Zoeken naar de Loop: ${near.size} Polar-apparaten in de buurt")
            searched = true
        }
        if (current == Step.FIND && cfg != null) LaunchedEffect(cfg.deviceId, round) {
            attempts = 0
            repeat(MAX_PROBES) {
                findBusy = true
                attempts++
                runCatching { Loop.probe(cfg.deviceId) }
                    .onSuccess { p ->
                        setup.address = p.address ?: paired?.address
                        setup.ftuNeeded = p.ftuDone == false
                        setup.probeSummary = describe(p)
                        setup.probeOk = true
                        status.log("Verbindingstest ok: ${describe(p)}" + if (setup.pairedLoop(cfg.deviceId) == null) " (nog niet gekoppeld)" else "")
                    }
                    .onFailure {
                        findFailure = readable(it)
                        status.log("Verbindingstest $attempts mislukt: ${it.javaClass.simpleName} ${it.message}")
                    }
                findBusy = false
                SyncWorker.sendLogs(this@MainActivity) // the laptop sees how it went
                if (setup.probeOk) return@LaunchedEffect
                delay(15_000)
            }
        }

        // Set up: a band without setup gets the body data and the clock, without a question; the data comes from
        // the laptop (phone-setup), and a band without setup has nothing to overwrite.
        var ftuBusy by remember { mutableStateOf(false) }
        var ftuFailure by remember { mutableStateOf<String?>(null) }
        var ftuRound by remember { mutableIntStateOf(0) }
        val ftu = remember(cfg) { cfg?.ftuOn(LocalDate.now()) }
        if (current == Step.FTU && cfg != null && ftu != null) LaunchedEffect(ftuRound) {
            ftuBusy = true
            ftuFailure = null
            runCatching {
                Loop.firstTimeUse(cfg.deviceId, ftu)
                CleanupState.get(this@MainActivity).reset(AutoIndex.get(this@MainActivity, cfg.deviceId)) // a band without setup had a factory reset
            }
                .onSuccess {
                    setup.ftuNeeded = false
                    status.log("Eerste ingebruikname klaar")
                }
                .onFailure {
                    ftuFailure = readable(it)
                    status.log("Eerste ingebruikname mislukt: ${it.javaClass.simpleName} ${it.message}")
                    SyncWorker.sendLogs(this@MainActivity)
                }
            ftuBusy = false
        }

        // First read: start by itself, and start again after a failed try (the worker's own retries are few).
        if (current == Step.FIRST_READ) LaunchedEffect(Unit) {
            while (true) {
                if (!SyncWorker.running.value) SyncWorker.runNow(this@MainActivity)
                delay(60_000)
            }
        }

        if (about && cfg != null) {
            AboutYou(cfg) { about = false }
            return
        }
        var restore by rememberSaveable { mutableStateOf(false) }
        if (restore) {
            BackupPage(tick, setup = true) { restore = false; bodyChanges++ }
            return
        }
        SetupScreen(
            WizardState(
                deviceId = cfg?.deviceId,
                steps = steps,
                current = current,
                flowInstalled = flow,
                btPermission = state.bluetoothPermission,
                notifyPermission = remember(tick) { setup.notificationPermission() },
                btOn = state.bluetoothOn,
                permissionsAsked = permissionsAsked,
                find = if (cfg == null) FindView(null, !searched, null, findFailure, gaveUp = searched, choices = FoundBand.list(known, near))
                else FindView(paired?.name, findBusy, progress, findFailure, gaveUp = attempts >= MAX_PROBES && !findBusy),
                probeSummary = setup.probeSummary,
                ftu = ftu,
                ftuBusy = ftuBusy,
                ftuFailure = ftuFailure,
                associated = state.associated,
                associationMessage = associationMessage,
                reading = running,
                readProgress = progress,
                readFailure = remember(tick) { status.lastFailure?.let(::readableFailure) },
                estimated = remember(cfg) { cfg?.scoreBody()?.estimatedOn(LocalDate.now()).orEmpty() },
                storage = cfg?.hasStorage == true,
                noBody = remember(cfg) { cfg?.bodyNow(LocalDate.now())?.first == true },
            ),
            WizardActions(
                start = { setup.introSeen = true },
                allow = { fixBluetooth() },
                openAppSettings = { openAppSettings() },
                openFlow = { openAppSettings(Setup.FLOW_PACKAGE) },
                retryFind = { findFailure = null; round++ },
                retryFtu = { ftuRound++ },
                associate = { associate(setup, status) },
                skipBackground = { setup.backgroundSkipped = true },
                aboutYou = { about = true },
                choose = { chooseBand(it, status) },
                chooseAgain = {
                    Config.forgetChoice(this)
                    setup.address = null
                    ask = true
                    findFailure = null
                    bodyChanges++
                    round++
                },
                shareLog = { shareLog(cfg?.deviceId) },
                restore = { restore = true },
            ),
        )
    }

    private fun describe(p: Probe): String = listOfNotNull(
        p.battery?.let { "battery $it%" },
        p.bandTime?.let { "Loop clock ${it.format(DateTimeFormatter.ofPattern("HH:mm"))}" },
        if (p.freeBytes != null && p.totalBytes != null) {
            String.format(Locale.UK, "%.1f of %.1f MB free", p.freeBytes / 1e6, p.totalBytes / 1e6)
        } else null,
    ).joinToString(" · ").ifEmpty { "connected" }

    /** A failure in words for the screen. */
    private fun readable(e: Throwable): String = when (e) {
        is LoopUnreachable -> "the Loop did not answer within a minute"
        is LoopLost -> "the connection to the Loop dropped"
        is LoopUnpaired -> "the Loop removed the pairing with this phone. If Android asks to pair with the Loop, tap Pair"
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }

    /** Last night and today from the phone's own copy; the sync runs by itself and shows only in the top bar. */
    @Composable
    private fun HomeScreen(cfg: Config, setup: Setup, status: Status, tick: Int) {
        // During a training, only the live screen. Back puts the app in the background; the training goes on.
        val live by TrainingState.live.collectAsState()
        live?.let { v ->
            BackHandler { moveTaskToBack(true) }
            TrainingLiveScreen(v) { TrainingService.stop(this@MainActivity) }
            return
        }
        val training by TrainingState.running.collectAsState()
        val running by SyncWorker.running.collectAsState()
        val progress by Loop.progress.collectAsState()
        val blocked = remember(tick) { !setup.bluetoothPermission() || !setup.bluetoothOn() }
        val associated = remember(tick) { setup.associated() }
        val flow = remember(tick / 60) { setup.flowInstalled() }
        val body = remember(cfg) { cfg.scoreBody() }
        val last = remember(tick) { status.lastLoopSync }
        val failure = remember(tick) { status.lastFailure }
        // A backup that came in: load the days, the rows and the body values again.
        val imports by Backups.imports.collectAsState()
        LaunchedEffect(imports) { if (imports > 0) bodyChanges++ }
        val now = remember(tick / 60) { LocalDateTime.now() }
        val nightRead = remember(tick) { status.nightReadAt?.takeIf { it.toLocalDate() == LocalDate.now() } }
        // Opening the app is the sync button: at the start and at each return to the app.
        LaunchedEffect(blocked, resumes) {
            if (!blocked) LiveBand.start(this@MainActivity)
            if (!blocked && !SyncWorker.running.value && olderThan(status.lastLoopSync, 15)) SyncWorker.runNow(this@MainActivity)
        }
        val liveRaw by LiveBand.raw.collectAsState()
        val liveNow = remember(liveRaw, tick) { LiveNow.of(liveRaw, SystemClock.elapsedRealtime()) }
        // Read again after each sync and at midnight; the old picture stays until the new one is ready.
        val week by produceState<List<DayView>?>(null, last, running, now.toLocalDate(), body, imports) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val local = SharedLocal.get(this@MainActivity)
                    val scores = SharedScores.get(this@MainActivity)
                    // The first start after an update: the score rows come before the first sync. After a new
                    // method version, the rows of the local copy are calculated again.
                    // An error here does not take the days off the screen: they show with the rows that are there.
                    runCatching {
                        if (ScoreRows.due(scores, body)) {
                            ScoreRows.update(local, scores, SharedOutbox.get(this@MainActivity, cfg), body, now.toLocalDate())
                        }
                    }.onFailure { status.log("Scores bijwerken mislukt: ${it.javaClass.simpleName} ${it.message}") }
                    TodayData.load(local, scores, now.toLocalDate(), body)
                }.onFailure { status.log("Scherm laden mislukt: ${it.javaClass.simpleName} ${it.message}") }
                    .getOrDefault(emptyList())
            }
        }
        val sync = when {
            blocked -> SyncLine("needs help", blocked = true)
            running -> SyncLine("syncing", running = true)
            last == null -> SyncLine("not read yet")
            failure != null && olderThan(last, STALE_MIN) -> SyncLine(updatedEn(last), stale = true)
            else -> SyncLine(updatedEn(last))
        }
        val footer = listOfNotNull(
            failure?.takeIf { !running && olderThan(last, STALE_MIN) }
                ?.let { "The last read did not work: ${readableFailure(it)}. The app tries again by itself." },
            "Loop ${cfg.deviceId}. The app reads the Loop by itself " +
                (if (associated) "when the Loop is near, and every ${SyncWorker.SYNC_HOURS} hours." else "every ${SyncWorker.SYNC_HOURS} hours."),
            "Uses the Polar BLE SDK, © Polar Electro Oy, under the Polar SDK license.",
        ).joinToString("\n")
        // The chosen day and the open detail screen stay when Android recreates the activity.
        var day by rememberSaveable { mutableStateOf<String?>(null) }
        var open by rememberSaveable { mutableStateOf<String?>(null) }
        var about by rememberSaveable { mutableStateOf(false) }
        var unusual by rememberSaveable { mutableStateOf(false) }
        var backup by rememberSaveable { mutableStateOf(false) }
        // Here and not with the tabs: after a detail screen, the same tab comes back.
        var tab by rememberSaveable { mutableStateOf(Tab.TODAY.name) }
        val current = runCatching { Tab.valueOf(tab) }.getOrDefault(Tab.TODAY)
        var noteChanges by remember { mutableIntStateOf(0) }
        val periods by produceState<PeriodsState?>(null, last, running, listOf(noteChanges, imports), current, now.toLocalDate()) {
            if (current == Tab.TRENDS) withContext(Dispatchers.IO) {
                runCatching { PeriodsState.of(now.toLocalDate(), SharedScores.get(this@MainActivity).all(), NoteStore.of(this@MainActivity).all()) }
                    .onFailure { status.log("Opvallende periodes laden mislukt: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
            }?.let { value = it } // after an error, the periods of before stay
        }
        val score = open?.let { runCatching { Score.valueOf(it) }.getOrNull() }
        if (score != null) {
            val date = day?.let(LocalDate::parse) ?: now.toLocalDate()
            BackHandler { open = null }
            val detail by produceState<Detail?>(null, score, date, last, running, body) {
                value = withContext(Dispatchers.IO) {
                    runCatching { Detail.load(SharedLocal.get(this@MainActivity), SharedScores.get(this@MainActivity), date, body, now.toLocalDate()) }
                        .onFailure { status.log("Details laden mislukt: ${it.javaClass.simpleName} ${it.message}") }
                        .getOrNull()
                }
            }
            // The comparison reads up to 28 earlier days. The screen does not wait for it. [running]: the sync worker
            // sets the time of the read before it writes the score rows, thus read again after its end.
            val usual by produceState<EnergyUsual.Days?>(null, score, date, last, running, body) {
                if (score == Score.ENERGY) value = withContext(Dispatchers.IO) {
                    runCatching { EnergyUsual.load(SharedLocal.get(this@MainActivity), SharedScores.get(this@MainActivity), date, body) }
                        .onFailure { status.log("Vergelijking van Energy mislukt: ${it.javaClass.simpleName} ${it.message}") }
                        .getOrDefault(EnergyUsual.Days(null, emptyList()))
                }
            }
            DetailScreen(score, detail, now, usual = usual) { open = null }
        } else if (about) {
            AboutYou(cfg) { about = false }
        } else if (backup) {
            BackupPage(tick) { backup = false }
        } else if (unusual) {
            UnusualPeriods(cfg, periods, onSaved = { noteChanges++ }) { unusual = false }
        } else {
            BackHandler(enabled = current != Tab.TODAY) { tab = Tab.TODAY.name }
            Column(Modifier.fillMaxSize().background(Dk.bg)) {
                Box(Modifier.weight(1f)) {
                    when (current) {
                        Tab.TODAY -> TodayScreen(
                            TodayState(now, sync, week, nightRead, liveNow), onFix = { fixBluetooth() },
                            onOpen = { s, d -> day = d.toString(); open = s.name },
                            day = day?.let(LocalDate::parse), onDay = { day = it.toString() },
                        )
                        Tab.TRENDS -> {
                            val rows by produceState<Map<LocalDate, ScoreRow>?>(null, last, running, imports) {
                                value = withContext(Dispatchers.IO) { runCatching { SharedScores.get(this@MainActivity).all() }.getOrDefault(emptyMap()) }
                            }
                            TrendsScreen(TrendsState(now.toLocalDate(), rows), unusual = periods?.let(::periodsLine), onUnusual = { unusual = true })
                        }
                        Tab.TRAINING -> {
                            val start by produceState<Pair<Zones, PhoneTraining?>?>(null, last, training, body) {
                                value = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val local = SharedLocal.get(this@MainActivity)
                                        val newest = local.keys(PhoneTraining.KIND).lastOrNull()
                                        Zones.of(SharedScores.get(this@MainActivity).all(), body.on(LocalDate.now()), body.highestMax) to
                                            newest?.let { PhoneTraining.parse(local.data(PhoneTraining.KIND, it)) }
                                    }.getOrDefault(Zones.of(emptyMap(), body.on(LocalDate.now())) to null)
                                }
                            }
                            val s = start ?: (Zones.of(emptyMap(), body.on(LocalDate.now())) to null)
                            var placement by remember { mutableStateOf(status.trainingPlacement) }
                            TrainingScreen(
                                TrainingStart(s.first, sync, s.second, saving = training, placement = placement,
                                    // A training that showed a higher heart rate replaces the estimate.
                                    estimated = body.estimatedOn(LocalDate.now()).filter { it != "maxHr" || s.first.max <= (body.on(LocalDate.now()).maxHr ?: 0.0) }.toSet()),
                                onStart = ::startTraining, onFix = { fixBluetooth() },
                                onPlacement = { placement = it; status.trainingPlacement = it },
                            )
                        }
                        Tab.LOOP -> {
                            val live by Loop.battery.collectAsState()
                            val battery = live ?: remember(tick / 10) { status.bandBattery }
                            val storage = remember(last, tick / 10) { status.bandStorage }
                            val firmware = remember(last, tick / 10) { status.bandFirmware }
                            // It looks at each file of the history, thus only after a read.
                            val history by produceState<Stored?>(null, last, running, imports) {
                                value = withContext(Dispatchers.IO) { runCatching { SharedLocal.get(this@MainActivity).stored() }.getOrNull() }
                            }
                            val files by produceState(emptyList<SyncMark>() to 0, last, running, tick / 10) {
                                value = withContext(Dispatchers.IO) {
                                    runCatching {
                                        LoopState.syncs(Logs.day.lines(Logs.APP, now.toLocalDate())) to SharedOutbox.get(this@MainActivity, cfg).pending().size
                                    }.getOrDefault(emptyList<SyncMark>() to 0)
                                }
                            }
                            val cleanup = remember(last, tick / 10) { runCatching { BandCleanup.notice(CleanupState.get(this@MainActivity).data) }.getOrNull() }
                            LoopScreen(LoopState(cfg.deviceId, sync, battery, files.first, history?.days, files.second, storage, flow, footer, cleanup, firmware, history,
                                about = aboutLine(cfg.bodyNow(LocalDate.now())), bucket = cfg.hasStorage, backup = backupView(tick)),
                                onAbout = { about = true }, onShareLog = { shareLog(cfg.deviceId) }, onBackup = { backup = true }) { fixBluetooth() }
                        }
                    }
                }
                BottomBar(current) { tab = it.name }
            }
        }
    }

    private companion object {
        const val MAX_PROBES = 12 // about five minutes of trying
        const val SEARCH_MS = 120_000L
    }
}
