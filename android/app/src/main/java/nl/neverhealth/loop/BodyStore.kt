package nl.neverhealth.loop

import android.content.Context
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The changes of the body values that the user made in the app: one file for each change, never replaced. They are not in
 * the configuration, because the next `phone-setup` replaces that. They are also not in the [LocalStore]: that one
 * packs older dates away. A copy of each change goes to the bucket as its own object (docs/scores.md, "Body settings").
 */
class BodyStore(private val dir: File, private val disk: Disk = Disk(), private val log: (String) -> Unit = {}) {
    private fun files() = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }

    /** Null: the file is damaged. Too little memory or a disk error is a [NotRead]: that says nothing about the file. */
    private fun read(f: File): BodySetting? = readOrDamaged {
        Records.gson.fromJson(disk.read(f).use { String(it.readBytes()) }, BodySetting::class.java)!!
    }.onFailure { log("Lichaamsgegevens: een bestand is onleesbaar en telt niet mee. Het blijft staan") }.getOrNull()

    /** Throws [NotRead], as all functions that read the files: without one change, the scores would be wrong. */
    fun all(): List<BodySetting> = files().mapNotNull(::read)

    /** An unreadable file that the user did not see on the screen yet. */
    fun unseen(): Boolean = files().any { read(it) == null }

    /** Any unreadable file. While it is there, the app never asks for first values again: they would change all days. */
    fun damaged(): Boolean = unseen() || dir.listFiles { f -> f.name.endsWith(SEEN) }.orEmpty().isNotEmpty()

    /** The user saw the line on the screen and checked the values. The file stays, with a different name. */
    fun seen() = files().filter { read(it) == null }.forEach { it.renameTo(File(dir, it.name + SEEN)) }

    /**
     * Store [change] with effect from [today]. [first]: there is no body value yet, or the first ones are of
     * today ([Body.firstDay]). Then this one applies to all days.
     * [known]: all present changes, also of the laptop. The new one is always the last written one, also when a clock
     * was wrong. An error is an exception, and then nothing changed.
     */
    @Synchronized
    fun add(change: BodySetting, known: List<BodySetting>, first: Boolean, today: LocalDate = LocalDate.now(), now: Instant = Instant.now()): BodySetting {
        val last = (known + all()).maxOfOrNull { it.writtenAt() } ?: Instant.MIN
        val written = maxOf(now, if (last == Instant.MIN) now else last.plusMillis(1)).truncatedTo(ChronoUnit.MILLIS)
            .let { if (it <= last) it.plusMillis(1) else it }
        // After a flight to the west, the last change can start tomorrow. Without this, it would win again tomorrow.
        val from = if (first) Body.OLDEST else (known + all()).map { it.from }.filter { it <= "${today.plusDays(1)}" }.plus("$today").max()
        val out = change.copy(from = from, written = written.toString())
        dir.mkdirs()
        disk.replace(File(dir, key(out) + ".json")) { it.write(Records.gson.toJson(out).toByteArray()) }
        runCatching { disk.syncDir(dir) }
        log("Lichaamsgegevens gewijzigd in de app") // never a value
        return out
    }

    /**
     * Store the [change] that the user made on the screen, and queue it for the bucket. When only the queue fails, the
     * change is safe, and the next start of the app queues it.
     */
    fun save(cfg: Config, change: BodySetting, today: LocalDate = LocalDate.now(), now: Instant = Instant.now(), outbox: () -> Outbox) {
        val present = cfg.bodyNow(today)
        add(change, cfg.settings(), first = present.first || present.firstDay, today, now)
        // The change is safe now. When this fails, the line stays on the screen until the next save.
        runCatching { seen() }.onFailure { log("Lichaamsgegevens: controle na het opslaan mislukt: ${it.javaClass.simpleName}") }
        runCatching { queue(outbox()) }.onFailure { log("Lichaamsgegevens nog niet klaar voor de upload: ${it.javaClass.simpleName}") }
    }

    /**
     * Queue each change for the bucket. The outbox skips what it already has, thus a call at each start of the app costs
     * nothing. It repairs a change that did not get to the outbox, or whose waiting file was damaged.
     */
    fun queue(outbox: Outbox) = all().forEach { outbox.record(KIND, key(it), SOURCE, it) }

    /** Date and time: each change has its own name, thus no object replaces a different one. */
    private fun key(s: BodySetting) = Records.safeKey(s.written!!)

    companion object {
        private const val SEEN = ".damaged"
        const val KIND = "_phone_body"
        const val SOURCE = "neverhealth-app"

        /** [App] calls this at each start: see [queue]. */
        fun queueAtStart(ctx: Context) {
            val cfg = Config.load(ctx)?.takeIf { !it.app.isNullOrEmpty() } ?: return
            of(ctx).queue(SharedOutbox.get(ctx, cfg))
        }

        fun of(ctx: Context, disk: Disk = Disk()) = BodyStore(File(ctx.filesDir, "body"), disk, log = Status(ctx)::log)
    }
}
