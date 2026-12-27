package nl.neverhealth.loop

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.FileNotFoundException
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * An APK without settings (GitHub release) over an install of `neverhealth phone-setup`: the settings stay
 * (docs/release.md). The storage of the app is the same, and the assets come from the new APK. Invented values.
 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = Application::class)
class ConfigUpdateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Context = RuntimeEnvironment.getApplication()

    private val ftu = """{"sex":"MALE","birthDate":"1990-01-01","heightCm":180.0,"weightKg":80.0,"maxHr":190,"restingHr":60,
        "vo2Max":45,"trainingBackground":20,"typicalDay":"MOSTLY_SITTING","sleepGoalMinutes":480}"""
    private val weight = """[{"from":"2026-11-01","weightKg":78.5}]"""

    /** [polar]: the list of the Polar values, new after version 0.18.1. */
    private fun settings(bucket: String = "example-bucket", polar: String? = null) =
        """{"endpoint":"https://example.invalid","bucket":"$bucket","accessKeyId":"example-id","secretAccessKey":"example-secret",
        "publicKey":"j0DFrbaPJWJK5bIU6nZ6bslNgp09e14a0bpvPiE4KF8=","deviceId":"00000000","ftu":$ftu,"body":$weight""" +
            (polar?.let { ""","polar":$it""" } ?: "") + "}"

    /** The app of an APK with the asset [config]. Null: an APK of a release. */
    private fun apk(config: String?): Context {
        val file = tmp.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            fun add(name: String, text: String) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() }
            add("assets/licenses.txt", "text")
            config?.let { add("assets/neverhealth-config.json", it) }
        }
        val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
        val cookie = AssetManager::class.java.getMethod("addAssetPath", String::class.java).invoke(assets, file.path) as Int
        check(cookie > 0)
        return object : ContextWrapper(app) { override fun getAssets() = assets }
    }

    private fun stored() = app.getSharedPreferences("neverhealth", Context.MODE_PRIVATE).all

    @Test
    fun aReleaseKeepsTheSettingsOfThePresentInstall() {
        val before = Config.load(apk(settings()))!!
        assertEquals("example-bucket", before.bucket)
        val storage = stored()

        val release = apk(null)
        assertThrows(FileNotFoundException::class.java) { release.assets.open("neverhealth-config.json") }
        repeat(2) { // the first start, and each later start
            val after = Config.load(release)!!
            assertEquals(before, after) // endpoint, bucket, token, public key, band and body data
            assertEquals("00000000", after.deviceId)
            assertEquals(78.5f, after.ftuOn(LocalDate.of(2026, 11, 2))!!.weightKg)
            // An install of 0.18.1 has no list of Polar values: one base for all dates.
            assertNull(after.polar)
            assertEquals(BodyValues("MALE", 60.0, 190.0, 45.0), after.scoreBody().on(LocalDate.of(2026, 11, 2)))
        }
        assertEquals(storage, stored())
    }

    @Test
    fun aReleaseKeepsTheListOfThePolarValues() {
        val polar = """[{"from":"0001-01-01","sex":"MALE","restingHr":60.0,"maxHr":190.0,"vo2Max":45.0},
            {"from":"2026-11-05","sex":"MALE","restingHr":55.0,"maxHr":188.0,"vo2Max":null}]"""
        val before = Config.load(apk(settings(polar = polar)))!!
        val after = Config.load(apk(null))!!
        assertEquals(before, after)
        assertEquals(listOf(60.0, 55.0), after.polar!!.map { it.restingHr })
        assertNull(after.polar!![1].vo2Max)
        for (d in listOf("2026-11-04", "2026-11-05")) {
            assertEquals(before.scoreBody().on(LocalDate.parse(d)), after.scoreBody().on(LocalDate.parse(d)))
        }
        assertEquals(55.0, after.scoreBody().on(LocalDate.of(2026, 11, 5)).restingHr!!, 0.0)
    }

    /** A later `phone-setup` replaces the settings only when they differ from those of the last `phone-setup`. */
    @Test
    fun aLaterPhoneSetupOperatesAfterARelease() {
        val first = Config.load(apk(settings()))!!
        Config.load(apk(null))
        assertEquals(first, Config.load(apk(settings())))
        val second = Config.load(apk(settings(bucket = "other-bucket")))!!
        assertNotEquals(first, second)
        assertEquals("other-bucket", second.bucket)
        assertEquals(second, Config.load(apk(null)))
    }

    /** The values of "About you" stay after an app update, a new `phone-setup`, and an APK without settings. */
    @Test
    fun theValuesOfTheAppStay() {
        val first = Config.load(apk(settings()))!!
        val prefs = stored()
        val today = LocalDate.of(2026, 11, 10)
        BodyStore.of(app).save(first, BodySetting("", maxHr = 181, restingHr = 52, estimated = listOf("maxHr")), today,
            java.time.Instant.parse("2026-11-10T09:00:00Z")) { throw java.io.IOException("no outbox here") }
        assertEquals(prefs, stored()) // apart from the configuration
        val polar = """[{"from":"0001-01-01","sex":"MALE","restingHr":60.0,"maxHr":190.0,"vo2Max":45.0},
            {"from":"2026-11-20","sex":"MALE","restingHr":55.0,"maxHr":188.0,"vo2Max":47.0}]"""
        for (config in listOf(settings(), null, settings(bucket = "other-bucket"), settings(polar = polar), null)) {
            val cfg = Config.load(apk(config))!!
            assertEquals(BodyValues("MALE", 52.0, 181.0, 45.0), cfg.scoreBody().on(today))
            assertEquals(190.0, cfg.scoreBody().on(today.minusDays(1)).maxHr!!, 0.0)
            assertEquals(setOf("maxHr"), cfg.scoreBody().estimatedOn(today))
            assertEquals(181, cfg.ftuOn(today)!!.maxHr)
            assertEquals(78.5f, cfg.bodyNow(today).weightKg) // the setting of the laptop
        }
        // A later snapshot of Polar gives only the value that the user never set.
        assertEquals(BodyValues("MALE", 52.0, 181.0, 47.0), Config.load(apk(null))!!.scoreBody().on(LocalDate.of(2026, 11, 20)))
    }

    /** The list with the write times comes first; the same change from the bucket and from the app counts one time. */
    @Test
    fun aPhoneSetupWithTheChangesOfTheApp() {
        val change = """{"from":"2026-11-10","maxHr":181,"written":"2026-11-10T09:00:00Z"}"""
        val json = settings().dropLast(1) + ""","changes":[{"from":"2026-11-10","maxHr":170,"written":"2026-11-10T08:00:00+00:00"},$change]}"""
        val cfg = Config.load(apk(json))!!
        assertEquals(181.0, cfg.scoreBody().on(LocalDate.of(2026, 11, 10)).maxHr!!, 0.0)
        val own = Records.gson.fromJson(change, BodySetting::class.java)
        assertEquals(cfg.settings(), cfg.copy(app = listOf(own)).settings())
    }

    /** Only an unreadable change in the app: the configuration says so. */
    @Test
    fun anUnreadableChangeOfTheApp() {
        java.io.File(app.filesDir, "body").mkdirs()
        val file = java.io.File(app.filesDir, "body/2026-11-09T00-00-00Z.json").apply { writeText("{") }
        val cfg = Config.load(apk(settings()))!!
        assertTrue(cfg.damaged && cfg.unseen)
        BodyStore.of(app).seen()
        assertTrue(Config.load(apk(null))!!.run { damaged && !unseen })
        java.io.File(file.path + ".damaged").delete()
        assertTrue(!Config.load(apk(null))!!.damaged)
    }

    /** Too little memory is not "no settings", and not a configuration without the change. Only a training goes on without it. */
    @Test
    fun tooLittleMemoryIsNotAnEmptyConfiguration() {
        val ctx = apk(settings())
        BodyStore.of(app).save(Config.load(ctx)!!, BodySetting("", maxHr = 181), LocalDate.of(2026, 11, 10),
            java.time.Instant.parse("2026-11-10T09:00:00Z")) { throw java.io.IOException("full") }
        val poor = NoMemoryTest.Poor { true }
        assertThrows(NoMemory::class.java) { Config.load(ctx, poor) }
        val training = Config.loadForTraining(ctx, poor)!!
        assertEquals("00000000", training.deviceId)
        assertNull(training.app)
        assertEquals(181, Config.load(ctx)!!.bodyNow(LocalDate.of(2026, 11, 10)).maxHr)
        assertEquals(Config.load(ctx), Config.loadForTraining(ctx))
    }

    /**
     * A change that did not get to the outbox: the next start of the app queues it. The Polar SDK and WorkManager do not
     * start here, thus onCreate can stop after the queue started. No encryption here: CryptoTest checks it.
     */
    @Test
    fun theStartOfTheAppQueuesTheChanges() {
        val ctx = apk(settings())
        BodyStore.of(app).save(Config.load(ctx)!!, BodySetting("", maxHr = 181), LocalDate.of(2026, 11, 10),
            java.time.Instant.parse("2026-11-10T09:00:00Z")) { throw java.io.IOException("full") }
        val outbox = Outbox(tmp.newFolder(), Sealer(ByteArray(32)) { m, _ -> m }) { "2026-11-10T10:00:00Z" }
        val shared = SharedOutbox::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        shared.set(null, outbox)
        try {
            val start = App()
            ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(start, ctx)
            try { start.onCreate() } catch (_: Throwable) {}
            val until = System.nanoTime() + 20_000_000_000
            while (outbox.pending().isEmpty() && System.nanoTime() < until) Thread.sleep(20)
            assertEquals(listOf("raw/_phone_body/2026-11-10T09-00-00Z.json.nh"), outbox.pending().map { it.first })
        } finally {
            shared.set(null, null)
            Thread.setDefaultUncaughtExceptionHandler(handler)
        }
    }

    /** A release without a laptop: the band that the user chose gives a configuration without storage, and it stays. */
    @Test
    fun aBandChosenOnThePhone() {
        Config.choose(app, "0A1B2C3D")
        repeat(2) {
            val cfg = Config.load(apk(null))!!
            assertEquals("0A1B2C3D", cfg.deviceId)
            assertTrue(!cfg.hasStorage)
            assertTrue(cfg.settings().isEmpty() && cfg.scoreBody().on(LocalDate.of(2026, 11, 10)) == BodyValues(null, null, null, null))
        }
        // The body values of the app operate without `phone-setup`.
        val today = LocalDate.of(2026, 11, 10)
        BodyStore.of(app).save(Config.load(apk(null))!!, BodySetting("", sex = "MALE", maxHr = 181), today,
            java.time.Instant.parse("2026-11-10T09:00:00Z")) { Outbox(tmp.newFolder(), null) }
        assertEquals(181, Config.load(apk(null))!!.bodyNow(today).maxHr)
        Config.choose(app, "0A1B2C3E") // a wrong tap: choose again
        assertEquals("0A1B2C3E", Config.load(apk(null))!!.deviceId)
        Config.forgetChoice(app)
        assertNull(Config.load(apk(null)))
    }

    /** A choice on the phone never replaces or removes the settings of `phone-setup`. A later `phone-setup` replaces the choice. */
    @Test
    fun aChoiceDoesNotReplacePhoneSetup() {
        Config.choose(app, "0A1B2C3D")
        val cfg = Config.load(apk(settings()))!!
        assertTrue(cfg.hasStorage)
        assertThrows(IllegalStateException::class.java) { Config.choose(app, "0A1B2C3D") }
        Config.forgetChoice(app)
        assertEquals(cfg, Config.load(apk(null)))
    }

    /** A new user: no settings, thus the app starts with the wizard. */
    @Test
    fun aNewInstallOfAReleaseHasNoSettings() {
        assertNull(Config.load(apk(null)))
        assertTrue(stored().isEmpty())
    }
}
