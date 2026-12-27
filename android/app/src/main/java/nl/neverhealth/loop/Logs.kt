package nl.neverhealth.loop

import android.content.Context
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Log lines in one file per stream per day (`<stream>-<yyyy-mm-dd>.txt`). [capBytes] limits a day file:
 * past it, the oldest half of the file goes, so the newest lines (the ones a fault needs) stay.
 */
class DayLog(private val dir: File, private val clock: () -> LocalDateTime = LocalDateTime::now) {
    init {
        dir.mkdirs()
    }

    @Synchronized
    fun append(stream: String, line: String, capBytes: Long = Long.MAX_VALUE) {
        val now = clock()
        val file = file(stream, now.toLocalDate())
        if (file.length() >= capBytes) {
            val lines = file.readLines()
            val keep = lines.drop(lines.size / 2).filterNot { it.endsWith(DROPPED) }
            file.writeText("${now.format(TIME)} $DROPPED\n" + keep.joinToString("") { "$it\n" })
        }
        file.appendText("${now.format(TIME)} $line\n")
    }

    fun file(stream: String, date: LocalDate) = File(dir, "$stream-$date.txt")

    @Synchronized
    fun lines(stream: String, date: LocalDate): List<String> = file(stream, date).let { if (it.exists()) it.readLines() else emptyList() }

    /** Days that have a file for [stream], oldest first. */
    fun dates(stream: String): List<LocalDate> =
        (dir.listFiles() ?: emptyArray()).mapNotNull { f ->
            f.name.removePrefix("$stream-").removeSuffix(".txt").takeIf { f.name.startsWith("$stream-") }
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        }.sorted()

    /** Newest [n] lines of [stream] over the last two days, newest first. */
    fun tail(stream: String, n: Int): List<String> {
        val today = clock().toLocalDate()
        return (lines(stream, today.minusDays(1)) + lines(stream, today)).takeLast(n).reversed()
    }

    /** Delete day files older than [keepDays]. */
    @Synchronized
    fun prune(keepDays: Long) {
        val oldest = clock().toLocalDate().minusDays(keepDays)
        for (f in dir.listFiles() ?: emptyArray()) {
            val date = Regex("""-(\d{4}-\d{2}-\d{2})\.txt$""").find(f.name)?.groupValues?.get(1) ?: continue
            if (LocalDate.parse(date).isBefore(oldest)) f.delete()
        }
    }

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        const val DROPPED = "… oudere regels van vandaag weggelaten"
    }
}

/**
 * Limits equal lines: a loop must not fill the log. The first [FIRST] lines with the same key go to the log. After
 * that, only number 10, 100, 1000 and so on, with the count. The count of a key stops after [QUIET_MIN] minutes
 * without it. The key is the text, or a text without the numbers that change. The Loop screen reads its marks
 * from the log, thus these lines always go to it.
 */
class Repeats(private val clock: () -> LocalDateTime = LocalDateTime::now) {
    private class Seen(var count: Int, var last: LocalDateTime)

    private val seen = HashMap<String, Seen>()

    /** The line to write, or null. */
    @Synchronized
    fun line(text: String, key: String = text): String? {
        if (LoopState.isMark(text)) return text
        val now = clock()
        seen.values.removeAll { it.last.plusMinutes(QUIET_MIN).isBefore(now) || it.last.isAfter(now) }
        val s = seen.getOrPut(key) { Seen(0, now) }
        s.count++
        s.last = now
        return when {
            s.count <= FIRST -> text
            s.count.toString().trimEnd('0') == "1" -> "$text (al ${s.count} keer, herhalingen weggelaten)"
            else -> null
        }
    }

    companion object {
        const val FIRST = 5
        const val QUIET_MIN = 10L
    }
}

/** The app log as a text that the user can send: without the device ID, a Bluetooth address or a measured value. */
object LogShare {
    const val LINES = 600
    /** Android refuses a share of approximately 1 MB. */
    private const val MAX_CHARS = 100_000
    private val ADDRESS = Regex("""\b[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}\b""")
    /** The live data test writes heart rates and skin temperatures. */
    private const val MEASURED = "Live-test"

    fun text(head: String, lines: List<String>, deviceId: String?): String {
        val body = lines.filter { MEASURED !in it }.joinToString("\n").takeLast(MAX_CHARS)
        val clean = ADDRESS.replace(body, "<address>")
        return head + "\n" + if (deviceId.isNullOrBlank()) clean else clean.replace(deviceId, "<device>", ignoreCase = true)
    }
}

/**
 * The app's logs, under filesDir/logs, kept [KEEP_DAYS] days. `app`: what the app did (the live data test also writes heart rate and skin temperature).
 * `sdk`: the Polar SDK's own log, Bluetooth details. Both go to the bucket encrypted, for debugging on the
 * laptop (`neverhealth phone-log`).
 */
object Logs {
    const val APP = "app"
    const val SDK = "sdk"
    private const val KEEP_DAYS = 14L
    private const val SDK_CAP_BYTES = 2_000_000L

    lateinit var day: DayLog
        private set

    @Synchronized
    fun init(ctx: Context) {
        if (::day.isInitialized) return
        day = DayLog(File(ctx.filesDir, "logs"))
        day.prune(KEEP_DAYS)
        // The first versions kept one log.txt; keep its lines (the failure of a first attempt is in there).
        val old = File(ctx.filesDir, "log.txt")
        if (old.exists()) {
            old.readLines().forEach { day.append(APP, "(oud) $it") }
            old.delete()
        }
    }

    /** The app log of the last two days, for a user without a storage: they choose where it goes ([LogShare]). */
    fun share(version: String, deviceId: String?): String =
        LogShare.text("neverhealth $version, Android ${android.os.Build.VERSION.RELEASE}, ${android.os.Build.MODEL}", day.tail(APP, LogShare.LINES).reversed(), deviceId)

    private val repeats = Repeats()

    fun app(line: String, key: String = line) {
        repeats.line(line, key)?.let { day.append(APP, it) }
    }

    /** Each line of the SDK log. The read also needs it, because the SDK reports its read errors only here. */
    fun sdk(line: String) {
        SdkFaults.log(line)
        day.append(SDK, line, SDK_CAP_BYTES)
    }
}
