package nl.neverhealth.loop

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.work.WorkManager
import java.io.File
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * What the laptop needs to debug the app, as outbox records (so: encrypted, like everything else):
 * `_phone_state/<date>` a snapshot of the app and phone state (last one of the day wins),
 * `_phone_log/<date>` and `_phone_sdklog/<date>` the day logs. Never the R2 token.
 */
object Diagnostics {
    private const val SOURCE = "neverhealth-app"
    /** The unique jobs of [SyncWorker]. A "-later" job is a start that [JobGuard] moved. */
    internal val JOBS = listOf("periodic", "periodic-read", "night", "night-read", "now", "upload") +
        listOf("periodic", "night", "now", "forced", "upload").map { "$it-later" }
    private val STREAMS = listOf(Logs.APP to "_phone_log", Logs.SDK to "_phone_sdklog")

    fun record(ctx: Context, outbox: Outbox, cfg: Config) {
        outbox.record("_phone_state", LocalDate.now().toString(), SOURCE, snapshot(ctx, cfg))
        // Only day files that grew since the last time; the outbox would skip them anyway, but reading and
        // hashing two weeks of Bluetooth log every sync is waste.
        val seen = ctx.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
        for ((stream, kind) in STREAMS) {
            for (date in Logs.day.dates(stream)) {
                val file = Logs.day.file(stream, date)
                val size = file.length()
                if (seen.getLong(file.name, -1) == size) continue
                outbox.record(kind, date.toString(), SOURCE, mapOf("date" to date.toString(), "lines" to Logs.day.lines(stream, date)))
                seen.edit().putLong(file.name, size).apply()
            }
        }
    }

    fun snapshot(ctx: Context, cfg: Config): Map<String, Any?> {
        val setup = Setup(ctx)
        val status = Status(ctx)
        val pm = ctx.packageManager
        val app = pm.getPackageInfo(ctx.packageName, 0)
        val flow = runCatching { pm.getPackageInfo(Setup.FLOW_PACKAGE, 0) }.getOrNull()
        val power = ctx.getSystemService(PowerManager::class.java)
        val activity = ctx.getSystemService(ActivityManager::class.java)
        val usage = ctx.getSystemService(UsageStatsManager::class.java)
        val phone = PhonePower.of(ctx)
        return obj(
            "taken_at" to Instant.now().toString(),
            "timezone" to ZoneId.systemDefault().id,
            "app" to obj(
                "version" to app.versionName,
                "installed_at" to Instant.ofEpochMilli(app.lastUpdateTime).toString(),
                "sdk" to Loop.SDK,
            ),
            "phone" to obj(
                "model" to Build.MODEL,
                "android" to Build.VERSION.RELEASE,
                "api" to Build.VERSION.SDK_INT,
                "security_patch" to Build.VERSION.SECURITY_PATCH,
                "battery" to phone.percent,
                "plugged" to phone.plugged,
                "up_minutes" to phone.upMinutes,
            ),
            "config" to obj(
                "endpoint_host" to runCatching { URI(cfg.endpoint).host }.getOrNull(),
                "bucket" to cfg.bucket,
                "device_id" to cfg.deviceId,
                "has_ftu_data" to (cfg.ftu != null),
            ),
            "setup" to obj(
                "intro_seen" to setup.introSeen,
                "probe_ok" to setup.probeOk,
                "probe_summary" to setup.probeSummary,
                "ftu_needed" to setup.ftuNeeded,
                "background_skipped" to setup.backgroundSkipped,
                "finished" to setup.finished,
                "address" to setup.address,
            ),
            "status" to obj(
                "last_result" to status.lastResult,
                "last_loop_sync" to status.lastLoopSync,
                "last_summary" to status.lastSummary,
                "last_synced_date" to status.lastSyncedDate?.toString(),
                "last_complete_read" to status.lastCompleteRead?.toString(),
                "last_attempt" to status.lastAttempt,
                "presence" to obj(
                    "appeared" to status.presenceAppeared?.toString(),
                    "disappeared" to status.presenceDisappeared?.toString(),
                ),
                "band_storage" to status.bandStorage?.let { obj("free" to it.first, "total" to it.second) },
                "band_battery" to status.bandBattery,
                "band_firmware" to status.bandFirmware?.state(),
            ),
            "checks" to obj(
                "bluetooth_permission" to setup.bluetoothPermission(),
                "notification_permission" to setup.notificationPermission(),
                "bluetooth_on" to setup.bluetoothOn(),
                "battery_unrestricted" to setup.batteryUnrestricted(),
                "background_restricted" to activity.isBackgroundRestricted,
                "standby_bucket" to bucketName(usage.appStandbyBucket),
                "power_save" to power.isPowerSaveMode,
                "device_idle" to power.isDeviceIdleMode,
                "flow_installed" to (flow != null),
                "flow_version" to flow?.versionName,
                "paired_loop" to setup.pairedLoop(cfg.deviceId)?.let { obj("name" to it.name, "address" to it.address) },
                "associated" to setup.associated(),
                "associations" to runCatching { Loop.api.getAssociatedDeviceAddresses() }.getOrDefault(emptyList()),
            ),
            "loop" to obj(
                "connected" to Loop.connected.value,
                "ready" to Loop.ready.value.map { it.name }.sorted(),
                "battery" to Loop.battery.value,
                "address" to Loop.address.value,
            ),
            "outbox_pending" to (File(ctx.filesDir, "outbox/pending").listFiles()?.size ?: 0),
            // Records per kind on the phone, for the screens (LocalStore): the oldest and newest key.
            "local" to SharedLocal.get(ctx).let { store ->
                store.dir.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.associate { dir ->
                    val keys = store.keys(dir.name)
                    dir.name to obj("count" to keys.size, "first" to keys.firstOrNull(), "last" to keys.lastOrNull())
                }
            },
            "work" to JOBS.associateWith { name ->
                runCatching {
                    WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(name).get().map {
                        obj(
                            "state" to it.state.name,
                            "attempts" to it.runAttemptCount,
                            "next_run" to it.nextScheduleTimeMillis.takeIf { t -> t in 1 until Long.MAX_VALUE }
                                ?.let { t -> Instant.ofEpochMilli(t).toString() },
                            "stop_reason" to it.stopReason,
                        )
                    }
                }.getOrElse { listOf(obj("error" to it.message)) }
            },
            // Why Android ended the app's process lately: crashes, ANRs, kills for memory or background limits.
            "exits" to runCatching {
                activity.getHistoricalProcessExitReasons(ctx.packageName, 0, 10).map {
                    obj(
                        "at" to Instant.ofEpochMilli(it.timestamp).toString(),
                        "reason" to exitName(it.reason),
                        "description" to it.description,
                        "importance" to it.importance,
                        // Android keeps the threads of an ANR. The main thread tells what blocked the screen.
                        "main_thread" to if (it.reason != ApplicationExitInfo.REASON_ANR) null
                        else runCatching { it.traceInputStream?.bufferedReader()?.useLines(::mainThread) }.getOrNull(),
                    )
                }
            }.getOrDefault(emptyList()),
        )
    }

    /** The stack of the main thread from the trace of an ANR: code names only, no data. */
    internal fun mainThread(trace: Sequence<String>): List<String> =
        trace.dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }
            .filter { it.trimStart().let { l -> l.startsWith("at ") || l.startsWith("native:") || l.startsWith("- ") } }
            .take(40).map(String::trim).toList()

    /** A JSON object with keys in this order; explicit types keep Kotlin's inference out of the nesting. */
    private fun obj(vararg pairs: Pair<String, Any?>): Map<String, Any?> = linkedMapOf(*pairs)

    private fun bucketName(bucket: Int) = when (bucket) {
        UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "active"
        UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "working_set"
        UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "frequent"
        UsageStatsManager.STANDBY_BUCKET_RARE -> "rare"
        UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> "restricted"
        else -> bucket.toString()
    }

    private fun exitName(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package_state_change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated"
        else -> reason.toString()
    }
}
