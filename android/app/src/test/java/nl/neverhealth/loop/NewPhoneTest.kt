package nl.neverhealth.loop

import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import com.goterl.lazysodium.interfaces.Box
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.Base64
import java.util.zip.GZIPInputStream

/** No phone replaces an object that it did not write itself (docs/phone-app.md, "An object of a different phone"). */
class NewPhoneTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val sodium = LazySodiumJava(SodiumJava())
    private val secret = ByteArray(32) { it.toByte() } // the test key of CryptoTest
    private val publicB64 = "j0DFrbaPJWJK5bIU6nZ6bslNgp09e14a0bpvPiE4KF8="
    private val sealer = Sealer.fromBase64(publicB64) { m, pk ->
        ByteArray(Box.SEALBYTES + m.size).also { check(sodium.cryptoBoxSeal(it, m, m.size.toLong(), pk)) }
    }

    /** A directory with the rules of R2 for conditional writes. */
    private class Bucket(val dir: File) : ObjectStore {
        var loseAnswer = false
        var noEtag = false
        var broken: IOException? = null

        private fun etag(f: File) = "\"${sha256Hex(f.readBytes()).take(32)}\""

        override fun put(name: String, body: ByteArray, condition: PutIf): String? {
            val f = File(dir, name)
            broken?.let { throw it }
            val ok = when (condition) {
                PutIf.Always -> true
                PutIf.Absent -> !f.exists()
                is PutIf.Unchanged -> f.exists() && etag(f) == condition.etag
            }
            if (!ok) throw PutRefused(name)
            f.parentFile!!.mkdirs()
            f.writeBytes(body)
            if (loseAnswer) throw IOException("timeout")
            return if (noEtag) null else etag(f)
        }

        fun names() = dir.walk().filter { it.isFile }.map { it.relativeTo(dir).path }.sorted().toList()
    }

    /** An installed app: its outbox and its local copy. */
    private inner class Phone(name: String) {
        val dir = File(tmp.root, name).apply { mkdirs() }
        val local = LocalStore(File(dir, "local"))
        val outbox get() = Outbox(File(dir, "outbox"), sealer) { "2026-11-10T20:00:00Z" }
        val log = mutableListOf<String>()

        fun read(vararg starts: String) = kotlinx.coroutines.runBlocking {
            BandRead(outbox, local, Retries(File(dir, "retries.json")), SyncSummary(), { true }, log::add)
                .take(KIND, DAY) { listOf(mapOf("date" to DAY, "samples" to starts.map { mapOf("startTime" to it, "hrSamples" to listOf(60)) })) }
        }

        val reread = mutableListOf<LocalDate>()
        fun upload(bucket: Bucket) = uploadPending(outbox, bucket, PhoneCopy({ kind, key -> local.data(kind, key) }, reread::add), log::add)
    }

    private fun open(bucket: Bucket, name: String): JsonElement {
        val blob = File(bucket.dir, name).readBytes()
        val box = blob.copyOfRange(Sealer.MAGIC.size, blob.size)
        val plain = ByteArray(box.size - Box.SEALBYTES)
        assertTrue(sodium.cryptoBoxSealOpen(plain, box, box.size.toLong(), Base64.getDecoder().decode(publicB64), secret))
        return JsonParser.parseString(String(GZIPInputStream(plain.inputStream()).readBytes()))
    }

    private fun starts(bucket: Bucket, name: String) = open(bucket, name).asJsonObject.getAsJsonArray("data")[0].asJsonObject
        .getAsJsonArray("samples").map { it.asJsonObject["startTime"].asString }

    private fun bucket() = Bucket(File(tmp.root, "bucket"))

    @Test
    fun aNewPhoneAfterAResetDoesNotReplaceTheFullDay() {
        val bucket = bucket()
        Phone("old").apply { read("00:00", "08:00"); upload(bucket) }
        val full = File(bucket.dir, OBJECT).readBytes()

        val new = Phone("new").apply { read("19:00"); upload(bucket) }
        assertArrayEquals(full, File(bucket.dir, OBJECT).readBytes())
        val part = (bucket.names() - OBJECT).single()
        assertTrue(part, Regex("raw/_phone_parts/ble_hr247\\.2026-11-10\\.[0-9a-f]{12}\\.json\\.nh").matches(part))
        assertEquals(listOf("19:00"), starts(bucket, part))
        assertEquals(KIND to DAY, open(bucket, part).asJsonObject.let { it["kind"].asString to it["key"].asString })
        assertTrue(new.log.any { it.contains("andere versie") })
        assertEquals(0, new.outbox.pending().size)

        // The next read of the day replaces the part of this phone, not the object of the old phone.
        new.read("19:00", "20:00")
        new.upload(bucket)
        assertEquals(listOf(OBJECT, part).sorted(), bucket.names())
        assertEquals(listOf("19:00", "20:00"), starts(bucket, part))

        // For the test of the laptop: tests/fixtures/phone-bucket is a copy of this directory.
        File("build/phone-bucket").apply { deleteRecursively() }.also { bucket.dir.copyRecursively(it) }
    }

    @Test
    fun aPhoneReplacesItsOwnObject() {
        val bucket = bucket()
        val phone = Phone("a")
        phone.read("08:00")
        phone.upload(bucket)
        phone.read("08:00", "09:00")
        phone.upload(bucket)
        assertEquals(listOf(OBJECT), bucket.names())
        assertEquals(listOf("08:00", "09:00"), starts(bucket, OBJECT))
    }

    @Test
    fun aVersionThatTheLaptopWroteIsNotReplaced() {
        val bucket = bucket()
        val phone = Phone("a")
        phone.read("08:00")
        phone.upload(bucket)
        File(bucket.dir, OBJECT).writeText("merged by the laptop")
        phone.read("08:00", "09:00")
        phone.upload(bucket)
        assertEquals("merged by the laptop", File(bucket.dir, OBJECT).readText())
        assertEquals(2, bucket.names().size)
    }

    /** The index knows the object, but the local copy of the day is gone: the new version does not hold the old one. */
    @Test
    fun aLostLocalCopyDoesNotReplaceTheOwnFullDay() {
        val bucket = bucket()
        val phone = Phone("a")
        phone.read("00:00", "08:00")
        phone.upload(bucket)
        phone.local.dir.deleteRecursively()
        phone.read("19:00")
        phone.upload(bucket)
        assertEquals(listOf("00:00", "08:00"), starts(bucket, OBJECT))
        assertEquals(2, bucket.names().size)
    }

    /** The full day waits for its upload, and the local copy of the day is gone at the next read. */
    @Test
    fun aPendingFullDayIsNotReplacedByAReadThatDoesNotHoldIt() {
        val bucket = bucket()
        val phone = Phone("a")
        phone.read("00:00", "08:00")
        phone.local.dir.deleteRecursively()
        phone.read("19:00")
        // The set aside version is band data of this day too: the cleanup of the band waits for it.
        val names = phone.outbox.pending().map { it.first }
        assertEquals(2, names.size)
        assertTrue(names.all { BandCleanup.waits(listOf(it), java.time.LocalDate.parse(DAY)) })
        assertTrue(names.none { BandCleanup.waits(listOf(it), java.time.LocalDate.parse(DAY).minusDays(1)) })
        phone.upload(bucket)
        assertEquals(
            setOf(listOf("00:00", "08:00"), listOf("19:00")), bucket.names().map { starts(bucket, it) }.toSet(),
        )
        assertEquals(0, phone.outbox.pending().size)
        // A later read of the day still replaces only the own object.
        phone.read("19:00", "20:00")
        phone.upload(bucket)
        assertEquals(2, bucket.names().size)
    }

    /** A new recharge does not hold the one before it: both go to the bucket, and the laptop selects. */
    @Test
    fun aChangedRechargeDoesNotReplaceTheOwnObject() {
        val bucket = bucket()
        val phone = Phone("a")
        fun recharge(v: Int) = kotlinx.coroutines.runBlocking {
            BandRead(phone.outbox, phone.local, Retries(File(phone.dir, "retries.json")), SyncSummary(), { true }, phone.log::add)
                .take("ble_nightly_recharge", DAY) { listOf(mapOf("meanNightlyRecoveryRMSSD" to v)) }
        }
        recharge(50)
        phone.upload(bucket)
        recharge(40)
        recharge(30) // before the upload of the one before it
        phone.upload(bucket)
        assertEquals(setOf(50, 40, 30), bucket.names().map {
            open(bucket, it).asJsonObject.getAsJsonArray("data")[0].asJsonObject["meanNightlyRecoveryRMSSD"].asInt
        }.toSet())
        recharge(30)
        assertEquals(0, phone.outbox.pending().size)
    }

    @Test
    fun aReadThatHoldsThePendingVersionReplacesIt() {
        val phone = Phone("a")
        phone.read("08:00")
        phone.read("08:00", "09:00")
        assertEquals(1, phone.outbox.pending().size)
    }

    @Test
    fun aFailedPartStaysPending() {
        val bucket = bucket()
        Phone("old").apply { read("00:00"); upload(bucket) }
        val new = Phone("new")
        new.read("19:00")
        bucket.broken = IOException("HTTP 409 OperationAborted")
        assertTrue(runCatching { new.upload(bucket) }.isFailure)
        assertEquals(1, new.outbox.pending().size)
        bucket.broken = null
        new.upload(bucket)
        assertEquals(2, bucket.names().size)
    }

    @Test
    fun anAnswerWithoutAnEtagIsInTheLogOneTime() {
        val bucket = bucket().apply { noEtag = true }
        val phone = Phone("a")
        phone.read("08:00")
        phone.outbox.record("ble_sleep", DAY, "test", listOf(1))
        phone.upload(bucket)
        assertEquals(1, phone.log.count { it.contains("ETag") })
        assertEquals(0, phone.outbox.pending().size)
    }

    @Test
    fun aLostAnswerLosesNothingAndMakesNoSecondPart() {
        val bucket = bucket()
        Phone("old").apply { read("00:00"); upload(bucket) }
        val new = Phone("new")
        new.read("19:00")
        bucket.loseAnswer = true
        assertTrue(runCatching { new.upload(bucket) }.isFailure)
        assertEquals(1, new.outbox.pending().size)
        bucket.loseAnswer = false
        new.upload(bucket)
        assertEquals(2, bucket.names().size)
        assertEquals(0, new.outbox.pending().size)
    }

    @Test
    fun theStateAndTheScoresOfTheAppStillReplace() {
        val bucket = bucket()
        for (v in 1..2) Phone("p$v").apply {
            outbox.record("_phone_state", DAY, "test", mapOf("v" to v))
            upload(bucket)
        }
        assertEquals(listOf("raw/_phone_state/2026-11-10.json.nh"), bucket.names())
        assertEquals(2, open(bucket, bucket.names().single()).asJsonObject.getAsJsonObject("data")["v"].asInt)
    }

    // --- a power loss: a pending file that is not complete ---

    /** The end of the file is gone, as after a power loss. Returns the damaged file. */
    private fun cut(phone: Phone, kind: String, size: (ByteArray) -> Int): File =
        phone.outbox.pending().first { "/$kind/" in it.first }.second.also { f -> f.readBytes().let { f.writeBytes(it.copyOf(size(it))) } }

    private val sizes = listOf<(ByteArray) -> Int>({ 0 }, { 40 }, { it.size / 2 }, { it.size - 1 }, { it.size - 37 })

    @Test
    fun aDamagedPendingFileComesAgainFromThePhoneCopy() {
        for ((i, size) in sizes.withIndex()) {
            val bucket = Bucket(File(tmp.root, "bucket$i"))
            val phone = Phone("p$i")
            phone.read("08:00")
            phone.upload(bucket)
            phone.read("08:00", "09:00")
            phone.outbox.record("ble_sleep", DAY, "test", listOf(1))
            cut(phone, KIND, size)
            phone.upload(bucket)
            // The other file is there too, and the day has the full version in its own object.
            assertEquals("case $i", listOf(OBJECT, "raw/ble_sleep/$DAY.json.nh"), bucket.names())
            assertEquals(listOf("08:00", "09:00"), starts(bucket, OBJECT))
            assertEquals(0, phone.outbox.pending().size)
            assertTrue(phone.outbox.uploaded(KIND, DAY))
            assertEquals(1, phone.log.count { "beschadigd" in it })
            assertEquals(emptyList<LocalDate>(), phone.reread)
        }
    }

    @Test
    fun aDamagedPendingFileWithoutAPhoneCopyComesAgainFromTheBand() {
        for ((i, size) in sizes.withIndex()) {
            val bucket = Bucket(File(tmp.root, "bucket$i"))
            val phone = Phone("p$i")
            phone.read("08:00")
            phone.outbox.record("ble_sleep", DAY, "test", listOf(1))
            cut(phone, KIND, size)
            phone.local.dir.deleteRecursively()
            phone.upload(bucket)
            assertEquals("case $i", listOf("raw/ble_sleep/$DAY.json.nh"), bucket.names())
            assertEquals(false, phone.outbox.uploaded(KIND, DAY))
            assertEquals(listOf(LocalDate.parse(DAY)), phone.reread)
            phone.read("08:00") // the same data as before: it is new for the outbox
            phone.upload(bucket)
            assertEquals(listOf("08:00"), starts(bucket, OBJECT))
        }
    }

    @Test
    fun aFileOfTheCorrectLengthWithZerosInTheMiddleIsDamaged() {
        val phone = Phone("a")
        phone.read("08:00")
        val file = phone.outbox.pending().single().second
        val good = file.readBytes()
        assertTrue(phone.outbox.sealed(file) != null)
        file.writeBytes(good.copyOf().also { it.fill(0, good.size / 2, good.size / 2 + 8) })
        assertEquals(null, phone.outbox.sealed(file))
    }

    @Test
    fun aVersionThatWaitsOrIsLostDoesNotCountAsUploaded() {
        val bucket = bucket()
        val phone = Phone("a")
        phone.read("08:00")
        phone.upload(bucket)
        assertTrue(phone.outbox.uploaded(KIND, DAY))
        phone.read("08:00", "09:00")
        assertEquals(false, phone.outbox.uploaded(KIND, DAY))
        // The object in the storage is the version before the damaged one.
        cut(phone, KIND) { 40 }
        phone.local.dir.deleteRecursively()
        phone.upload(bucket)
        assertEquals(0, phone.outbox.pending().size)
        assertEquals(false, phone.outbox.uploaded(KIND, DAY))
    }

    @Test
    fun aVersionThatAReadWroteInTheMeantimeStays() {
        val bucket = bucket()
        val phone = Phone("a")
        phone.read("08:00", "09:00")
        val old = JsonParser.parseString("""[{"date":"$DAY","samples":[{"startTime":"08:00","hrSamples":[60]}]}]""")
        assertTrue(phone.outbox.again(phone.outbox.pending().single().second, "test", old))
        phone.upload(bucket)
        assertEquals(listOf("08:00", "09:00"), starts(bucket, OBJECT))
    }

    /** The index is damaged by the same power loss: the file itself shows that it is not complete. */
    @Test
    fun aDamagedFileIsSeenWithoutTheIndex() {
        val bucket = bucket()
        val phone = Phone("a")
        phone.read("08:00")
        cut(phone, KIND) { it.size / 2 }
        File(phone.dir, "outbox/index.json").writeText("")
        phone.upload(bucket)
        assertEquals(listOf("08:00"), starts(bucket, OBJECT))
    }

    @Test
    fun aRawFileThatIsDamagedDoesNotCountAsUploaded() {
        for ((i, size) in sizes.withIndex()) {
            val bucket = Bucket(File(tmp.root, "bucket$i"))
            val phone = Phone("p$i")
            val raw = mapOf("file" to "AAAA")
            phone.outbox.record("ble_auto_raw", "${DAY}_ab", "test", raw)
            cut(phone, "ble_auto_raw", size)
            phone.upload(bucket)
            assertEquals(emptyList<String>(), bucket.names())
            assertEquals(false, phone.outbox.uploaded("ble_auto_raw", "${DAY}_ab"))
            assertTrue(phone.outbox.record("ble_auto_raw", "${DAY}_ab", "test", raw)) // the next cleanup
            phone.upload(bucket)
            assertEquals(1, bucket.names().size)
            assertTrue(phone.outbox.uploaded("ble_auto_raw", "${DAY}_ab"))
        }
    }

    @Test
    fun aDamagedVersionIsNotSetAsideAndADamagedPartIsNotUploaded() {
        val phone = Phone("a")
        fun recharge(v: Int) = phone.outbox.record("ble_nightly_recharge", DAY, "test", listOf(v))
        recharge(1)
        cut(phone, "ble_nightly_recharge") { 40 }
        recharge(2)
        assertEquals(1, phone.outbox.pending().size)
        recharge(3)
        assertEquals(2, phone.outbox.pending().size)
        phone.local.put("ble_nightly_recharge", DAY, "test", listOf(3))
        phone.outbox.pending().single { it.first.startsWith(PARTS) }.second.let { f -> f.writeBytes(f.readBytes().copyOf(50)) }
        val bucket = bucket()
        phone.upload(bucket)
        assertEquals(1, bucket.names().size)
        assertEquals(listOf(LocalDate.parse(DAY)), phone.reread)
        assertEquals(0, phone.outbox.pending().size)
    }

    /** The app before this version wrote pending files without a hash. They go to the storage one time as they are. */
    @Test
    fun aPendingFileOfAnOlderAppStillGoes() {
        val bucket = bucket()
        val phone = Phone("a")
        phone.read("08:00")
        phone.outbox.record("ble_sleep", DAY, "test", listOf(1))
        for ((_, f) in phone.outbox.pending()) f.writeBytes(f.readBytes().let { it.copyOf(it.size - 37) })
        cut(phone, "ble_sleep") { 40 }
        File(phone.dir, "outbox/checked").delete()
        phone.local.dir.deleteRecursively()
        phone.upload(bucket)
        assertEquals(listOf(OBJECT), bucket.names())
        assertEquals(listOf("08:00"), starts(bucket, OBJECT))
    }

    /** The unit tests cannot switch off the power, thus the text of the source is the check. */
    @Test
    fun eachFileOfTheOutboxIsOnTheDiskBeforeItsNewName() {
        val text = File("src/main/java/nl/neverhealth/loop/Outbox.kt").readText()
        val replace = text.substringAfter("private fun replace(").substringBefore("\n    }\n")
        assertTrue(Regex("""outputStream\(\)\.use \{ it\.write\(bytes\); it\.fd\.sync\(\) }\s+if \(!tmp\.renameTo\(target\)\) throw""").containsMatchIn(replace))
        assertEquals(1, Regex("renameTo").findAll(text).count())
        assertEquals(1, Regex("""\.write|writeBytes|writeText""").findAll(text).count())
        val record = text.substringAfter("fun record(").substringBefore("\n    }\n")
        assertTrue(record.indexOf("store(file, sealed)") in 0 until record.indexOf("saveIndex()"))
    }

    private companion object {
        const val KIND = "ble_hr247"
        const val DAY = "2026-11-10"
        const val OBJECT = "raw/ble_hr247/2026-11-10.json.nh"
    }
}
