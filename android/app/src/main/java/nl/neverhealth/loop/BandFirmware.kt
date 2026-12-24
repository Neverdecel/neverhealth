package nl.neverhealth.loop

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The firmware version of the band, and when the app read it (docs/phone-app.md, "The firmware version of the band").
 * No SDK classes here, so the unit tests can run it.
 */
data class BandFirmware(val version: String, val readAt: LocalDateTime) {
    /** For the preferences: see [stored]. */
    override fun toString() = "$version|$readAt"

    /** For the Loop screen. */
    fun line(): String = "Firmware $version · read ${readAt.format(DAY)}"

    /** For the phone state ([Diagnostics]). */
    fun state(): Map<String, String> = linkedMapOf("version" to version, "read_at" to "$readAt")

    companion object {
        /** `PbDeviceInfo`. The update check of the SDK reads the version from the same file. */
        const val PATH = "/DEVICE.BPB"
        private const val MAX_MS = 5_000L
        private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.UK)

        /**
         * One small file, after the data of the read. Never throws: a failure gives null and a line in the log. This
         * includes a stop of the job by Android: the data is complete at this point, and must still count. Thus not
         * [catching]. The log gets only the class of an error: the file and the errors of the SDK can name the band.
         */
        suspend fun read(log: (String) -> Unit, maxMs: Long = MAX_MS, get: suspend () -> ByteArray): BandFirmware? {
            val problem = try {
                val file = withTimeoutOrNull(maxMs) {
                    try {
                        get()
                    } catch (e: Throwable) {
                        ensureActive() // the SDK wraps the cancellation at the limit in a normal Exception
                        throw e
                    }
                }
                val version = file?.let(::version)
                if (version != null) return BandFirmware(version, LocalDateTime.now())
                if (file == null) "duurde te lang" else "geen versie in het bestand"
            } catch (e: Throwable) {
                e.javaClass.simpleName
            }
            log("Firmwareversie van de Loop niet gelezen: $problem")
            return null
        }

        /** `device_version` (3) is a `PbVersion`: major (1), minor (2), patch (3). Null without all three numbers. */
        fun version(file: ByteArray): String? {
            val version = Pb.parse(file).msg(3) ?: return null
            return (1..3).map { version.int(it) ?: return null }.joinToString(".")
        }

        fun stored(text: String?): BandFirmware? =
            text?.split("|")?.let { runCatching { BandFirmware(it[0], LocalDateTime.parse(it[1])) }.getOrNull() }
    }
}
