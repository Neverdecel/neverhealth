package nl.neverhealth.loop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Throw [e] again when this job is stopped. Android stops a job (a constraint, a replaced job), and the calls of the
 * Polar SDK are suspend functions: after the stop, each one throws a [CancellationException]. Without this, a read
 * counts each stop as an error of the band and goes on with the next day. A [CancellationException] from inside the
 * SDK while the job runs stays an error like the others.
 */
suspend fun rethrowIfStopped(e: Throwable) {
    if (e is CancellationException) currentCoroutineContext().ensureActive()
}

/** [runCatching] for calls to the band: a stop of this job goes through ([rethrowIfStopped]). */
suspend inline fun <T> catching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: Throwable) {
        rethrowIfStopped(e)
        Result.failure(e)
    }
