package nl.neverhealth.loop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationListener
import android.location.LocationManager
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** The training of this process, for the screens and the sync. One training at a time. */
object TrainingState {
    /** True from the start until the record is saved. While true, the sync does not read the band. */
    val running = MutableStateFlow(false)
    /** The live screen; null when no training runs. */
    val live = MutableStateFlow<LiveView?>(null)

    /** The journal of the running training: the samples so far (see [Recorder]). */
    fun journal(ctx: Context) = File(ctx.applicationContext.filesDir, "training/active.jsonl")

    /**
     * A journal without a running training: Android stopped the app during a training. Save what it holds
     * as a normal record. Call at the start of the app.
     */
    fun recover(ctx: Context) {
        if (!running.value) saveJournal(ctx)
    }

    /** Save the journal as a record and delete it. */
    internal fun saveJournal(ctx: Context) {
        val file = journal(ctx)
        if (!file.exists()) return
        val status = Status(ctx)
        runCatching {
            val rec = Recorder.fromJournal(file.readLines())
            if (rec != null && rec.hrs.isNotEmpty()) {
                save(ctx, rec)
                status.log("Training van ${rec.start} hersteld uit het dagboek: ${rec.hrs.size} s")
            }
            file.delete()
        }.onFailure { status.log("Training herstellen mislukt: ${it.javaClass.simpleName} ${it.message}") }
    }

    /** The record goes to the local copy (for the screens and the scores) and to the outbox (for R2). */
    fun save(ctx: Context, rec: Recorder) {
        val cfg = Config.loadForTraining(ctx) ?: return
        val data = rec.record(BuildConfig.VERSION_NAME)
        val key = PhoneTraining.key(rec.start)
        SharedLocal.get(ctx).put(PhoneTraining.KIND, key, PhoneTraining.SOURCE, data)
        SharedOutbox.get(ctx, cfg).record(PhoneTraining.KIND, key, PhoneTraining.SOURCE, data)
        // Not on this thread: this can be the main thread, and update waits while the sync calculates.
        // shortcut: the caller deletes the journal while this thread can still run. When Android stops the app then,
        // the phone scores of a recovered training of an older day can stay without it (the laptop has it). A later
        // delete is not safe here: begin() writes the next journal to the same file. To correct: rename the journal
        // before the save, and delete that file after the score update.
        // The scores load the configuration again: they never run without the body changes of the app.
        thread { runCatching { ScoreRows.update(SharedLocal.get(ctx), SharedScores.get(ctx), SharedOutbox.get(ctx, cfg), Config.load(ctx)!!.scoreBody(), rec.start.toLocalDate()) } }
    }
}

/**
 * The training mode (docs/phone-app.md, "Training mode"): a foreground service that holds the band
 * connection, streams the heart rate, and for a ride reads the GPS speed and the barometer. The screen
 * may be off; the notification shows the heart rate. Start and stop with [start] and [stop].
 */
class TrainingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var recorder: Recorder? = null
    private var band: Job? = null
    private var ticker: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var gpsAllowed = false
    private var stopping = false
    private var writer: BufferedWriter? = null
    private lateinit var status: Status

    private val gps = LocationListener { loc ->
        // Only the speed. The position is never kept.
        if (loc.hasSpeed()) {
            val acc = if (loc.hasSpeedAccuracy()) loc.speedAccuracyMetersPerSecond.toDouble() else null
            recorder?.let { r -> synchronized(r) { r.onSpeed(loc.elapsedRealtimeNanos / 1_000_000, loc.speed.toDouble(), acc) } }
        }
    }

    private val baro = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val m = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, e.values[0]).toDouble()
            recorder?.let { r -> synchronized(r) { r.onAltitude(m) } }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        status = Status(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> begin(Sport.of(intent.getStringExtra(EXTRA_SPORT)), Placement.of(intent.getStringExtra(EXTRA_PLACEMENT)))
            ACTION_STOP -> end()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin(sport: Sport, placement: Placement) {
        if (recorder != null) return
        val cfg = runCatching { Config.loadForTraining(this) }.onFailure { status.log("Training: ${it.message}") }.getOrNull()
        gpsAllowed = sport.gps && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (gpsAllowed) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        startForeground(NOTIFICATION, notification(sport.label, "Connecting to the Loop…"), type)
        if (cfg == null) {
            status.log("Training: geen configuratie")
            TrainingState.running.value = false
            stopSelf()
            return
        }
        // A journal of an earlier training that Android stopped: save it first, so the new one starts clean.
        TrainingState.saveJournal(this)
        TrainingState.running.value = true
        val body = cfg.scoreBody()
        // The training starts also without the scores: then the zones come only from the body data.
        val rows = runCatching { SharedScores.get(this).all() }
            .onFailure { status.log("Training: scores lezen mislukt, zones zonder eerdere trainingen: ${it.javaClass.simpleName} ${it.message}") }
            .getOrDefault(emptyMap())
        val zones = Zones.of(rows, body.on(LocalDate.now()), body.highestMax)
        val file = TrainingState.journal(this).apply { parentFile?.mkdirs(); delete() }
        val writer = file.bufferedWriter().also { this.writer = it }
        var lines = 0
        val start = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)
        val journal = { line: String ->
            synchronized(writer) {
                writer.write(line)
                writer.newLine()
                // About each 10 s on the disk: Android can stop the app at any moment.
                if (++lines % 10 == 0) writer.flush()
            }
        }
        val rec = Recorder(sport, start, zones, SystemClock.elapsedRealtime(), journal, placement)
        recorder = rec
        TrainingState.live.value = rec.view(gpsAllowed || !sport.gps, "Connecting to the Loop…")
        status.log("Training gestart: ${sport.key}, ${placement.key}, zones vanaf ${zones.from} (rust ${zones.rest}, max ${zones.max})")
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "neverhealth:training")
            .apply { acquire(MAX_HOURS * 3_600_000L) }

        if (gpsAllowed) {
            runCatching {
                getSystemService(LocationManager::class.java)
                    .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, gps, Looper.getMainLooper())
            }.onFailure { status.log("GPS starten mislukt: ${it.javaClass.simpleName} ${it.message}") }
            val sm = getSystemService(SensorManager::class.java)
            sm.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let { sm.registerListener(baro, it, SensorManager.SENSOR_DELAY_NORMAL) }
        } else if (sport.gps) {
            status.log("Rit zonder GPS: geen locatietoestemming")
        }

        Loop.init(this)
        band = scope.launch {
            Loop.train(
                cfg.deviceId, sport.bandProfile, placement,
                onHr = { bpm, rrs -> synchronized(rec) { rec.onHr(SystemClock.elapsedRealtime(), bpm, rrs) } },
                onPpi = { beats -> synchronized(rec) { rec.onPpi(SystemClock.elapsedRealtime(), beats) } },
                onSkin = { c -> synchronized(rec) { rec.onSkin(SystemClock.elapsedRealtime(), c) } },
                onExercise = { on ->
                    if (on) synchronized(rec) { rec.bandExercise = true }
                    status.bandExerciseOpen = on
                },
                onLocation = { status.bandLocationRestore = it },
                log = status::log,
            )
        }
        val lm = getSystemService(LocationManager::class.java)
        ticker = scope.launch {
            var n = 0
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                // The speed needs the permission and location on in the system settings.
                val gpsOk = !sport.gps || (gpsAllowed && lm.isLocationEnabled)
                val view = synchronized(rec) { rec.tick(now, gpsOk, Loop.progress.value) }
                TrainingState.live.value = view
                if (n++ % 5 == 0) notify(view)
                delay(1_000 - (SystemClock.elapsedRealtime() - now) % 1_000)
            }
        }
    }

    private fun end() {
        val rec = recorder
        if (rec == null) {
            stopSelf()
            return
        }
        if (stopping) return
        stopping = true
        TrainingState.live.value = null
        scope.launch {
            ticker?.cancel()
            runCatching { getSystemService(LocationManager::class.java).removeUpdates(gps) }
            runCatching { getSystemService(SensorManager::class.java).unregisterListener(baro) }
            // Stops the stream and the exercise on the band, then disconnects.
            band?.cancel()
            band?.join()
            synchronized(rec) { rec.tick(SystemClock.elapsedRealtime()) }
            writer?.let { w -> synchronized(w) { runCatching { w.close() } } }
            runCatching { TrainingState.save(this@TrainingService, rec) }
                .onSuccess {
                    val v = rec.view()
                    status.log("Training bewaard: ${rec.hrs.size} s, ${(v.distanceM / 100).roundToInt() / 10.0} km, gem. ${v.hrAvg} bpm, band ${rec.bandExercise}")
                    TrainingState.journal(this@TrainingService).delete()
                }
                .onFailure { status.log("Training bewaren mislukt (het dagboek blijft): ${it.javaClass.simpleName} ${it.message}") }
            TrainingState.running.value = false
            // The sync after the training: the band's own training file and the new record go to R2.
            SyncWorker.runNow(this@TrainingService, replace = true)
            wake?.takeIf { it.isHeld }?.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        wake?.takeIf { it.isHeld }?.release()
        scope.cancel()
        super.onDestroy()
    }

    private fun notify(v: LiveView) {
        val parts = listOfNotNull(
            v.hr?.let { "$it bpm" + if (v.zone > 0) " · Z${v.zone}" else "" } ?: v.band ?: "Waiting for heart rate",
            if (v.sport.gps) v.kmh?.let { String.format(Locale.UK, "%.1f km/h", it) } else null,
            if (v.sport.gps) String.format(Locale.UK, "%.2f km", v.distanceM / 1000) else null,
        )
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION, notification("${v.sport.label} · ${clock(v.elapsedS)}", parts.joinToString(" · ")))
    }

    private fun notification(title: String, text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Training", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_WORKOUT)
            .build()
    }

    companion object {
        private const val ACTION_START = "nl.neverhealth.loop.TRAINING_START"
        private const val ACTION_STOP = "nl.neverhealth.loop.TRAINING_STOP"
        private const val EXTRA_SPORT = "sport"
        private const val EXTRA_PLACEMENT = "placement"
        private const val CHANNEL = "training"
        private const val NOTIFICATION = 43
        /** The wake lock ends by itself after this time, also when the stop never comes. */
        private const val MAX_HOURS = 10L

        fun start(ctx: Context, sport: Sport, placement: Placement) {
            TrainingState.running.value = true
            ctx.startForegroundService(
                Intent(ctx, TrainingService::class.java).setAction(ACTION_START)
                    .putExtra(EXTRA_SPORT, sport.key).putExtra(EXTRA_PLACEMENT, placement.key),
            )
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, TrainingService::class.java).setAction(ACTION_STOP))
        }
    }
}

/** 0:42 under an hour is 0:42 (minutes:seconds); from an hour 1:02:03. */
fun clock(seconds: Int): String {
    val h = seconds / 3600
    val m = seconds / 60 % 60
    val s = seconds % 60
    return if (h > 0) String.format(Locale.UK, "%d:%02d:%02d", h, m, s) else String.format(Locale.UK, "%d:%02d", m, s)
}
