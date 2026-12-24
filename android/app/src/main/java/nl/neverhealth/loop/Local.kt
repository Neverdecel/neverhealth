package nl.neverhealth.loop

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.io.File
import java.time.Instant
import java.time.LocalDate

/**
 * The band data of the last [KEEP_DAYS] days, readable on the phone for the screens. Same layout and
 * envelope as the laptop's raw store (`<dir>/<kind>/<key>.json`), so the laptop can render the screens
 * from its own `data/raw`. Lives in the app's private storage only; the bucket gets the encrypted copy.
 */
class LocalStore(val dir: File, private val today: () -> LocalDate = { LocalDate.now() }) {
    private fun file(kind: String, key: String) = File(File(dir, kind), Records.safeKey(key) + ".json")

    @Synchronized
    fun put(kind: String, key: String, source: String, data: Any) {
        val now = Instant.now().toString()
        val target = file(kind, key)
        target.parentFile?.mkdirs()
        val tmp = File(target.path + ".tmp")
        tmp.writeBytes(Records.envelope(kind, Records.safeKey(key), source, now, now, Records.gson.toJsonTree(data)))
        tmp.renameTo(target)
    }

    /** The `data` part of a record, or null. */
    fun data(kind: String, key: String): JsonElement? {
        val f = file(kind, key)
        if (!f.exists()) return null
        return runCatching { JsonParser.parseString(f.readText()).asJsonObject.get("data") }.getOrNull()
    }

    /** A reader of the whole record, for a record that is too large to parse at one time (ble_ppi247). */
    fun reader(kind: String, key: String): java.io.Reader? = file(kind, key).takeIf { it.exists() }?.bufferedReader()

    fun keys(kind: String): List<String> =
        File(dir, kind).list()?.filter { it.endsWith(".json") }?.map { it.removeSuffix(".json") }?.sorted().orEmpty()

    fun isEmpty(): Boolean = dir.listFiles()?.none { it.isDirectory && !it.list().isNullOrEmpty() } ?: true

    /** Delete records whose key starts with a date older than [keepDays] days. */
    @Synchronized
    fun prune(keepDays: Long = KEEP_DAYS) {
        val cutoff = today().minusDays(keepDays).toString()
        for (kind in dir.listFiles().orEmpty()) {
            for (f in kind.listFiles().orEmpty()) {
                val date = f.name.take(10)
                if (DATE.matches(date) && date < cutoff) f.delete()
            }
        }
    }

    companion object {
        const val KEEP_DAYS = 30L
        private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
    }
}

/** One local store per process, shared by the screens and the sync worker. */
object SharedLocal {
    @Volatile
    private var instance: LocalStore? = null

    fun get(ctx: Context): LocalStore = instance ?: synchronized(this) {
        instance ?: LocalStore(File(ctx.applicationContext.filesDir, "local")).also { instance = it }
    }
}
