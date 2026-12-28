package nl.neverhealth.loop

import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * Which records are in a good backup at [place], for the cleanup of the band (docs/phone-app.md, "Clean the band"). A deletion
 * on the band is permanent, and a place on the internet can give the app a local copy before its upload is complete. Thus one
 * backup proves nothing: a record is safe when the same bytes were in at least [TIMES] good backups, and the first of them
 * is [WAIT_HOURS] hours old. The last good backup must be recent: then the place still operates.
 */
class BackupProof(private val file: File, private val place: String, private val disk: Disk = Disk()) {
    private data class Entry(val since: Long = 0, val times: Int = 0)
    private data class Data(val place: String = "", val last: Long = 0, val records: Map<String, Entry> = emptyMap())

    /** A damaged file proves nothing. Throws [NotRead]. */
    private val data: Data by lazy {
        val stored = if (!disk.exists(file)) null else
            readOrDamaged { disk.read(file).bufferedReader().use { Records.gson.fromJson(it, Data::class.java)!! } }.getOrNull()
        stored?.takeIf { it.place == place } ?: Data(place)
    }

    /** A backup that started at [at] is good. [records]: the names of [id] of all its records. */
    fun good(at: Instant, records: Set<String>) {
        val now = at.toEpochMilli()
        val new = Data(place, now, records.associateWith { id ->
            // A first time in the future comes from a clock that was wrong: start again.
            data.records[id]?.takeIf { it.since <= now }?.let { Entry(it.since, it.times + 1) } ?: Entry(now, 1)
        })
        disk.replace(file) { it.write(Records.gson.toJson(new).toByteArray()) }
    }

    fun recent(now: Instant): Boolean = Instant.ofEpochMilli(data.last).let { !it.isAfter(now) && Duration.between(it, now).toHours() < Backup.LATE_HOURS }

    fun holds(kind: String, key: String, gz: ByteArray, now: Instant): Boolean {
        val e = data.records[id(kind, key, gz)] ?: return false
        return recent(now) && e.times >= TIMES && Duration.between(Instant.ofEpochMilli(e.since), now).toHours() >= WAIT_HOURS
    }

    companion object {
        const val TIMES = 2
        const val WAIT_HOURS = 24L

        /** A record with its exact content. */
        fun id(kind: String, key: String, gz: ByteArray) = "$kind/$key/${sha256Hex(gz)}"
    }
}
