package nl.neverhealth.loop

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The live connection to the band while the app is in front (docs/phone-app.md, "Live data"). [start] in
 * onStart of the activity, [stop] in onStop. A read of the band or a training goes first: the stream pauses
 * and starts again after it (see [Loop.live]).
 */
object LiveBand {
    val raw = MutableStateFlow(LiveRaw())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    /** The app is in front and shows the live data. */
    val wanted: Boolean get() = job?.isActive == true

    @Synchronized
    fun start(ctx: Context) {
        if (job?.isActive == true) return
        val status = Status(ctx)
        val cfg = try {
            Config.load(ctx) ?: return
        } catch (e: NoMemory) { // the next return to the app tries again
            status.log("Live hartslag niet gestart: ${e.message}")
            return
        }
        Loop.init(ctx)
        raw.value = LiveRaw(LivePhase.CONNECTING)
        job = scope.launch {
            Loop.live(
                cfg.deviceId,
                onHr = { bpm -> raw.update { it.copy(hr = bpm, hrAtMs = SystemClock.elapsedRealtime()) } },
                onSkin = { c -> raw.update { it.copy(skinC = c, skinAtMs = SystemClock.elapsedRealtime()) } },
                onPhase = { p -> raw.update { it.copy(phase = p) } },
                log = status::log,
            )
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        raw.value = LiveRaw()
    }
}
