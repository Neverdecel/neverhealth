package nl.neverhealth.loop

import android.content.Context
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApi.PolarBleSdkFeature
import com.polar.sdk.api.PolarBleApi.PolarDeviceDataType
import com.polar.sdk.api.PolarBleApi.PolarStoredDataType
import com.polar.sdk.api.PolarBleApiCallback
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.androidcommunications.api.ble.model.DisInfo
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarExerciseSession
import com.polar.sdk.api.model.PolarHealthThermometerData
import com.polar.sdk.api.model.PolarHrData
import com.polar.sdk.api.model.PolarPpiData
import com.polar.sdk.api.model.PolarTemperatureData
import com.polar.sdk.api.model.PolarUserDeviceSettings
import com.polar.sdk.api.model.PolarFirstTimeUseConfig
import com.polar.sdk.api.model.PolarSensorSetting
import com.polar.sdk.api.model.activity.Polar247HrSamplesData
import com.polar.sdk.api.model.activity.Polar247PPiSamplesData
import com.polar.sdk.api.model.activity.fromPbPPiDataSamples
import fi.polar.remote.representation.protobuf.AutomaticSamples.PbAutomaticSampleSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

/** The Polar SDK instance and the band's connection state. Calls to the band go one at a time. */
object Loop {
    const val SDK = "polar-ble-sdk/9.0.0"
    private val REQUIRED = setOf(PolarBleSdkFeature.FEATURE_POLAR_ACTIVITY_DATA, PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA)
    private val CONTROL = PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL
    private val ONLINE = PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING
    private const val CONNECT_TIMEOUT_MS = 60_000L
    /** The cleanup downloads all 24/7 files three times: approximately 5 s for each file (docs/phone-app.md). */
    private const val CLEANUP_MAX_MS = 600_000L
    // The live data test: optical PPI needs about 25 s before the first value.
    private const val HR_TEST_MS = 30_000L
    private const val PPI_TEST_MS = 45_000L
    private const val TEMP_TEST_MS = 60_000L
    private const val LIVE_TEST_MAX_MS = 240_000L
    /** How long a new connection waits for the end of the disconnect before it (docs/phone-app.md, "Live data"). */
    private const val DISCONNECT_WAIT_MS = 5_000L
    /** The live stream tries again after this time when the band did not answer. */
    private const val AWAY_RETRY_MS = 30_000L

    lateinit var api: PolarBleApi
        private set
    val connected = MutableStateFlow(false)
    val ready = MutableStateFlow<Set<PolarBleSdkFeature>>(emptySet())
    val battery = MutableStateFlow<Int?>(null)
    /** The band's Bluetooth address, learned on the first connection (needed for the companion association). */
    val address = MutableStateFlow<String?>(null)
    /** What the band is busy with right now, for the screen; null when idle. */
    val progress = MutableStateFlow<String?>(null)
    /** The facts of this connection for the cleanup. [battery] can hold the value of an earlier one. */
    private val gate = BandGate()
    private val busy = Mutex()
    /** The reads and trainings that wait for [busy]. The live stream ([live]) gives the band to them. */
    private val waiting = MutableStateFlow(0)

    fun init(ctx: Context) {
        if (::api.isInitialized) return
        api = PolarBleApiDefaultImpl.defaultImplementation(
            ctx.applicationContext,
            setOf(
                // Live heart rate for the training mode. The HR client only listens after startHrStreaming.
                PolarBleSdkFeature.FEATURE_HR,
                // Live streams of the band (Polar measurement service): for now only the live data test of [sync].
                PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING,
                PolarBleSdkFeature.FEATURE_POLAR_ACTIVITY_DATA,
                PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA,
                PolarBleSdkFeature.FEATURE_POLAR_TEMPERATURE_DATA,
                PolarBleSdkFeature.FEATURE_POLAR_TRAINING_DATA,
                PolarBleSdkFeature.FEATURE_POLAR_DEVICE_TIME_SETUP,
                PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL,
                PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER,
                PolarBleSdkFeature.FEATURE_BATTERY_INFO,
                // Not FEATURE_DEVICE_INFO: the app does not use it, and its monitors can stop the app ([SdkCrash]).
                PolarBleSdkFeature.FEATURE_COMPANION_DEVICE_MANAGEMENT,
            ),
        )
        // The SDK's own log (connection, GATT, file transfer): the first place to look when the band won't talk.
        api.setApiLogger { Logs.sdk(it) }
        api.setApiCallback(object : PolarBleApiCallback() {
            override fun deviceConnected(polarDeviceInfo: PolarDeviceInfo) {
                connected.value = true
                address.value = polarDeviceInfo.address
            }

            override fun deviceDisconnected(polarDeviceInfo: PolarDeviceInfo) {
                connected.value = false
                ready.value = emptySet()
            }

            override fun bleSdkFeatureReady(identifier: String, feature: PolarBleSdkFeature) {
                ready.update { it + feature }
            }

            override fun batteryLevelReceived(identifier: String, level: Int) {
                battery.value = level
                gate.battery(level)
            }

            override fun disInformationReceived(identifier: String, disInfo: DisInfo) {}

            override fun htsNotificationReceived(identifier: String, data: PolarHealthThermometerData) {}
        })
    }

    /** Run [block] alone with the band. The live stream sees [waiting] and gives the band free. */
    private suspend fun <T> exclusive(block: suspend () -> T): T {
        waiting.update { it + 1 }
        var counted = true
        try {
            return busy.withLock {
                waiting.update { it - 1 }
                counted = false
                block()
            }
        } finally {
            if (counted) waiting.update { it - 1 }
        }
    }

    /**
     * Connect. A disconnect of the connection before can still run. Then its features still look ready, and
     * a call on them fails (a training can lose more than a minute of heart rate this way). Thus wait for
     * its end first, and forget its features.
     */
    private suspend fun connect(deviceId: String) {
        if (connected.value) withTimeoutOrNull(DISCONNECT_WAIT_MS) { connected.first { !it } }
        if (!connected.value) ready.value = emptySet()
        gate.connecting()
        api.connectToDevice(deviceId)
    }

    /** Disconnect and wait for the end, also when the caller is cancelled. */
    private suspend fun disconnect(deviceId: String) = withContext(NonCancellable) {
        runCatching { api.disconnectFromDevice(deviceId) }
        withTimeoutOrNull(DISCONNECT_WAIT_MS) { connected.first { !it } }
    }

    /** Connect, run [block], always disconnect. */
    private suspend fun <T> session(deviceId: String, block: suspend () -> T): T = exclusive {
        progress.value = "Connecting to the Loop…"
        connect(deviceId)
        try {
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { ready.first { it.containsAll(REQUIRED) } }
                ?: throw if (pairingRemoved(deviceId)) LoopUnpaired() else LoopUnreachable()
            // Device control (sync notifications, setup status) usually follows within a few seconds.
            withTimeoutOrNull(10_000) { ready.first { CONTROL in it } }
            block()
        } finally {
            progress.value = null
            disconnect(deviceId)
        }
    }

    /** The SDK's own check: did the band drop the connection because it removed the pairing with this phone? */
    private fun pairingRemoved(deviceId: String): Boolean =
        runCatching { api.checkIfDeviceDisconnectedDueRemovedPairing(deviceId) }.getOrNull()?.first == true

    /** The Polar devices near the phone, until cancelled. It connects to none of them. */
    suspend fun search(onFound: (FoundBand) -> Unit) = api.searchForDevice().collect { d ->
        (FoundBand.of(d.name) ?: d.deviceId.takeIf { it.isNotBlank() }?.let { FoundBand(it, d.name.ifBlank { "Polar $it" }) })?.let(onFound)
    }

    /** Read-only connection test: changes nothing on the band. */
    suspend fun probe(deviceId: String): Probe = session(deviceId) {
        progress.value = "Connected. Reading the Loop…"
        val control = CONTROL in ready.value
        val disk = if (control) catching { api.getDiskSpace(deviceId) }.getOrNull() else null
        Probe(
            address = address.value,
            battery = withTimeoutOrNull(5_000) { battery.first { it != null } },
            ftuDone = if (control) catching { api.isFtuDone(deviceId) }.getOrNull() else null,
            bandTime = catching { api.getLocalTimeWithZone(deviceId).toLocalDateTime() }.getOrNull(),
            freeBytes = disk?.freeSpace,
            totalBytes = disk?.totalSpace,
        )
    }

    /**
     * First-time setup after a factory reset: physical data and clock. Only for a band whose setup is not
     * done (see [Probe.ftuDone]); on a band that is in use it would overwrite the settings Polar Flow made.
     */
    suspend fun firstTimeUse(deviceId: String, ftu: Ftu) = session(deviceId) {
        check(CONTROL in ready.value) { "Loop biedt geen apparaatbeheer aan; probeer opnieuw" }
        writeFtu(deviceId, ftu)
    }

    private suspend fun writeFtu(deviceId: String, ftu: Ftu) {
        api.doFirstTimeUse(
            deviceId,
            PolarFirstTimeUseConfig(
                gender = PolarFirstTimeUseConfig.Gender.valueOf(ftu.sex),
                birthDate = LocalDate.parse(ftu.birthDate),
                height = ftu.heightCm,
                weight = ftu.weightKg,
                maxHeartRate = ftu.maxHr,
                vo2Max = ftu.vo2Max,
                restingHeartRate = ftu.restingHr,
                trainingBackground = ftu.trainingBackground,
                // The SDK takes the date and time fields as the band's UTC system time and ignores any offset.
                deviceTime = ftuDeviceTime(Instant.now()),
                typicalDay = PolarFirstTimeUseConfig.TypicalDay.valueOf(ftu.typicalDay),
                sleepGoalMinutes = ftu.sleepGoalMinutes,
            ),
        )
        api.setLocalTime(deviceId, LocalDateTime.now())
    }

    /**
     * Fetch [fromDate]..today into the outbox, one record per data type per day, and into [local] for the
     * screens. Only [BandCleaner] deletes data from the band. [fromDate] comes from [ReadPlan.from]. [own]: Polar Flow
     * is not installed, so the app looks after the band: it sets the clock, and it writes [ftu] again when the band
     * lost its setup (a reset). While Polar Flow is installed, Flow does this, and the app only reads. [liveTest]:
     * after the read, run the live data test ([liveTest]) on the same connection. When Android stops the job in the
     * cleanup ([BandCleaner]), the read does not count and the next one gets the same days: their scores still need
     * an update. [onData] runs when all data of the band is in, before the cleanup, which can take minutes.
     */
    suspend fun sync(
        deviceId: String,
        fromDate: LocalDate,
        outbox: Outbox,
        local: LocalStore?,
        own: Boolean,
        ftu: Ftu?,
        log: (String) -> Unit,
        stopExercise: Boolean = false,
        liveTest: Boolean = false,
        restoreLocation: Int? = null,
        openCleanup: () -> CleanupState,
        retries: Retries,
        openIndex: () -> AutoIndex,
        /** The records in the backup of an app without a bucket, for the cleanup. */
        openBackup: () -> BackupProof?,
        onData: (SyncSummary) -> Unit,
    ): SyncSummary {
        val steps = Steps()
        return session(deviceId) {
            steps.done("verbinden")
            val started = LocalDateTime.now()
            // Here, not before the wait for the band: a setup in between can change them.
            val cleanup = openCleanup()
            val index = openIndex()
            val control = CONTROL in ready.value
            // An exercise that this app started and could not stop (connection lost at the end of a training):
            // the band records until someone stops it, and it does not sync while it records.
            val exerciseStopped = if (stopExercise) stopOpenExercise(deviceId, log) else false
            // The wrist again, after a training on the upper arm that could not write it back.
            val locationRestored = restoreLocation != null && setLocation(deviceId, restoreLocation, log)
            // Only a clear "not set up" counts; an unknown answer leaves the band alone.
            val setUp = if (own && control) catching { api.isFtuDone(deviceId) }.getOrNull() else null
            // Only a factory reset removes the setup. An error of the read gives null, not false.
            if (setUp == false && cleanup.reset(index)) log("Opruimen: de Loop is gereset, de controle van het laatste wissen vervalt")
            if (setUp == false && ftu != null) {
                catching { writeFtu(deviceId, ftu) }
                    .onSuccess { log("Loop was niet ingesteld (na een reset?): gegevens en klok opnieuw geschreven") }
                    .onFailure { log("Loop instellen mislukt: ${it.javaClass.simpleName} ${it.message}") }
            } else if (own) {
                catching { api.setLocalTime(deviceId, LocalDateTime.now()) }
                    .onFailure { log("Klok gelijkzetten mislukt: ${it.message}") }
            }
            // Asks the band to write its latest data to files and to transfer faster. Changes no data.
            if (control) {
                val syncing = catching { api.sendInitializationAndStartSyncNotifications(deviceId) }.getOrDefault(false)
                // A dropped connection (out of range, Bluetooth timeout) also ends here; only a band that is
                // still connected and says no is busy.
                if (!connected.value) throw LoopLost()
                check(syncing) { "Loop is bezig (bijvoorbeeld met een training), later opnieuw" }
            } else {
                log("Geen apparaatbeheer: de nieuwste minuten staan misschien nog niet klaar")
            }
            val summary = SyncSummary(exerciseStopped = exerciseStopped, locationRestored = locationRestored)
            // Without Polar Flow nothing deletes old data from the band: the screen shows how full it is.
            if (control) catching { api.getDiskSpace(deviceId) }.getOrNull()?.let {
                summary.freeBytes = it.freeSpace
                summary.totalBytes = it.totalSpace
            }
            steps.done("voorbereiden")
            val open = LiveBand.wanted
            try {
                BandRead(outbox, local, retries, summary, { connected.value }, log)
                    .days(SdkFiles(deviceId), fromDate, started.toLocalDate(), index, steps) { days, kind -> progress.value = "$days · ${LABELS[kind] ?: kind}" }
                log("Tijden (${if (open) "app open" else "achtergrond"}): $steps; ${summary.auto}")
                onData(summary)
                val openExercise = stopExercise && !exerciseStopped
                val bandBusy = { gate.busy(openExercise, waiting.value, TrainingState.running.value, LiveBand.wanted) }
                if (own && control && local != null) {
                    progress.value = "Cleaning the Loop…"
                    val clock = System.nanoTime()
                    withTimeoutOrNull(CLEANUP_MAX_MS) {
                        BandCleaner(
                            SdkAutoFiles(deviceId), local, cleanup, retries::ids, outbox, index, gate::level,
                            bandBusy, { connected.value }, log, openBackup(),
                        ).run(started, summary)
                    } ?: log("Opruimen: duurde te lang, afgebroken")
                    val seconds = (System.nanoTime() - clock) / 1_000_000_000
                    if (seconds > 0) log("Opruimen: $seconds s van deze uitlezing")
                }
                // Not when something waits for the band: the next read gets it.
                if (!bandBusy()) summary.firmware = BandFirmware.read(log) { api.getFile(deviceId, BandFirmware.PATH) }
            } finally {
                if (control) runCatching { api.sendTerminateAndStopSyncNotifications(deviceId) }
            }
            if (liveTest) {
                // The read is complete: a failed or slow test costs no data.
                try {
                    withTimeoutOrNull(LIVE_TEST_MAX_MS) { liveTest(deviceId, log) } ?: log("Live-test: duurde te lang, afgebroken")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Live-test mislukt: ${e.javaClass.simpleName} ${e.message}")
                }
                summary.liveTested = true
            }
            summary
        }
    }

    /**
     * One-time test of the live data of the band (docs/phone-app.md, "Live data"): the wear location, the live
     * streams that the band offers, the heart rate without an exercise, the beat-to-beat intervals and the skin
     * temperature. It only reads and streams; it changes nothing on the band. The answers go to the app log.
     */
    private suspend fun liveTest(deviceId: String, log: (String) -> Unit) {
        progress.value = "Testing the live data of the Loop…"
        catching { api.getUserDeviceSettings(deviceId) }
            .onSuccess { s ->
                val at = s.deviceLocation
                val name = at?.let { runCatching { PolarUserDeviceSettings.from(it)?.name }.getOrNull() ?: "?" }
                log("Live-test: draagplaats ${at?.let { "$name ($it)" } ?: "niet ingesteld"}")
            }
            .onFailure { log("Live-test: draagplaats lezen mislukt: ${it.javaClass.simpleName} ${it.message}") }

        val types = if (withTimeoutOrNull(10_000) { ready.first { ONLINE in it } } == null) {
            log("Live-test: dienst voor live-stromen niet klaar")
            null
        } else {
            catching { api.getAvailableOnlineStreamDataTypes(deviceId) }
                .onFailure { log("Live-test: live-stromen opvragen mislukt: ${it.javaClass.simpleName} ${it.message}") }
                .getOrNull()
        }
        log("Live-test: live-stromen ${types?.joinToString { it.name } ?: "onbekend"}")
        catching { api.getAvailableHRServiceDataTypes(deviceId) }
            .onSuccess { log("Live-test: hartslagdienst ${it.joinToString { t -> t.name }.ifEmpty { "leeg" }}") }
            .onFailure { log("Live-test: hartslagdienst opvragen mislukt: ${it.javaClass.simpleName} ${it.message}") }

        // The heart rate service, without an exercise on the band: the stream that the main screen would use.
        val hr = mutableListOf<PolarHrData.PolarHrSample>()
        val hrError = streamFor(HR_TEST_MS) { api.startHrStreaming(deviceId).collect { hr.addAll(it.samples) } }
        runCatching { api.stopHrStreaming(deviceId) }
        log("Live-test: hartslag zonder training, ${HR_TEST_MS / 1000} s: ${hrSummary(hr)}${hrError?.let { "; fout $it" } ?: ""}")

        if (types?.contains(PolarDeviceDataType.PPI) == true) {
            val ppi = mutableListOf<PolarPpiData.PolarPpiSample>()
            val error = streamFor(PPI_TEST_MS) { api.startPpiStreaming(deviceId).collect { ppi.addAll(it.samples) } }
            val text = if (ppi.isEmpty()) "geen waarden" else "${ppi.size} waarden, ${ppi.minOf { it.ppi }}–${ppi.maxOf { it.ppi }} ms, " +
                "foutschatting gem. ${ppi.map { it.errorEstimate }.average().roundToInt()} ms, blokkade ${ppi.count { it.blockerBit }}, " +
                "huidcontact ${ppi.count { it.skinContactStatus }}/${ppi.size}"
            log("Live-test: slag-tot-slag (PPI), ${PPI_TEST_MS / 1000} s: $text${error?.let { "; fout $it" } ?: ""}")
        }

        for (type in listOf(PolarDeviceDataType.SKIN_TEMPERATURE, PolarDeviceDataType.TEMPERATURE)) {
            if (types?.contains(type) != true) continue
            val samples = mutableListOf<PolarTemperatureData.PolarTemperatureDataSample>()
            val error = try {
                val setting = api.requestStreamSettings(deviceId, type)
                log("Live-test: ${type.name} instellingen ${setting.settings}")
                streamFor(TEMP_TEST_MS) {
                    val stream = if (type == PolarDeviceDataType.SKIN_TEMPERATURE) api.startSkinTemperatureStreaming(deviceId, setting.maxSettings())
                    else api.startTemperatureStreaming(deviceId, setting.maxSettings())
                    stream.collect { samples.addAll(it.samples) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "${e.javaClass.simpleName} ${e.message}"
            }
            val text = if (samples.isEmpty()) "geen waarden" else String.format(
                Locale.UK, "%d waarden, eerste %.2f °C, laatste %.2f °C", samples.size, samples.first().temperature, samples.last().temperature,
            )
            log("Live-test: ${type.name}, ${TEMP_TEST_MS / 1000} s: $text${error?.let { "; fout $it" } ?: ""}")
        }
        progress.value = null
    }

    /** Collect a stream for [ms]. Null when it ran the full time or ended by itself; else the error. */
    private suspend fun streamFor(ms: Long, collect: suspend () -> Unit): String? = try {
        withTimeoutOrNull(ms) { collect() }
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "${e.javaClass.simpleName} ${e.message}"
    }

    /** The heart rate samples of the live data test in one line: the range, the extra fields, the first values. */
    private fun hrSummary(s: List<PolarHrData.PolarHrSample>): String {
        if (s.isEmpty()) return "geen waarden"
        val corrected = s.map { it.correctedHr }.filter { it > 0 }
        return listOf(
            "${s.size} waarden, ${s.minOf { it.hr }}–${s.maxOf { it.hr }} bpm",
            "gecorrigeerd ${if (corrected.isEmpty()) "geen" else "${corrected.size}× ${corrected.min()}–${corrected.max()}"}",
            "ppg-kwaliteit ${s.map { it.ppgQuality }.distinct().sorted().joinToString("/")}",
            "contact ${s.count { it.contactStatus }}/${s.size} (ondersteund ${s.any { it.contactStatusSupported }})",
            "rr ${s.sumOf { it.rrsMs.size }}",
            "eerste " + s.take(5).joinToString(" ") { "${it.hr}/${it.correctedHr}/${it.ppgQuality}" },
        ).joinToString(", ")
    }

    /** Stop an exercise on the band that is still open. True when the band has no open exercise afterwards. */
    private suspend fun stopOpenExercise(deviceId: String, log: (String) -> Unit): Boolean {
        val status = catching { api.getExerciseStatus(deviceId).status }
            .onFailure { log("Trainingsstatus lezen mislukt: ${it.javaClass.simpleName} ${it.message}") }.getOrNull() ?: return false
        if (status != PolarExerciseSession.ExerciseStatus.IN_PROGRESS && status != PolarExerciseSession.ExerciseStatus.PAUSED) return true
        return catching { api.stopExercise(deviceId, true) }
            .onSuccess { log("Open training op de Loop gestopt en bewaard") }
            .onFailure { log("Open training stoppen mislukt: ${it.javaClass.simpleName} ${it.message}") }.isSuccess
    }

    /**
     * Hold the band for a training until the caller cancels: start an exercise on the band in [profile], so
     * the band writes its own training file, and stream the heart rate to [onHr], the PPI to [onPpi] and the
     * skin temperature to [onSkin]. When the connection drops, the SDK connects again and the streams start
     * again. At the end: stop the streams, stop and save the exercise, disconnect. [onExercise] tells whether
     * the band records (true) and when it stopped (false).
     *
     * [placement] upper arm: the band gets the wear location of the upper arm at the start, and the wrist again
     * at the end. [onLocation] gets the wrist value while the band holds the upper arm, and null after the wrist
     * is back, so a later sync can write it ([sync] restoreLocation).
     */
    suspend fun train(
        deviceId: String,
        profile: String,
        placement: Placement,
        onHr: (Int, List<Int>) -> Unit,
        onPpi: (List<PpiBeat>) -> Unit,
        onSkin: (Double) -> Unit,
        onExercise: (Boolean) -> Unit,
        onLocation: (Int?) -> Unit,
        log: (String) -> Unit,
    ): Unit = exclusive {
        var exercise = false
        var wrist: Int? = null
        progress.value = "Connecting to the Loop…"
        connect(deviceId)
        try {
            while (currentCoroutineContext().isActive) {
                if (withTimeoutOrNull(CONNECT_TIMEOUT_MS) { ready.first { PolarBleSdkFeature.FEATURE_HR in it } } == null) {
                    log("Training: Loop niet bereikbaar, opnieuw proberen")
                    progress.value = "Connecting to the Loop…"
                    runCatching { api.connectToDevice(deviceId) }
                    continue
                }
                if (!exercise) {
                    // The exercise API needs the file transfer; it usually follows within some seconds.
                    withTimeoutOrNull(10_000) { ready.first { PolarBleSdkFeature.FEATURE_POLAR_TRAINING_DATA in it } }
                    if (placement == Placement.UPPER_ARM && wrist == null) wrist = toUpperArm(deviceId, onLocation, log)
                    val sport = runCatching { PolarExerciseSession.SportProfile.valueOf(profile) }.getOrDefault(PolarExerciseSession.SportProfile.OTHER_OUTDOOR)
                    exercise = catching { api.startExercise(deviceId, sport) }
                        .onSuccess { log("Training gestart op de Loop ($profile)") }
                        .onFailure { log("Training op de Loop starten mislukt, de telefoon neemt de hartslag op: ${it.javaClass.simpleName} ${it.message}") }
                        .isSuccess
                    if (exercise) onExercise(true)
                }
                progress.value = null
                coroutineScope {
                    // The PPI and the skin temperature are extras: a failure of one stops only that stream.
                    val extras = listOf(
                        launch { ppiStream(deviceId, onPpi, log) },
                        launch { skinStream(deviceId, onSkin, log) },
                    )
                    try {
                        api.startHrStreaming(deviceId).collect { d -> for (s in d.samples) onHr(s.hr, s.rrsMs) }
                        log("Training: hartslagstroom gestopt door de Loop")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("Training: hartslagstroom onderbroken: ${e.javaClass.simpleName} ${e.message}")
                    } finally {
                        extras.forEach { it.cancel() }
                    }
                }
                progress.value = "Connecting to the Loop again…"
                delay(2_000)
            }
        } finally {
            withContext(NonCancellable) {
                withTimeoutOrNull(20_000) {
                    runCatching { api.stopHrStreaming(deviceId) }
                    if (exercise) {
                        runCatching { api.stopExercise(deviceId, true) }
                            .onSuccess { log("Training op de Loop gestopt en bewaard"); onExercise(false) }
                            .onFailure { log("Training op de Loop stoppen mislukt (de volgende sync probeert opnieuw): ${it.javaClass.simpleName} ${it.message}") }
                    }
                    wrist?.let { w -> if (setLocation(deviceId, w, log)) onLocation(null) }
                } ?: log("Training afsluiten op de Loop duurde te lang")
                progress.value = null
                disconnect(deviceId)
            }
        }
    }

    /**
     * Write the upper arm as the wear location, on the side of the wrist that the band has now. Returns the
     * wrist value to write back, or null when the write failed (then the band keeps the wrist).
     */
    private suspend fun toUpperArm(deviceId: String, onLocation: (Int?) -> Unit, log: (String) -> Unit): Int? {
        val now = catching { api.getUserDeviceSettings(deviceId).deviceLocation }
            .onFailure { log("Draagplaats lezen mislukt: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
        val at = now?.let { runCatching { PolarUserDeviceSettings.from(it) }.getOrNull() }
        val right = at == PolarUserDeviceSettings.DeviceLocation.WRIST_RIGHT || at == PolarUserDeviceSettings.DeviceLocation.UPPER_ARM_RIGHT
        val wrist = if (right) PolarUserDeviceSettings.DeviceLocation.WRIST_RIGHT else PolarUserDeviceSettings.DeviceLocation.WRIST_LEFT
        val arm = if (right) PolarUserDeviceSettings.DeviceLocation.UPPER_ARM_RIGHT else PolarUserDeviceSettings.DeviceLocation.UPPER_ARM_LEFT
        // Before the write: if the app stops during it, the next sync writes the wrist.
        onLocation(wrist.value)
        if (setLocation(deviceId, arm.value, log)) return wrist.value
        onLocation(null)
        return null
    }

    /** Write the wear location ([PolarUserDeviceSettings.DeviceLocation] value). True when the band took it. */
    private suspend fun setLocation(deviceId: String, value: Int, log: (String) -> Unit): Boolean {
        val name = runCatching { PolarUserDeviceSettings.from(value)?.name }.getOrNull() ?: "$value"
        return catching { api.setUserDeviceLocation(deviceId, value) }
            .onSuccess { log("Draagplaats op de Loop: $name") }
            .onFailure { log("Draagplaats $name schrijven mislukt: ${it.javaClass.simpleName} ${it.message}") }
            .isSuccess
    }

    /** The PPI stream of the band, until cancelled. A failure ends only this stream. */
    private suspend fun ppiStream(deviceId: String, onPpi: (List<PpiBeat>) -> Unit, log: (String) -> Unit) = quietly("PPI", log) {
        withTimeoutOrNull(10_000) { ready.first { ONLINE in it } } ?: return@quietly
        api.startPpiStreaming(deviceId).collect { d ->
            onPpi(d.samples.map { PpiBeat(it.ppi, it.errorEstimate, it.blockerBit, it.skinContactStatus) })
        }
    }

    /** The skin temperature stream of the band at its lowest sample rate (1 Hz), until cancelled. */
    private suspend fun skinStream(deviceId: String, onSkin: (Double) -> Unit, log: (String) -> Unit) = quietly("huidtemperatuur", log) {
        withTimeoutOrNull(10_000) { ready.first { ONLINE in it } } ?: return@quietly
        val all = api.requestStreamSettings(deviceId, PolarDeviceDataType.SKIN_TEMPERATURE).settings
        val lowest = PolarSensorSetting(all.mapValues { (type, values) -> if (type == PolarSensorSetting.SettingType.SAMPLE_RATE) values.min() else values.max() })
        api.startSkinTemperatureStreaming(deviceId, lowest).collect { d ->
            d.samples.lastOrNull()?.let { onSkin(it.temperature.toDouble()) }
        }
    }

    /** Run a stream; log a failure one time and return. Cancellation goes through. */
    private suspend fun quietly(name: String, log: (String) -> Unit, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Live $name gestopt: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /**
     * The live heart rate and skin temperature while the app is in front ([LiveBand]), until cancelled. A read
     * or a training goes first: when one waits, the stream stops, the band goes to it, and the stream starts
     * again after it ([LivePhase.PAUSED]). Nothing here changes data on the band.
     */
    suspend fun live(
        deviceId: String,
        onHr: (Int) -> Unit,
        onSkin: (Double) -> Unit,
        onPhase: (LivePhase) -> Unit,
        log: (String) -> Unit,
    ) {
        while (currentCoroutineContext().isActive) {
            if (busy.isLocked || waiting.value > 0) onPhase(LivePhase.PAUSED)
            waiting.first { it == 0 }
            val reached = try {
                liveOnce(deviceId, onHr, onSkin, onPhase, log)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Live-gegevens mislukt: ${e.javaClass.simpleName} ${e.message}")
                false
            }
            if (!reached) {
                onPhase(LivePhase.AWAY)
                // Wait, but give way at once to a read or a training.
                withTimeoutOrNull(AWAY_RETRY_MS) { waiting.first { it > 0 } }
            }
        }
    }

    /** One live connection. True when a read or a training wants the band; false when the band did not answer. */
    private suspend fun liveOnce(
        deviceId: String, onHr: (Int) -> Unit, onSkin: (Double) -> Unit, onPhase: (LivePhase) -> Unit, log: (String) -> Unit,
    ): Boolean = busy.withLock {
        // A read came in the meantime: it goes first.
        if (waiting.value > 0) return@withLock true
        onPhase(LivePhase.CONNECTING)
        connect(deviceId)
        try {
            coroutineScope {
                val streams = async { liveStreams(deviceId, onHr, onSkin, onPhase, log) }
                // Ends when a read or a training waits, or when the band did not answer (false).
                select {
                    streams.onAwait { it }
                    async { waiting.first { it > 0 } }.onAwait { true }
                }.also { coroutineContext.cancelChildren() }
            }
        } finally {
            withContext(NonCancellable) { runCatching { api.stopHrStreaming(deviceId) } }
            disconnect(deviceId)
        }
    }

    /**
     * The streams of one live connection: the heart rate service and the skin temperature. Starts them again
     * when the connection drops. Returns false when the band does not answer within a minute.
     */
    private suspend fun liveStreams(
        deviceId: String, onHr: (Int) -> Unit, onSkin: (Double) -> Unit, onPhase: (LivePhase) -> Unit, log: (String) -> Unit,
    ): Boolean {
        while (currentCoroutineContext().isActive) {
            if (withTimeoutOrNull(CONNECT_TIMEOUT_MS) { ready.first { PolarBleSdkFeature.FEATURE_HR in it } } == null) return false
            onPhase(LivePhase.LIVE)
            coroutineScope {
                val skin = launch { skinStream(deviceId, onSkin, log) }
                try {
                    api.startHrStreaming(deviceId).collect { d -> d.samples.lastOrNull()?.hr?.takeIf { it > 0 }?.let(onHr) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Live hartslag onderbroken: ${e.javaClass.simpleName} ${e.message}")
                } finally {
                    skin.cancel()
                }
            }
            onPhase(LivePhase.CONNECTING)
            delay(2_000)
            if (!connected.value) runCatching { api.connectToDevice(deviceId) }
        }
        return true
    }

    /** The 24/7 folder through the SDK. Only calls here: the rules are in [BandCleaner], where the unit tests run them. */
    private class SdkAutoFiles(private val id: String) : AutoFiles {
        override suspend fun names() = api.getFileList(id, BandCleaner.FOLDER, false)
        override suspend fun get(name: String) = api.getFile(id, BandCleaner.FOLDER + name)
        override suspend fun delete(until: LocalDate) = api.deleteStoredDeviceData(id, PolarStoredDataType.AUTO_SAMPLE, until)
    }

    /** The files of the band through the SDK. Only calls here: the rules are in [BandRead], where the unit tests run them. */
    private class SdkFiles(private val id: String) : BandFiles {
        // The same request and the same conversion as get247HrSamples and get247PPiSamples. These two download all files.
        override suspend fun autoFile(name: String) = api.getFile(id, BandCleaner.FOLDER + name)
        override fun autoDate(file: ByteArray): LocalDate = PbAutomaticSampleSessions.parseFrom(file).day.let { LocalDate.of(it.year, it.month, it.day) }
        override fun autoHr(file: ByteArray) = Polar247HrSamplesData.fromProto(PbAutomaticSampleSessions.parseFrom(file))
        override fun autoPpi(file: ByteArray) = PbAutomaticSampleSessions.parseFrom(file).let { f ->
            val date = LocalDate.of(f.day.year, f.day.month, f.day.day)
            f.ppiSamplesList.map { Polar247PPiSamplesData(date, fromPbPPiDataSamples(it)) }
        }
        override suspend fun trainings(first: LocalDate, last: LocalDate) = api.getTrainingSessionReferences(id, first, last).toList()
            .map { ref -> TrainingRef(ref.date, ref.path, ref.fileSize) { api.getTrainingSession(id, ref) } }
        override suspend fun sleep(day: LocalDate) = api.getSleep(id, day, day)
        override suspend fun recharge(day: LocalDate) = api.getNightlyRecharge(id, day, day)
        override suspend fun activity(day: LocalDate) = api.getActivitySampleData(id, day, day)
        override suspend fun dayTotals(day: LocalDate) = api.getDailySummaryData(id, day, day)
        override suspend fun skinTemperature(day: LocalDate) = api.getSkinTemperature(id, day, day)
    }
}

data class SyncSummary(
    var queued: Int = 0,
    var unchanged: Int = 0,
    var errors: Int = 0,
    /** Kinds of a finished day that are empty while the user wore the band ([BandRead.checkDay]), or scores that failed ([scores]). */
    var open: Int = 0,
    var freeBytes: Long? = null,
    var totalBytes: Long? = null,
    /** The band has no open exercise (any more); see [Loop.sync]. */
    var exerciseStopped: Boolean = false,
    /** The live data test ran (see [Loop.sync]). */
    var liveTested: Boolean = false,
    /** The wrist is back as the wear location (see [Loop.sync] restoreLocation). */
    var locationRestored: Boolean = false,
    /** Null after a failure, which is not an error of the read ([BandFirmware.read]). */
    var firmware: BandFirmware? = null,
    /** The downloads of 24/7 files ([AutoRead]), for the log. */
    var auto: String = "",
) {
    /** The finished days of this read are final ([ReadPlan.from]). */
    val complete: Boolean get() = errors == 0 && open == 0

    /** The read gave data, or had nothing to give. A read in which every data type failed gave nothing. */
    val read: Boolean get() = errors == 0 || queued + unchanged > 0

    /** The scores of this read failed with [error]. When a later try can correct it, the days stay open. */
    fun scores(error: Throwable?) {
        if (error is ScoresOpen || error is NotRead) open++
    }

    override fun toString() = "$queued nieuw/gewijzigd, $unchanged ongewijzigd, $errors fouten"
}

private val LABELS = mapOf(
    "ble_sleep" to "sleep",
    "ble_nightly_recharge" to "night recovery",
    "ble_hr247" to "heart rate",
    "ble_ppi247" to "beat to beat",
    "ble_activity_samples" to "activity",
    "ble_daily_summary" to "day totals",
    "ble_skin_temp" to "skin temperature",
    "ble_training" to "trainings",
)

/** The FTU's device time: UTC, whole seconds, literal Z (e.g. 2026-11-10T12:00:00Z). */
fun ftuDeviceTime(now: Instant): String =
    now.atZone(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

class LoopUnreachable : Exception("Loop niet bereikbaar binnen een minuut")

/**
 * The failure text of the app log (Dutch, for the laptop) in English, for the screens. An other text (an error of the
 * SDK or of Android) gets one general sentence: the app log on the laptop has the details (`neverhealth phone-log`).
 */
fun readableFailure(text: String): String = when {
    text.contains("niet bereikbaar") -> "the Loop did not answer within a minute"
    text.contains("koppeling") -> "the Loop removed the pairing with this phone. If Android asks to pair with the Loop, tap Pair"
    text.contains("viel weg") -> "the connection to the Loop dropped"
    text.contains("bezig") -> "the Loop was busy"
    text.startsWith("geen gegevens gelezen") -> "no data came from the Loop"
    text.contains("Bluetooth-toestemming") -> "no Bluetooth permission"
    else -> "an unexpected error"
}

class LoopLost : Exception("verbinding met de Loop viel weg")

class LoopUnpaired : Exception("de Loop heeft de koppeling met deze telefoon verwijderd")

data class Probe(
    val address: String?,
    val battery: Int?,
    val ftuDone: Boolean?,
    val bandTime: LocalDateTime?,
    val freeBytes: Long?,
    val totalBytes: Long?,
)
