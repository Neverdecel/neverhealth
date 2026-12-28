package nl.neverhealth.loop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.companion.AssociationInfo
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.polar.androidcommunications.common.ble.companion.PolarCompanionDeviceServiceBase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/** The app's sync status, plus a shortcut to its log (see [Logs]); no health data in here. */
class Status(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("status", Context.MODE_PRIVATE)
    // Its own small file: presence events come every ~10 seconds while the band is near.
    private val presence = ctx.getSharedPreferences("presence", Context.MODE_PRIVATE)

    init {
        Logs.init(ctx)
    }

    var lastSyncedDate: LocalDate?
        get() = prefs.getString("last_synced_date", null)?.let(LocalDate::parse)
        set(v) = prefs.edit().putString("last_synced_date", v?.toString()).apply()
    var lastResult: String
        get() = prefs.getString("last_result", "nog niet gesynct")!!
        set(v) = prefs.edit().putString("last_result", v).apply()
    /** When the band last gave data (some data types may have failed; see the log). */
    var lastLoopSync: String?
        get() = prefs.getString("last_loop_sync", null)
        set(v) = prefs.edit().putString("last_loop_sync", v).apply()
    var lastSummary: String?
        get() = prefs.getString("last_summary", null)
        set(v) = prefs.edit().putString("last_summary", v).apply()
    /** When a band sync last started (also when it failed); limits the syncs that presence events start. */
    var lastAttempt: String?
        get() = prefs.getString("last_attempt", null)
        set(v) = prefs.edit().putString("last_attempt", v).apply()
    /** Free and total bytes on the band at the last read. */
    var bandStorage: Pair<Long, Long>?
        get() = prefs.getString("band_storage", null)?.split("/")?.let { (f, t) -> f.toLong() to t.toLong() }
        set(v) = prefs.edit().putString("band_storage", v?.let { "${it.first}/${it.second}" }).apply()
    /** The battery of the band at the last connection, in percent. */
    var bandBattery: Int?
        get() = prefs.getInt("band_battery", -1).takeIf { it >= 0 }
        set(v) = prefs.edit().putInt("band_battery", v ?: -1).apply()
    /** The last firmware version that the band gave. A failed read keeps it, with its date. */
    var bandFirmware: BandFirmware?
        get() = BandFirmware.stored(prefs.getString("band_firmware", null))
        set(v) = prefs.edit().putString("band_firmware", v?.toString()).apply()
    /** The level of the last battery warning ([BandBattery]); null: no warning since the last charge. */
    var batteryWarned: Int?
        get() = prefs.getInt("battery_warned", -1).takeIf { it >= 0 }
        set(v) = prefs.edit().putInt("battery_warned", v ?: -1).apply()
    /** An exercise that this app started on the band and did not stop yet (see [Loop.train]). */
    var bandExerciseOpen: Boolean
        get() = prefs.getBoolean("band_exercise_open", false)
        set(v) = prefs.edit().putBoolean("band_exercise_open", v).apply()
    /**
     * The start of the last band read without errors. The days before it, less [ReadPlan.FINAL_AFTER_HOURS],
     * are final. Versions before 0.6 kept only the date ([lastSyncedDate]).
     */
    var lastCompleteRead: LocalDateTime?
        get() = prefs.getString("last_complete_read", null)?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
            ?: lastSyncedDate?.atStartOfDay()
        set(v) = prefs.edit().putString("last_complete_read", v?.toString()).apply()
    /** The first day that the next read must get again, because its upload was damaged ([PhoneCopy]), and when. */
    fun readAgain(day: LocalDate, at: LocalDateTime = LocalDateTime.now()) {
        val first = listOfNotNull(day, prefs.getString("read_again", null)?.let(LocalDate::parse)).min()
        prefs.edit().putString("read_again", "$first").putString("read_again_at", "$at").commit()
    }

    /** The first day of a read that begins at [now]. */
    fun readFrom(now: LocalDateTime, localEmpty: Boolean): LocalDate {
        val from = ReadPlan.from(lastCompleteRead, now, localEmpty)
        val again = prefs.getString("read_again", null)?.let(LocalDate::parse) ?: return from
        return minOf(from, maxOf(again, now.toLocalDate().minusDays(ReadPlan.MAX_READ_DAYS)))
    }

    /** After a read that began at [started], with the first day [from]: only a complete read makes its finished days final. */
    fun readDone(summary: SyncSummary, started: LocalDateTime, from: LocalDate) {
        if (!summary.complete) return
        // A request that came during the read stays: the read could be past that day.
        val asked = prefs.getString("read_again_at", null)?.let(LocalDateTime::parse)
        if (asked != null && asked.isBefore(started) && !from.isAfter(readFrom(started, false))) prefs.edit().remove("read_again").remove("read_again_at").commit()
        lastCompleteRead = started
        lastSyncedDate = started.toLocalDate()
    }
    /** The last "appeared" and "disappeared" events of the band (see [Presence]). */
    var presenceAppeared: Instant?
        get() = presence.getLong("appeared", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        set(v) = presence.edit().putLong("appeared", v?.toEpochMilli() ?: 0L).apply()
    var presenceDisappeared: Instant?
        get() = presence.getLong("disappeared", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        set(v) = presence.edit().putLong("disappeared", v?.toEpochMilli() ?: 0L).apply()
    /** Why the last band sync failed; null after a good one. */
    var lastFailure: String?
        get() = prefs.getString("last_failure", null)
        set(v) = prefs.edit().putString("last_failure", v).apply()
    /** The planned read for a night that the band did not give yet ([NightWait]); null: no wait. */
    var nightReadAt: LocalDateTime?
        get() = prefs.getString("night_read_at", null)?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
        set(v) = prefs.edit().putString("night_read_at", v?.toString()).apply()

    /** The wrist wear location to write back to the band after a training on the upper arm; null: nothing to do. */
    var bandLocationRestore: Int?
        get() = prefs.getInt("band_location_restore", -1).takeIf { it >= 0 }
        set(v) = prefs.edit().putInt("band_location_restore", v ?: -1).apply()
    /** Where the Loop sits at the next training: the last choice of the user. */
    var trainingPlacement: Placement
        get() = Placement.of(prefs.getString("training_placement", null))
        set(v) = prefs.edit().putString("training_placement", v.key).apply()

    /** The build of the app that ran the one-time live data test ([Loop.sync]); null: the test did not run on this phone. */
    var liveTestBuild: String?
        get() = prefs.getString("live_test_build", null)
        set(v) = prefs.edit().putString("live_test_build", v).apply()

    fun log(line: String, key: String = line) = Logs.app(line, key)

    fun tail(n: Int = 30): List<String> = Logs.day.tail(Logs.APP, n)
}

private fun now() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("d MMM HH:mm", Locale("nl")))

/** An ISO instant from the preferences, or null. */
private fun instant(text: String?): Instant? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }

/**
 * Read the band (unless upload-only), then upload. Every run also records the app's state and logs
 * ([Diagnostics]), failed runs included. Runs periodically, on demand, and when the band comes back.
 *
 * Each connection costs battery on the band and on the phone, thus a run reads the band only when needed
 * ([skipReason]), a band that is not near gets no retries, and a failed upload never reads the band again: a
 * separate upload job waits for the network.
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        // The periodic job has no input data.
        val mode = inputData.getString(MODE) ?: MODE_PERIODIC
        // A job with a constraint only starts the job that reads: see [read].
        if ((mode == MODE_PERIODIC || mode == MODE_NIGHT) && !inputData.getBoolean(READS, false)) {
            enqueueRead(ctx, mode)
            return Result.success()
        }
        return JobGuard.limited(
            ctx, mode,
            // A new job of the user, of a return of the band or of the end of a training always reads. Only the starts
            // that WorkManager repeats by itself, for the same job, have the limit.
            always = (mode == MODE_NOW || mode == MODE_FORCED) && runAttemptCount == 0,
            stopped = { isStopped },
            refused = {
                Status(ctx).log("Taak $mode stopte ${JobGuard.MAX_STARTS} keer in ${JobGuard.WINDOW_MIN} minuten: opnieuw over ${JobGuard.WINDOW_MIN} minuten")
                enqueueLater(ctx, mode, LATER in tags)
                Result.success()
            },
            work = { work(ctx, mode) },
        )
    }

    private suspend fun work(ctx: Context, mode: String): Result {
        val status = Status(ctx)
        val cfg = try {
            Config.load(ctx) ?: return Result.failure().also { status.log("Geen configuratie") }
        } catch (e: NotRead) {
            status.log("Taak $mode niet gestart: ${e.message}")
            return if (runAttemptCount < BAND_RETRIES) Result.retry() else Result.failure()
        }
        val setup = Setup(ctx)
        val uploadOnly = mode == MODE_UPLOAD
        if (uploadOnly && !cfg.hasStorage) return Result.success()
        val skip = if (uploadOnly) null else skipReason(status, mode)
        if (skip != null) status.log(skip)
        // Allowed once the band is associated. Never for a job with a constraint, thus not for an upload: see [read].
        if (!uploadOnly) runCatching { setForeground(getForegroundInfo()) }
        val outbox = SharedOutbox.get(ctx, cfg)
        Loop.init(ctx)
        var failure: String? = null
        var permanent = false
        var retryBand = false
        var uploadFailed = false
        var nightPlanned = false
        // One read at a time: a second job in the same minute only uploads. Nothing between the lock and the
        // try can throw, so the finally always releases the lock.
        val reading = !uploadOnly && skip == null && readLock.tryLock()
        if (!uploadOnly && skip == null && !reading) status.log("Er loopt al een uitlezing: alleen uploaden")
        if (reading) running.value = true
        try {
            if (reading && !setup.bluetoothPermission()) {
                failure = "Geen Bluetooth-toestemming: open de app en loop de stappen door"
                permanent = true
                status.log(failure)
            } else if (reading) {
                val started = LocalDateTime.now()
                status.lastAttempt = Instant.now().toString()
                // Only the days that are not final yet: normally today, and yesterday until a read after 06:00.
                // An empty local store (first run, new install) reads a month: the band keeps its data.
                val local = SharedLocal.get(ctx)
                val from = status.readFrom(started, local.isEmpty())
                val clock = SystemClock.elapsedRealtime()
                var stored = false
                var scoreError: Throwable? = null
                /**
                 * One time for each read, when its data is in: the scores and the plan for a missing night. Also after a
                 * failed read: part of the days can be new. Method: docs/scores.md.
                 */
                fun afterData() {
                    if (stored) return
                    stored = true
                    val begin = SystemClock.elapsedRealtime()
                    runCatching { ScoreRows.update(local, SharedScores.get(ctx), outbox, cfg.scoreBody(), from) }
                        .onSuccess { status.log("Scores bijgewerkt: $it dag(en), ${SystemClock.elapsedRealtime() - begin} ms") }
                        .onFailure { scoreError = it; status.log("Scores berekenen mislukt: ${it.javaClass.simpleName} ${it.message}") }
                    nightPlanned = runCatching { planNightRead(status, local) }
                        .onFailure { status.log("Nachtcontrole mislukt: ${it.javaClass.simpleName} ${it.message}") }
                        .getOrDefault(false)
                }
                try {
                    // While Polar Flow is installed it looks after the band; we only read.
                    val summary = Loop.sync(cfg.deviceId, from, outbox, local, own = !setup.flowInstalled(), ftu = cfg.ftuOn(started.toLocalDate()), log = status::log,
                        stopExercise = status.bandExerciseOpen, liveTest = status.liveTestBuild == null,
                        restoreLocation = status.bandLocationRestore, openCleanup = { CleanupState.get(ctx) },
                        retries = Retries(File(ctx.filesDir, "retries.json")), openIndex = { AutoIndex.get(ctx, cfg.deviceId) },
                        openBackup = { if (cfg.hasStorage) null else Backups.safe(ctx) },
                        // Before the cleanup, which can take minutes and which Android can stop.
                        onData = { afterData(); if (it.read) status.lastLoopSync = Instant.now().toString() })
                    if (summary.exerciseStopped) status.bandExerciseOpen = false
                    if (summary.locationRestored) status.bandLocationRestore = null
                    if (summary.liveTested) status.liveTestBuild = BuildConfig.VERSION_NAME
                    local.prune()
                    // The duration shows when a read gets slower (more 24/7 files on the band).
                    status.log("Sync vanaf $from: $summary, ${(SystemClock.elapsedRealtime() - clock) / 1000} s")
                    status.lastSummary = summary.toString()
                    Loop.battery.value?.let {
                        status.bandBattery = it
                        runCatching { warnBattery(status, it) }
                            .onFailure { e -> status.log("Batterijmelding mislukt: ${e.javaClass.simpleName} ${e.message}") }
                    }
                    val free = summary.freeBytes
                    val total = summary.totalBytes
                    if (free != null && total != null) status.bandStorage = free to total
                    summary.firmware?.let { status.bandFirmware = it }
                    // "Last read" on the screen means: data came in. A read in which all types failed is a failure.
                    if (summary.read) status.lastLoopSync = Instant.now().toString()
                    else {
                        failure = "geen gegevens gelezen, ${summary.errors} fouten"
                        retryBand = true
                    }
                    summary.scores(scoreError)
                    status.readDone(summary, started, from)
                } catch (e: LoopUnreachable) {
                    // No retry: the band is not near. Its return starts the next read (PresenceService).
                    failure = e.message
                    status.log("Uitlezen mislukt: ${e.javaClass.simpleName} ${e.message}")
                } catch (e: Exception) {
                    // Android stopped this job (a constraint, a replaced job): no failure of the band. The read lock
                    // goes free in the finally, and the next job reads the open days again.
                    if (e is CancellationException && !currentCoroutineContext().isActive) {
                        // The battery and the minutes change: without them in the key, each line would be a new text.
                        status.log("Uitlezen gestopt: Android beëindigde de taak ($mode, code $stopReason, ${PhonePower.of(ctx)})", key = "gestopt $mode $stopReason")
                        throw e
                    }
                    failure = e.message ?: e.javaClass.simpleName
                    retryBand = true
                    status.log("Uitlezen mislukt: ${e.javaClass.simpleName} ${e.message}")
                }
                afterData()
            }
            // State and logs go along with every run; a failed run is exactly when they are needed.
            if (cfg.hasStorage) runCatching { Diagnostics.record(ctx, outbox, cfg) }
                .onFailure { status.log("Diagnose vastleggen mislukt: ${it.javaClass.simpleName} ${it.message}") }
            val uploadStart = SystemClock.elapsedRealtime()
            val uploaded = if (!cfg.hasStorage) null else try {
                uploadLock.withLock { uploadPending(outbox, R2Client(cfg), phoneCopy(status), status::log) }
            } catch (e: Exception) {
                rethrowIfStopped(e) // the files stay in the outbox for the next job
                status.log("Upload mislukt: ${e.javaClass.simpleName} ${e.message}")
                uploadFailed = true
                null
            }
            // The files stay in the outbox. A separate job uploads them when there is a network: it does not read
            // the band again.
            if (uploadFailed && !uploadOnly) enqueueUpload(ctx)
            if (reading && cfg.hasStorage) status.log("Upload: ${uploaded ?: 0} bestand(en), ${SystemClock.elapsedRealtime() - uploadStart} ms")
            val upload = uploaded?.let { "$it geüpload" } ?: if (cfg.hasStorage) "upload wacht" else "alleen op deze telefoon"
            // An upload-only run (logs, test) leaves the sync result alone unless the upload failed.
            if (reading || uploadFailed) status.lastResult = "${now()}: ${failure ?: "ok"}, $upload"
            if (reading) status.lastFailure = failure
        } finally {
            if (reading) {
                running.value = false
                readLock.unlock()
            }
        }
        return when {
            uploadOnly -> when {
                !uploadFailed -> Result.success()
                runAttemptCount < UPLOAD_RETRIES -> Result.retry()
                else -> Result.failure()
            }
            failure == null -> Result.success()
            // The planned night read is the retry. A failed job would also stop the planned one after it.
            mode == MODE_NIGHT && nightPlanned -> Result.success()
            permanent -> Result.failure()
            retryBand && runAttemptCount < BAND_RETRIES -> Result.retry()
            else -> Result.failure()
        }
    }

    /** Why this run leaves the band alone, or null. Each read that is not necessary costs battery. */
    internal fun skipReason(status: Status, mode: String): String? {
        val now = Instant.now()
        val gap = when (mode) {
            MODE_FORCED -> 0L
            MODE_PERIODIC -> PERIODIC_GAP_MIN
            else -> NOW_GAP_MIN
        }
        return when {
            // During a training the band is busy with the training mode. The sync after the training reads it.
            TrainingState.running.value -> "Training bezig: de Loop wordt na de training gelezen"
            // A read after this job was planned got the night, or the wait is over.
            mode == MODE_NIGHT && status.nightReadAt == null -> "Nacht is al binnen: alleen uploaden"
            ReadPlan.recentEnough(instant(status.lastLoopSync), now, gap) -> "Loop is kort geleden gelezen: alleen uploaden"
            (mode == MODE_PERIODIC || mode == MODE_NIGHT) &&
                Presence.skipWhileAway(status.presenceAppeared, status.presenceDisappeared, now) ->
                "Loop niet in de buurt: uitlezen als hij terugkomt"
            else -> null
        }
    }

    /**
     * After each read: plans a read for a night that the band did not give yet ([NightWait]), or ends the wait.
     * Returns true when it planned a read.
     *
     * Each read moves the planned read to [NightWait.RETRY_MIN] minutes after it (REPLACE). REPLACE stops a
     * running job. Thus, when the night job runs at this moment, the next one comes after it (APPEND_OR_REPLACE).
     */
    internal fun planNightRead(status: Status, local: LocalStore, now: LocalDateTime = LocalDateTime.now()): Boolean {
        val today = now.toLocalDate()
        val wake = NightWait.wake(Days.today(local, today)?.activity.orEmpty(), Days.night(local, today, withHr = false) != null)
        val next = NightWait.next(wake, now)
        val was = status.nightReadAt
        status.nightReadAt = next
        if (next == null) {
            if (wake != null && was != null) status.log("Geen nacht van de Loop ${NightWait.WAIT_HOURS} uur na het wakker worden: niet meer wachten")
            return false
        }
        val wm = WorkManager.getInstance(applicationContext)
        val nightRunning =
            runCatching { wm.getWorkInfosForUniqueWork(NIGHT).get().any { it.state == WorkInfo.State.RUNNING } }.getOrDefault(false)
        wm.enqueueUniqueWork(
            NIGHT, if (nightRunning) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
            night(),
        ).result.get() // stored before the cleanup starts, which Android can stop
        status.log("Nacht nog niet op de Loop (wakker om ${wake!!.format(HHMM)}): opnieuw uitlezen om ${next.format(HHMM)}")
        return true
    }

    private fun phoneCopy(status: Status) = PhoneCopy({ kind, key ->
        if (kind == ScoreRows.KIND) SharedScores.get(applicationContext).let { s -> s.all()[LocalDate.parse(key)]?.let(s::tree) }
        else SharedLocal.get(applicationContext).data(kind, key)
    }, status::readAgain)

    /** One notification at each level of [BandBattery]. It goes away after a charge. */
    private fun warnBattery(status: Status, percent: Int) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        val warned = status.batteryWarned
        val level = BandBattery.level(percent, warned)
        if (!BandBattery.warn(level, warned)) {
            status.batteryWarned = level
            if (level == null) nm.cancel(BATTERY_NOTIFICATION)
            return
        }
        // Not shown yet, thus not stored: the next read tries again.
        if (BandBattery.quiet(LocalDateTime.now().toLocalTime()) || !nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel(BATTERY_CHANNEL, "Loop battery", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            applicationContext, 0, Intent(applicationContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        nm.notify(
            BATTERY_NOTIFICATION,
            Notification.Builder(applicationContext, BATTERY_CHANNEL)
                .setContentTitle(if (level == BandBattery.VERY_LOW) "Charge your Loop now" else "Charge your Loop soon")
                .setContentText("Battery $percent%. An empty Loop records nothing.")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
        status.batteryWarned = level
        status.log("Melding: batterij van de Loop $percent%")
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Sync", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(applicationContext, CHANNEL)
            .setContentTitle("Loop syncen")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
        return ForegroundInfo(42, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    companion object {
        private const val CHANNEL = "sync"
        private const val BATTERY_CHANNEL = "loop_battery"
        /** 42: the sync, 43: the training. */
        private const val BATTERY_NOTIFICATION = 44
        private const val MODE = "mode"
        /** In the input of a periodic or night job that reads the band itself ([read]). */
        private const val READS = "reads"
        /** The tag of a job that [JobGuard] moved to a later time. */
        private const val LATER = "later"
        private const val MODE_PERIODIC = "periodic"
        private const val MODE_NOW = "now"
        private const val MODE_FORCED = "forced"
        private const val MODE_UPLOAD = "upload"
        /** A read for a night that the band did not give yet ([NightWait]). */
        private const val MODE_NIGHT = "night"
        private const val NIGHT = "night"
        private val HHMM = DateTimeFormatter.ofPattern("HH:mm")
        /** The background interval. Also in the app text and the docs. */
        const val SYNC_HOURS = 2L
        /** The periodic job does not read the band when a good read is younger than this (app open, return). */
        private const val PERIODIC_GAP_MIN = 60L
        /** Minimum time between two reads that the app or a return of the band starts; a tap has no minimum. */
        private const val NOW_GAP_MIN = 10L
        /** Retries after a failed read (connection dropped, band busy); not when the band was not near. */
        private const val BAND_RETRIES = 2
        private const val BAND_BACKOFF_MIN = 5L
        /** Retries of an upload, from 1 minute up to approximately 4 hours apart, only with a network. */
        private const val UPLOAD_RETRIES = 8
        private const val UPLOAD_BACKOFF_MIN = 1L
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        /** True while a sync runs in this process, for the screen. */
        val running = MutableStateFlow(false)
        internal val readLock = Mutex()

        /**
         * UPDATE, not KEEP: an app update changes the planned job, without a new start time. No network needed:
         * the band can be read offline, and the upload job waits for the network. Not on a low phone battery:
         * the band keeps its data, and opening the app still reads it.
         */
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("periodic", ExistingPeriodicWorkPolicy.UPDATE, periodic())
        }

        private val batteryNotLow = Constraints.Builder().setRequiresBatteryNotLow(true).build()

        internal fun periodic() = PeriodicWorkRequestBuilder<SyncWorker>(SYNC_HOURS, TimeUnit.HOURS)
            .setConstraints(batteryNotLow).build()

        internal fun night() = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(NightWait.RETRY_MIN, TimeUnit.MINUTES)
            .setConstraints(batteryNotLow)
            .setInputData(workDataOf(MODE to MODE_NIGHT))
            .build()

        /**
         * The job that reads the band for the periodic or the night job. It must have no battery constraint: it
         * runs in the foreground, and there WorkManager examines the constraint itself, with a different rule than
         * Android. When a phone starts on the charger with 15% or less, Android starts the job, WorkManager stops
         * it, and Android starts it again at once.
         */
        internal fun read(mode: String) = OneTimeWorkRequestBuilder<SyncWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BAND_BACKOFF_MIN, TimeUnit.MINUTES)
            .setInputData(workDataOf(MODE to mode, READS to true))
            .build()

        /** KEEP: a read of this kind that runs or waits for its retry is enough. */
        private suspend fun enqueueRead(ctx: Context, mode: String) {
            WorkManager.getInstance(ctx).enqueueUniqueWork("$mode-read", ExistingWorkPolicy.KEEP, read(mode)).await() // stored before this job ends
        }

        /**
         * The start that [JobGuard] refused, after the window. Thus no read and no upload is lost. [fromLater]: a
         * later job plans the next one. It still runs, thus KEEP would drop the new job.
         */
        private suspend fun enqueueLater(ctx: Context, mode: String, fromLater: Boolean) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "$mode-later", if (fromLater) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .setInitialDelay(JobGuard.WINDOW_MIN, TimeUnit.MINUTES)
                    .apply { if (mode == MODE_UPLOAD) setConstraints(online) }
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BAND_BACKOFF_MIN, TimeUnit.MINUTES)
                    .setInputData(workDataOf(MODE to mode, READS to true))
                    .addTag(LATER)
                    .build(),
            ).await()
        }

        /** One upload at a time: a log upload and a band sync may run side by side. */
        private val uploadLock = Mutex()

        /**
         * Read the band now. [replace]: a tap on the screen or the end of a training; it restarts a pending retry
         * and reads also when the last read is recent. Without it (app opened, band came back), a running sync
         * stays and a read of the last [NOW_GAP_MIN] minutes is enough.
         */
        fun runNow(ctx: Context, replace: Boolean = false) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "now", if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BAND_BACKOFF_MIN, TimeUnit.MINUTES)
                    .setInputData(workDataOf(MODE to if (replace) MODE_FORCED else MODE_NOW))
                    .build(),
            )
        }

        @Volatile
        private var lastLogSend = 0L

        /**
         * Upload the state and logs (and anything else waiting) without touching the band. At most every two
         * minutes: the wizard calls this after every connection attempt.
         */
        fun sendLogs(ctx: Context) {
            val now = SystemClock.elapsedRealtime()
            if (lastLogSend != 0L && now - lastLogSend < 120_000) return
            lastLogSend = now
            enqueueUpload(ctx)
        }

        /** Upload the outbox when there is a network; retry with a longer wait each time. Never reads the band. */
        private fun enqueueUpload(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "upload", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setConstraints(online)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, UPLOAD_BACKOFF_MIN, TimeUnit.MINUTES)
                    .setInputData(workDataOf(MODE to MODE_UPLOAD))
                    .build(),
            )
        }
    }
}

/**
 * Android wakes this when the associated band appears or disappears. While the band is near, it does so every
 * ~10 seconds (see [Presence]). Only a return after a real absence starts a read.
 */
class PresenceService : PolarCompanionDeviceServiceBase() {
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        super.onDeviceAppeared(associationInfo)
        val status = Status(this)
        val now = Instant.now()
        val back = Presence.readOnReturn(status.presenceAppeared, status.presenceDisappeared, instant(status.lastAttempt), now)
        status.presenceAppeared = now
        // During a training the app holds the band itself.
        if (TrainingState.running.value) return
        if (back) {
            status.log("Loop is terug in de buurt: uitlezen")
            SyncWorker.runNow(this)
        }
    }

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        super.onDeviceDisappeared(associationInfo)
        val status = Status(this)
        status.presenceDisappeared = Presence.disappearedAt(status.presenceAppeared, status.presenceDisappeared, Instant.now())
    }
}
