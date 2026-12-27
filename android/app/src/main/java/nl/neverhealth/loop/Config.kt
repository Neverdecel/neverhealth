package nl.neverhealth.loop

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import java.io.IOException
import java.time.LocalDate
import java.util.Base64
import kotlin.math.roundToInt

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
 * An APK of a release has no asset: the setup wizard then finds the band and makes a configuration without
 * storage ([choose]). All data then stays on this phone (docs/phone-app.md, "Without a laptop").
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
    /** [body] with the time of each change ([BodySetting.written]). Null in a configuration from before these times. */
    val changes: List<BodySetting>? = null,
    /** The changes that the user made in the app (BodyStore.kt). [load] adds them; they are never a part of the stored configuration. */
    @Transient val app: List<BodySetting>? = null,
    /** The app has an unreadable change ([BodyStore.damaged]), and the user did not see that yet ([BodyStore.unseen]). */
    @Transient val damaged: Boolean = false,
    @Transient val unseen: Boolean = false,
) {
    /** There is a bucket. Without it, nothing goes to the outbox, no job uploads, and the cleanup deletes nothing from the band. */
    val hasStorage: Boolean get() = endpoint.isNotEmpty()

    /** The changes of the laptop and of the app. A `phone-setup` can also bring back changes of the app: the same one counts once. [BodyReader] gives null for a bad record. */
    fun settings(): List<BodySetting> = ((changes ?: body).orEmpty() + app.orEmpty() as List<BodySetting?>).filterNotNull().distinct()

    /** The body data of the scores. An older configuration has only [ftu]: one base for all dates. */
    fun scoreBody(): BodyData = BodyData(
        polar ?: listOfNotNull(ftu?.let {
            PolarBase(Body.OLDEST, it.sex, it.restingHr.toDouble(), it.maxHr.toDouble(), it.vo2Max.toDouble())
        }),
        settings(),
    )

    /**
     * The data for the setup of the band on [date]: [ftu] with the settings that apply then. Without [ftu], the values
     * that the user gave, when all of them are there; the other three are the values that phone.py also uses.
     */
    fun ftuOn(date: LocalDate): Ftu? = ftu?.let { Body.on(it, settings(), date) } ?: bodyNow(date).run {
        Ftu(
            sex ?: return null, birthDate ?: return null, heightCm ?: return null, weightKg ?: return null, maxHr ?: return null,
            restingHr ?: return null, vo2Max ?: return null, trainingBackground = 10, typicalDay = "MOSTLY_SITTING", sleepGoalMinutes = 480,
        )
    }

    /** The values of [date] for the screen "About you". [peak]: the highest heart rate that a training showed. */
    fun bodyNow(date: LocalDate, peak: Int? = null): BodyNow {
        val set = Body.sum(settings(), date)
        val scores = scoreBody()
        val v = scores.on(date)
        return BodyNow(
            sex = v.sex ?: ftu?.sex, birthDate = set?.birthDate ?: ftu?.birthDate, heightCm = set?.heightCm ?: ftu?.heightCm,
            weightKg = set?.weightKg ?: ftu?.weightKg, maxHr = v.maxHr?.roundToInt(), restingHr = v.restingHr?.roundToInt(),
            vo2Max = v.vo2Max?.roundToInt(), estimated = scores.estimatedOn(date), first = !hasBody(), firstDay = !damaged && Body.firstDay(settings()) == date,
            peak = peak, unseen = unseen,
        )
    }

    /** Polar, the laptop or the app gave a value, on any date. An unreadable change is also one: no first values again. */
    private fun hasBody() = damaged || ftu != null || settings().isNotEmpty() ||
        polar.orEmpty().any { it.sex != null || it.restingHr != null || it.maxHr != null || it.vo2Max != null }

    companion object {
        private const val PREFS = "neverhealth"
        private const val KEY = "config"
        private val gson = Gson()

        private const val ASSET = "neverhealth-config.json"

        /**
         * The configuration with the changes of the app; null: no settings yet. Throws [NotRead]: that is
         * not "no settings", and the scores must not run without a change of the user.
         */
        fun load(ctx: Context, disk: Disk = Disk()): Config? = stored(ctx)?.let {
            val own = BodyStore.of(ctx, disk)
            it.copy(app = own.all(), damaged = own.damaged(), unseen = own.unseen())
        }

        /**
         * The user chose the band [deviceId] on the phone: a configuration without storage. It never replaces one of
         * `phone-setup`. On the disk when this returns.
         */
        fun choose(ctx: Context, deviceId: String) {
            require(deviceId.isNotBlank())
            check(stored(ctx)?.hasStorage != true) { "er is al een configuratie" }
            write(ctx) { putString(KEY, gson.toJson(Config("", "", "", "", "", deviceId))) }
        }

        /** Forget the band of [choose], so that the user can choose a different one. The data stays. */
        fun forgetChoice(ctx: Context) {
            if (stored(ctx)?.hasStorage == false) write(ctx) { remove(KEY) }
        }

        private fun write(ctx: Context, change: SharedPreferences.Editor.() -> Unit) {
            if (!ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply(change).commit()) throw IOException("Kan de instellingen niet schrijven")
        }

        /** For a training: when the app cannot read its changes, the configuration without them. */
        fun loadForTraining(ctx: Context, disk: Disk = Disk()): Config? = try {
            load(ctx, disk)
        } catch (e: NotRead) {
            Status(ctx).log("Training zonder de lichaamsgegevens uit de app: ${e.message}")
            stored(ctx)
        }

        private fun stored(ctx: Context): Config? {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val asset = readOrDamaged { ctx.assets.open(ASSET).use { String(it.readBytes()) } }.getOrNull()
            if (asset != null && sha256Hex(asset.toByteArray()) != prefs.getString("asset_sha", null)) {
                readOrDamaged { parse(asset) }.onSuccess { cfg ->
                    prefs.edit().putString(KEY, gson.toJson(cfg)).putString("asset_sha", sha256Hex(asset.toByteArray())).apply()
                }
            }
            return prefs.getString(KEY, null)?.let { readOrDamaged { gson.fromJson(it, Config::class.java) }.getOrNull() }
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
