package nl.neverhealth.loop

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import java.time.Duration

/**
 * The safety limit on the starts of a job. WorkManager can start a stopped job again at once, without a wait. Thus
 * a cause that stops each start makes a loop (docs/phone-app.md, "A job that Android stops again and again").
 * Only the starts without a normal end count: a stop by Android, or the end of the process. Each kind of job has
 * its own count, thus a loop of one kind does not hold the other kinds.
 */
object JobGuard {
    const val MAX_STARTS = 5
    const val WINDOW_MIN = 10L
    private val WINDOW_MS = Duration.ofMinutes(WINDOW_MIN).toMillis()

    /**
     * Runs [work], or [refused] after too many starts without a normal end. [always]: a start by the user, never
     * refused. [stopped]: Android stopped the job. Work that blocks can still return after a stop: that is not a
     * normal end.
     */
    suspend fun <T> limited(
        ctx: Context, kind: String, always: Boolean, stopped: () -> Boolean, refused: suspend () -> T, work: suspend () -> T,
    ): T {
        if (!start(ctx, kind, always)) return refused()
        return work().also { if (!stopped()) ended(ctx, kind) }
    }

    /** Counts a start of [kind]. False: this start must wait. The count is on the disk: a new process keeps it. */
    @Synchronized
    fun start(ctx: Context, kind: String, always: Boolean = false, now: Long = System.currentTimeMillis()): Boolean {
        val before = prefs(ctx).getString(kind, null).orEmpty().split(",").mapNotNull(String::toLongOrNull)
        val recent = before.filter { it in (now - WINDOW_MS + 1)..now } // a time after now: the clock changed
        if (recent.size >= MAX_STARTS && !always) return false // a refused start does not count
        prefs(ctx).edit().putString(kind, (recent + now).takeLast(MAX_STARTS).joinToString(",")).commit()
        return true
    }

    /** A normal end of [kind]: the count starts again. */
    @Synchronized
    fun ended(ctx: Context, kind: String) {
        prefs(ctx).edit().remove(kind).commit()
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("job_starts", Context.MODE_PRIVATE)
}

/** The battery of the phone and the time since its start, for the app log and the state. */
data class PhonePower(val percent: Int?, val plugged: Boolean, val upMinutes: Long) {
    override fun toString() = "telefoon ${percent ?: "?"}% ${if (plugged) "aan de lader" else "zonder lader"}, $upMinutes min aan"

    companion object {
        fun of(ctx: Context): PhonePower {
            val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            return PhonePower(
                if (level >= 0 && scale > 0) level * 100 / scale else null,
                (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
                SystemClock.elapsedRealtime() / 60_000,
            )
        }
    }
}
