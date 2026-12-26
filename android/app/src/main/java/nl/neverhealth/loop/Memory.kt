package nl.neverhealth.loop

import java.io.IOException

/**
 * The app had too little memory for a record. That says nothing about the file: it is not damaged and not absent. As an
 * [IOException], it is an error of one day, and the other days go on (docs/phone-app.md, "Too little memory").
 */
class NoMemory : IOException("te weinig geheugen")

/** Gson hides an [OutOfMemoryError] as the cause of a JsonParseException. */
internal fun isNoMemory(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(10).any { it is OutOfMemoryError || it is NoMemory }

/** Run [block]; a lack of memory is a [NoMemory]. Each other exception goes through as it is. */
internal inline fun <T> orNoMemory(block: () -> T): T =
    try {
        block()
    } catch (e: Throwable) {
        throw if (isNoMemory(e)) NoMemory() else e
    }

/** As [runCatching], for a file that can be damaged. A lack of memory is no answer about the file: it is a [NoMemory]. */
internal inline fun <T> readOrDamaged(block: () -> T): Result<T> = runCatching(block).onFailure { if (isNoMemory(it)) throw NoMemory() }
