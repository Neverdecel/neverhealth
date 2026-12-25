package nl.neverhealth.loop

import android.content.Context
import com.google.gson.Gson
import java.time.LocalDate
import java.util.Base64

/** Physical data for the band's first-time setup, from Polar's last complete physical_info. The scores use [PolarBase]. */
data class Ftu(
    val sex: String, // MALE | FEMALE
    val birthDate: String, // YYYY-MM-DD
    val heightCm: Float,
    val weightKg: Float,
    val maxHr: Int,
    val restingHr: Int,
    val vo2Max: Int,
    val trainingBackground: Int, // 10..60
    val typicalDay: String, // MOSTLY_SITTING | MOSTLY_STANDING | MOSTLY_MOVING
    val sleepGoalMinutes: Int,
)

/**
 * Everything the app needs. `neverhealth phone-setup` on the laptop bakes it into the APK as an asset;
 * on start it is copied into app-private storage. A newer APK with a different config replaces it.
 */
data class Config(
    val endpoint: String,
    val bucket: String,
    val accessKeyId: String,
    val secretAccessKey: String,
    val publicKey: String,
    val deviceId: String,
    val ftu: Ftu? = null,
    /** The settings of `neverhealth body`. Null in a configuration from before them. */
    val body: List<BodySetting>? = null,
    /** The values of Polar for the scores, each with its start date. Null in a configuration from before them. */
    val polar: List<PolarBase>? = null,
) {
    /** The body data of the scores. An older configuration has only [ftu]: one base for all dates. */
    fun scoreBody(): BodyData = BodyData(
        polar ?: listOfNotNull(ftu?.let {
            PolarBase(Body.OLDEST, it.sex, it.restingHr.toDouble(), it.maxHr.toDouble(), it.vo2Max.toDouble())
        }),
        body.orEmpty(),
    )

    /** The data for the setup of the band on [date]: [ftu] with the settings that apply then. */
    fun ftuOn(date: LocalDate): Ftu? = ftu?.let { Body.on(it, body.orEmpty(), date) }

    companion object {
        private const val PREFS = "neverhealth"
        private const val KEY = "config"
        private val gson = Gson()

        private const val ASSET = "neverhealth-config.json"

        fun load(ctx: Context): Config? {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val asset = runCatching { ctx.assets.open(ASSET).use { String(it.readBytes()) } }.getOrNull()
            if (asset != null && sha256Hex(asset.toByteArray()) != prefs.getString("asset_sha", null)) {
                runCatching { parse(asset) }.onSuccess { cfg ->
                    prefs.edit().putString(KEY, gson.toJson(cfg)).putString("asset_sha", sha256Hex(asset.toByteArray())).apply()
                }
            }
            return prefs.getString(KEY, null)?.let { runCatching { gson.fromJson(it, Config::class.java) }.getOrNull() }
        }

        fun parse(json: String): Config {
            val cfg = gson.fromJson(json, Config::class.java)
            require(cfg.endpoint.startsWith("https://")) { "endpoint moet https zijn" }
            require(cfg.bucket.isNotBlank() && cfg.accessKeyId.isNotBlank() && cfg.secretAccessKey.isNotBlank())
            require(Base64.getDecoder().decode(cfg.publicKey).size == 32) { "publieke sleutel ongeldig" }
            require(cfg.deviceId.isNotBlank())
            return cfg
        }
    }
}
