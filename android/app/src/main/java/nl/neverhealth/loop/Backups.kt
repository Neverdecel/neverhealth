package nl.neverhealth.loop

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.TimeUnit

/** A document that the user chose with the file screen of Android. */
class UriPlace(private val ctx: Context, private val uri: Uri) : BackupPlace {
    // "wt": without the t, the end of a longer file before it would stay.
    override fun write(): OutputStream = ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("de plek geeft geen bestand")
    override fun read(): InputStream = ctx.contentResolver.openInputStream(uri) ?: throw IOException("de plek geeft geen bestand")
}

/**
 * The place, the key and the last result of the backup. The key is here in the private storage of the app, next to the data
 * that it protects. The app never stores the password.
 */
class BackupState(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("backup", Context.MODE_PRIVATE)

    val uri: Uri? get() = prefs.getString("uri", null)?.let(Uri::parse)
    val name: String get() = prefs.getString("name", null) ?: "neverhealth backup"
    val key: BackupKey?
        get() = runCatching {
            BackupKey(bytes("key"), bytes("salt"), prefs.getInt("ops", 0), prefs.getInt("mem", 0))
        }.getOrNull()

    private fun bytes(name: String) = Base64.getDecoder().decode(prefs.getString(name, null)!!)

    /** The last backup that the app read back in full. */
    val last: Instant? get() = prefs.getLong("last", 0).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
    val size: Long get() = prefs.getLong("size", 0)
    val failure: String? get() = prefs.getString("failure", null)
    val gone: Boolean get() = prefs.getBoolean("gone", false)

    /** A new place with a new key: nothing of the place before it stays. On the disk when this returns. */
    fun choose(uri: Uri, name: String, key: BackupKey) = write {
        val b64 = Base64.getEncoder()
        clear().putString("uri", "$uri").putString("name", name).putString("key", b64.encodeToString(key.key))
            .putString("salt", b64.encodeToString(key.salt)).putInt("ops", key.ops).putInt("mem", key.memKib)
    }

    fun good(at: Instant, size: Long) = write { putLong("last", at.toEpochMilli()).putLong("size", size).remove("failure").remove("gone") }

    fun failed(why: String, gone: Boolean) = write { putString("failure", why).putBoolean("gone", gone) }

    private fun write(change: android.content.SharedPreferences.Editor.() -> Unit) {
        if (!prefs.edit().apply(change).commit()) throw IOException("Kan de instellingen van de back-up niet schrijven")
    }
}

/** Makes and takes in backup files on Android. The work itself is in [Backup]. */
object Backups {
    /** The progress of a backup that runs, from 0 to 1; null: none. */
    val saving = MutableStateFlow<Float?>(null)
    val importing = MutableStateFlow<ImportView>(ImportView.None)
    /** Counts the backups that came in: the screens then load the data again. */
    val imports = MutableStateFlow(0)

    /** Not the scope of a screen: a turn of the phone must not stop an import. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val crypto by lazy { BackupCrypto(LazySodiumAndroid(SodiumAndroid())) }

    private fun backup(ctx: Context): Backup {
        val files = ctx.applicationContext.filesDir
        return Backup(SharedLocal.get(ctx), SharedScores.get(ctx), File(files, "body"), File(files, "notes"), File(files, "backup"), crypto, log = Status(ctx)::log)
    }

    /** The provider of the phone itself: no network, and the file is lost with the phone. */
    fun onPhone(uri: Uri?) = uri?.authority in setOf("com.android.externalstorage.documents", "com.android.providers.downloads.documents")

    fun nameOf(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /**
     * The user chose an existing file in place of a new one. It can be the backup of an earlier phone, thus the app never
     * writes to it. A place on the internet can refuse to read a file that it just made: then the size tells it.
     */
    fun taken(ctx: Context, uri: Uri): Boolean = try {
        UriPlace(ctx, uri).read().use { it.read() >= 0 }
    } catch (e: IOException) {
        if (sizeOf(ctx, uri) != 0L) throw e
        false
    }

    private fun sizeOf(ctx: Context, uri: Uri): Long? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
    }.getOrNull()

    /** Remove the empty file of a choice that the user did not complete. */
    fun discard(ctx: Context, uri: Uri) {
        runCatching { if (!taken(ctx, uri)) DocumentsContract.deleteDocument(ctx.contentResolver, uri) }
    }

    /** Keep the backup at [uri], from now on. Makes the key, thus not on the main thread. */
    suspend fun start(ctx: Context, uri: Uri, password: String) = withContext(Dispatchers.IO) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        ctx.contentResolver.takePersistableUriPermission(uri, flags)
        val state = BackupState(ctx)
        val before = state.uri
        state.choose(uri, nameOf(ctx, uri) ?: "neverhealth backup", crypto.key(password))
        if (before != null && before != uri) runCatching { ctx.contentResolver.releasePersistableUriPermission(before, flags) }
        Status(ctx).log("Back-up: nieuwe plek gekozen")
        BackupWorker.schedule(ctx)
        BackupWorker.runNow(ctx)
    }

    private fun proof(ctx: Context, uri: Uri) = BackupProof(File(ctx.applicationContext.filesDir, "backup_proof.json"), "$uri")

    /**
     * For the cleanup of the band. Null without a backup, and also for a file on the phone itself: the phone would then have
     * the only copies of a day.
     */
    fun safe(ctx: Context): BackupProof? = BackupState(ctx).run { uri?.takeIf { !gone && !onPhone(it) } }?.let { proof(ctx, it) }

    /** One backup. Returns false after a failure; the next job tries again. [stop] throws when Android stops the job. */
    fun save(ctx: Context, stop: () -> Unit): Boolean {
        val state = BackupState(ctx)
        val status = Status(ctx)
        val uri = state.uri ?: return true
        val key = state.key ?: return true
        val now = Instant.now()
        saving.value = 0f
        try {
            val saved = orNoMemory { backup(ctx).save(key, UriPlace(ctx, uri), BuildConfig.VERSION_NAME, now) { stop(); saving.value = it } }
            // The user can choose a new place while this runs.
            if (state.uri == uri) {
                state.good(now, saved.size)
                proof(ctx, uri).good(now, saved.records)
            }
            status.log("Back-up klaar en gecontroleerd: ${saved.size / 1000} kB")
            return true
        } catch (e: Exception) {
            if (e is CancellationException) throw e // Android stopped the job: no failure
            status.log("Back-up mislukt: ${e.javaClass.simpleName} ${e.message}")
            if (state.uri == uri) state.failed(if (e is NoSpace) "The phone has too little free space for the backup." else "The last backup did not work.", Backup.gone(e, known = nameOf(ctx, uri) != null))
            return false
        } finally {
            saving.value = null
        }
    }

    /** Take in the file at [uri]. The result goes to [importing]. One at a time. */
    fun load(ctx: Context, uri: Uri, password: String) {
        val app = ctx.applicationContext
        if (importing.value is ImportView.Running) return
        importing.value = ImportView.Running(null)
        scope.launch {
            val status = Status(app)
            importing.value = try {
                // The band read merges outside the store, thus never at the same time.
                val done = SyncWorker.readLock.withLock {
                    orNoMemory { backup(app).load(UriPlace(app, uri), password) { importing.value = ImportView.Running(it.takeIf { p -> p > 0 }) } }
                }
                runCatching {
                    Config.load(app)?.let { cfg ->
                        ScoreRows.update(SharedLocal.get(app), SharedScores.get(app), SharedOutbox.get(app, cfg), cfg.scoreBody(), done.last ?: LocalDate.now())
                    }
                }.onFailure { status.log("Scores na de import mislukt: ${it.javaClass.simpleName} ${it.message}") }
                ImportView.Done(done)
            } catch (e: Exception) {
                status.log("Back-up inlezen mislukt: ${e.javaClass.simpleName} ${e.message}")
                ImportView.Failed(ImportView.why(e), password = e is BadBackup.WrongPassword)
            }
            imports.value++
        }
    }
}

/**
 * Keeps the backup file up to date. A plain background job, not in the foreground: Android gives it 10 minutes. When that
 * is too short or the network is away, the next job tries again.
 */
class BackupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val now = NOW in tags
        JobGuard.limited(ctx, "backup", always = now && runAttemptCount == 0, stopped = { isStopped }, refused = { Result.success() }) {
            val state = BackupState(ctx)
            val metered = ctx.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
            if (now || Backup.due(state.last, Instant.now(), away = !Backups.onPhone(state.uri), metered = metered))
                Backups.save(ctx) { if (isStopped) throw CancellationException("Android stopte de taak") }
            Result.success()
        }
    }

    companion object {
        private const val NOW = "backup-now"
        private const val HOURS = 6L

        /** At each start of the app, and after a new place. Without a place, there is no job. */
        fun schedule(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            if (BackupState(ctx).uri == null) return
            wm.enqueueUniquePeriodicWork("backup", ExistingPeriodicWorkPolicy.UPDATE, PeriodicWorkRequestBuilder<BackupWorker>(HOURS, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build()).build())
        }

        /** The first backup at a new place, and "Try again". */
        fun runNow(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<BackupWorker>().addTag(NOW).build())
        }
    }
}
