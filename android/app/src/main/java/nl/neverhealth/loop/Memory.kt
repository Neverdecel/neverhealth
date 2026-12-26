package nl.neverhealth.loop

import com.google.gson.stream.MalformedJsonException
import java.io.CharConversionException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.zip.ZipException

/**
 * The app could not read a file at this moment. That says nothing about the file: it is not damaged and not absent. As an
 * [IOException], it is an error of one day, and the other days go on (docs/phone-app.md, "Too little memory, or a disk
 * error").
 */
sealed class NotRead(why: String, cause: Throwable? = null) : IOException(why, cause)

/** The app had too little memory for a record. */
class NoMemory : NotRead("te weinig geheugen")

/** The storage of the phone gave an error. */
class DiskError(cause: Throwable) : NotRead("leesfout van de telefoonopslag (${cause.message})", cause)

/** The causes of an error, the error itself first. Gson hides an [OutOfMemoryError] or an [IOException] in its own exception. */
private fun causes(e: Throwable): Sequence<Throwable> = generateSequence(e) { it.cause }.take(10)

internal fun isNoMemory(e: Throwable): Boolean = causes(e).any { it is OutOfMemoryError || it is NoMemory }

/** These [IOException]s tell about the content of a file, or that it is not there ([Disk.read]). Each other one is an error of the disk. */
private fun aboutTheFile(e: Throwable): Boolean =
    e is MalformedJsonException || e is EOFException || e is ZipException || e is CharacterCodingException ||
        e is CharConversionException || e is FileNotFoundException

/** The [NotRead] that [e] means, or null when [e] tells about the file. */
internal fun notRead(e: Throwable): NotRead? = when {
    isNoMemory(e) -> NoMemory()
    else -> causes(e).firstOrNull { it is IOException }?.let { it as? NotRead ?: if (aboutTheFile(it)) null else DiskError(it) }
}

/** Run [block]; a lack of memory is a [NoMemory]. Each other exception goes through as it is. */
internal inline fun <T> orNoMemory(block: () -> T): T =
    try {
        block()
    } catch (e: Throwable) {
        throw if (isNoMemory(e)) NoMemory() else e
    }

/** As [runCatching], for a file that can be damaged. A lack of memory or a disk error is no answer about the file: it is a [NotRead]. */
internal inline fun <T> readOrDamaged(block: () -> T): Result<T> = runCatching(block).onFailure { e -> notRead(e)?.let { throw it } }
