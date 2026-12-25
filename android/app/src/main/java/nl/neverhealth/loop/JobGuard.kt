package nl.neverhealth.loop

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import java.time.Duration

/**
 * The safety limit on the starts of a job. WorkManager starts a stopped job again at once, without a wait. Thus
 * a cause that stops each start makes a loop (docs/phone-app.md, "A job that Android stops again and again").
 * Each kind of job has its own count, thus a loop of one kind does not hold the other kinds.
 */
object JobGuard {
    const val MAX_STARTS = 5
    const val WINDOW_MIN = 10L
    private val WINDOW_MS = Duration.ofMinutes(WINDOW_MIN).toMillis()

    /** The starts to keep, with [now], or null: too many starts in the window. A refused start does not count. */
    fun starts(before: List<Long>, now: Long): List<Long>? {
        val recent = before.filter { it in (now - WINDOW_MS + 1)..now } // a time after now: the clock changed
        return if (recent.size >= MAX_STARTS) null else recent + now
    }

    /** Counts a start of [kind]. False: this start must wait. The count is on the disk: a new process keeps it. */
    @Synchronized
    fun start(ctx: Context, kind: String, now: Long = System.currentTimeMillis()): Boolean {
        val prefs = ctx.getSharedPreferences("job_starts", Context.MODE_PRIVATE)
        val before = prefs.getString(kind, null).orEmpty().split(",").mapNotNull(String::toLongOrNull)
        val kept = starts(before, now) ?: return false
        prefs.edit().putString(kind, kept.joinToString(",")).commit()
        return true
    }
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
