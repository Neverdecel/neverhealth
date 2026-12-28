package nl.neverhealth.loop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.LocalDate

/** The automatic cleanup against a band of the test: synthetic 24/7 files, with the deletion rule of the SDK. */
class BandCleanupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var today = LocalDate.of(2026, 11, 24)
    private fun day(d: Int) = LocalDate.of(2026, 11, d)

    /** A block: the hour, its number of samples, and the first value. */
    private data class B(val hour: Int, val n: Int, val v: Int = 60, val status: Int = 1, val err: Int = 7, val trigger: Int = 1)

    private val hr = listOf(B(0, 1), B(8, 5), B(23, 2))
    private val ppi = listOf(B(0, 9), B(23, 130, 900))

    private fun time(h: Int) = arrayOf<Pair<Int, Any>>(1 to h, 2 to 5, 3 to 6, 4 to 250)
    private fun hrPb(b: B, vararg more: Pair<Int, Any>) = TestPb.msg(1 to b.trigger, 2 to TestPb.msg(*time(b.hour)), 3 to TestPb.packed(List(b.n) { b.v }), *more)

    /** The first value, then differences of +1 and -1 in zigzag form. */
    private fun deltas(b: B, v: Int) = TestPb.packed(List(b.n) { if (it == 0) 2 * v else if (it % 2 == 1) 2 else 1 })
    private fun values(b: B, v: Int) = List(b.n) { v + it % 2 }
    private fun ppiPb(b: B, vararg more: Pair<Int, Any>) =
        TestPb.msg(1 to b.trigger, 2 to TestPb.msg(*time(b.hour)), 3 to TestPb.msg(1 to deltas(b, b.v), 2 to deltas(b, b.err), 3 to TestPb.packed(List(b.n) { b.status }), *more))
    private fun datePb(d: LocalDate) = TestPb.msg(1 to d.year, 2 to d.monthValue, 3 to d.dayOfMonth)

    private fun bytes(date: LocalDate, hr: List<B> = this.hr, ppi: List<B> = this.ppi): ByteArray =
        TestPb.msg(1 to datePb(date), *(hr.map { 2 to hrPb(it) } + ppi.map { 3 to ppiPb(it) }).toTypedArray())

    private open inner class Band(vararg days: LocalDate) : AutoFiles {
        val files = sortedMapOf<String, ByteArray>()
        val deletions = mutableListOf<LocalDate>()
        var gets = 0

        init {
            days.forEachIndexed { i, d -> files["AUTOS%03d.BPB".format(i)] = bytes(d) }
        }

        fun days() = files.values.map { AutoDay.parse(it).date }.sorted()
        override suspend fun names() = files.keys.map { "/U/0/AUTOS/$it" }
        override suspend fun get(name: String): ByteArray { gets++; return files.getValue(name) }
        override suspend fun delete(until: LocalDate) {
            deletions += until
            files.values.removeAll { !AutoDay.parse(it).date.isAfter(until) }
        }
    }

    private val log = mutableListOf<String>()
    private val local by lazy { LocalStore(File(tmp.root, "local")) }
    private val stateFile by lazy { File(tmp.root, "cleanup.json") }
    private val state get() = CleanupState(stateFile).data
    private val index get() = AutoIndex(File(tmp.root, "auto_files.json"), "A")
    private var faults = setOf<String>()
    private var battery: Int? = 80
    private var busy = false
    private var connected = true

    private val outbox by lazy { Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { m, _ -> m }) }
    private val bucket = mutableMapOf<String, ByteArray>()
    private fun upload() = uploadPending(outbox, object : ObjectStore {
        override fun put(name: String, body: ByteArray, condition: PutIf): String? {
            if (condition == PutIf.Absent && name in bucket) throw PutRefused(name)
            bucket[name] = body
            return "etag"
        }
    }, null) {}
    private fun raws() = outbox.pending().map { it.first }.filter { "ble_auto_raw" in it }

    private fun store(date: LocalDate, hr: List<B> = this.hr, ppi: List<B> = this.ppi) {
        val hrTypes = listOf("?", "TRIGGER_TYPE_HIGH_ACTIVITY", "TRIGGER_TYPE_LOW_ACTIVITY", "TRIGGER_TYPE_TIMED", "TRIGGER_TYPE_MANUAL")
        val ppiTypes = listOf("TRIGGER_TYPE_UNDEFINED", "TRIGGER_TYPE_AUTOMATIC", "TRIGGER_TYPE_MANUAL")
        fun status(bits: Int) = """{"skinContact":"${if (bits and 1 > 0) "SKIN_CONTACT_DETECTED" else "NO_SKIN_CONTACT"}","movement":"${
            if (bits and 2 > 0) "MOVING_DETECTED" else "NO_MOVING_DETECTED"}","intervalStatus":"${if (bits and 4 > 0) "INTERVAL_DENOTES_OFFLINE_PERIOD" else "INTERVAL_IS_ONLINE"}"}"""
        local.raw("ble_hr247", "$date", """[{"date":"$date","samples":[${hr.joinToString {
            """{"startTime":"%02d:05:06.250","hrSamples":${List(it.n) { _ -> it.v }},"triggerType":"${hrTypes[it.trigger]}"}""".format(it.hour) }}]}]""")
        local.raw("ble_ppi247", "$date", ppi.joinToString(",", "[", "]") {
            """{"date":"$date","samples":{"startTime":"%02d:05:06.250","triggerType":"${ppiTypes[it.trigger]}","ppiValueList":${values(it, it.v)},"ppiErrorEstimateList":${values(it, it.err)},"statusList":${List(it.n) { _ -> status(it.status) }}}}""".format(it.hour)
        })
    }

    private suspend fun clean(band: AutoFiles, read: SyncSummary = SyncSummary(), hour: Int = 12) =
        BandCleaner(band, local, CleanupState(stateFile), { faults }, outbox, index, { battery }, { busy }, { connected }, log::add).run(today.atTime(hour, 0), read)

    private fun run(band: AutoFiles, read: SyncSummary = SyncSummary(), hour: Int = 12) = runBlocking { clean(band, read, hour) }

    /** Without a storage, the phone would have the only copy of a deleted day. */
    @Test
    fun withoutAStorageNothingGoes() {
        val band = full(10)
        runBlocking {
            BandCleaner(band, local, CleanupState(stateFile), { faults }, Outbox(File(tmp.root, "outbox-local"), null), index, { battery }, { busy }, { connected }, log::add)
                .run(today.atTime(12, 0), SyncSummary())
        }
        assertEquals(emptyList<LocalDate>(), band.deletions)
        assertEquals(0, band.gets)
        assertTrue(log.single().contains("geen opslag"))
        run(band) // the same band with a storage
        assertEquals(listOf(day(10)), band.deletions)
    }

    // ── Without a bucket: a backup outside the phone ────────────────────────

    private val noBucket by lazy { Outbox(File(tmp.root, "outbox-local"), null) }
    private fun proof(place: String = "drive") = BackupProof(File(tmp.root, "proof.json"), place)
    private fun at(day: Int, hour: Int = 12): java.time.Instant = day(day).atTime(hour, 0).toInstant(java.time.ZoneOffset.UTC)

    /** A good backup of all that the phone has now. */
    private fun backUp(day: Int, hour: Int = 12, skip: String = "-") = proof().good(at(day, hour), local.kinds().flatMap { kind ->
        local.keys(kind).filter { "$kind/$it" != skip }.map { BackupProof.id(kind, it, local.gz(kind, it)!!) }
    }.toSet())

    private fun runWith(band: Band, proof: BackupProof? = proof()) = runBlocking {
        BandCleaner(band, local, CleanupState(stateFile), { faults }, noBucket, index, { battery }, { busy }, { connected }, log::add, proof, now = { at(today.dayOfMonth) })
            .run(today.atTime(12, 0), SyncSummary())
    }

    @Test
    fun aDayInTwoGoodBackupsCanGo() {
        val band = full(18)
        backUp(23)
        backUp(24, hour = 11)
        runWith(band)
        assertEquals(log.toString(), listOf(day(18)), band.deletions)
        assertEquals(1, state.clean)
    }

    /** Each line breaks one rule, and then nothing goes. */
    @Test
    fun aBackupThatIsNotCertainKeepsTheDay() {
        val cases = mapOf<String, () -> BackupProof?>(
            "no backup" to { null },
            "never a good one" to { proof() },
            "only one" to { backUp(23); proof() },
            "the first one is too young" to { backUp(23, 13); backUp(24, 11); proof() },
            "the last one is too old" to { backUp(18); backUp(21); proof() },
            "a different place" to { backUp(23); backUp(24, 11); proof("other") },
            "a record is not in it" to { backUp(22); backUp(23, skip = "ble_ppi247/${day(18)}"); proof() },
            "a clock that was ahead" to { backUp(25); backUp(26); proof() },
            "damaged" to { backUp(23); backUp(24, 11); File(tmp.root, "proof.json").writeText("{"); proof() },
            "the record changed after it" to { backUp(23); backUp(24, 11); store(day(18), hr + B(12, 3)); proof() },
        )
        for ((what, make) in cases) {
            for (f in listOf("proof.json", "cleanup.json")) File(tmp.root, f).delete()
            log.clear()
            val band = full(18)
            runWith(band, make())
            assertEquals(what, emptyList<LocalDate>(), band.deletions)
            assertEquals("$what $log", 1, log.size)
        }
    }

    @Test
    fun withoutABucketTheRawFileOfADifferentDayGoesInTheBackupFirst() {
        val band = full(18)
        store(day(18), hr.drop(1))
        backUp(23)
        backUp(24, 11)
        runWith(band)
        assertEquals(emptyList<LocalDate>(), band.deletions)
        val key = local.keys("ble_auto_raw").single()
        val data = local.data("ble_auto_raw", key)!!.asJsonObject
        assertTrue(java.util.Base64.getDecoder().decode(data["file"].asString).contentEquals(bytes(day(18), hr, ppi)))
        backUp(24, 13)
        today = day(25)
        runWith(band)
        assertEquals("only one backup has it", emptyList<LocalDate>(), band.deletions)
        backUp(25, 13)
        today = day(26)
        runWith(band)
        assertEquals(log.toString(), listOf(day(18)), band.deletions)
        assertEquals("one copy", listOf(key), local.keys("ble_auto_raw"))
    }

    /** The band and the phone hold [from]..today. */
    private fun full(from: Int): Band {
        val days = (from..today.dayOfMonth).map(::day)
        days.forEach { store(it) }
        return Band(*days.toTypedArray())
    }

    private fun trusted() = CleanupState(stateFile).run { save(data.copy(clean = BandCleanup.TRUST_AFTER)) }

    /** Nothing went, and the log says why, one time. */
    private fun refuses(band: Band, why: String, read: SyncSummary = SyncSummary()) {
        val before = band.files.size
        run(band, read)
        run(band, read)
        assertEquals(emptyList<LocalDate>(), band.deletions)
        assertEquals(before, band.files.size)
        assertEquals(log.toString(), 1, log.count { why in it })
        assertNull(state.stopped)
    }

    @Test
    fun theOldestDayGoesAndTheRestStays() {
        val band = full(18)
        run(band)
        assertEquals(listOf(day(18)), band.deletions)
        assertEquals((19..24).map(::day), band.days())
        assertEquals(1, state.clean)
        assertNull(state.open)
        assertTrue(log.toString(), log.any { "geslaagd" in it })
    }

    @Test
    fun theBandKeepsTodayAndThreeDays() {
        val band = full(21)
        trusted()
        run(band)
        assertEquals(emptyList<LocalDate>(), band.deletions)
        assertEquals(day(20), BandCleanup.until(today, today.atTime(12, 0)))
        assertNull(BandCleanup.until(today, null))
        assertEquals(day(13), BandCleanup.until(today, day(15).atTime(5, 59)))
        assertEquals(day(14), BandCleanup.until(today, day(15).atTime(6, 0)))
    }

    @Test
    fun oneDayForEachCleanupUntilThreeCleanResultsThenMore() {
        today = day(20)
        val band = full(8)
        val left = mutableListOf<Int>()
        for (d in 20..24) {
            today = day(d)
            if (d > 20) { store(today); band.files["AUTOS1%02d.BPB".format(d)] = bytes(today, hr, ppi) }
            run(band)
            run(band) // a second read on the same day
            left += band.days().first().dayOfMonth
        }
        assertEquals(listOf(9, 10, 11, 14, 17), left)
        assertEquals(5, band.deletions.size)
    }

    @Test
    fun aReadWithNothingToDoDownloadsNothing() {
        val band = full(22)
        run(band)
        assertEquals(3, band.gets)
        run(band)
        today = day(25) // the 22nd is not old enough
        run(band)
        assertEquals(3, band.gets)
        today = day(26)
        run(band)
        assertEquals(listOf(day(22)), band.deletions)
        assertEquals(3 + 3 + 2, band.gets)
    }

    @Test
    fun onlyACompleteReadAllowsADeletion() {
        refuses(full(18), "niet compleet", SyncSummary(errors = 1))
        stateFile.delete(); log.clear()
        refuses(full(18), "niet compleet", SyncSummary(open = 1))
    }

    @Test
    fun aReadErrorOfTheDayOrOfA247FileKeepsTheDay() {
        assertEquals("ble_sleep/2026-11-18", BandCleanup.fault(setOf("ble_sleep/2026-11-18"), day(18)))
        assertNull(BandCleanup.fault(setOf("ble_sleep/2026-11-18"), day(17)))
        assertNotNull(BandCleanup.fault(setOf("ble_training/2026-11-18_U-0-X@77"), day(18)))
        assertNotNull(BandCleanup.fault(setOf("ble_hr247:/U/0/AUTOS/AUTOS003.BPB"), day(18)))
        assertNotNull(BandCleanup.fault(setOf("ble_training:?"), day(18)))
        assertNotNull(BandCleanup.fault(setOf("ble_new/x"), day(18)))
        assertNull(BandCleanup.fault(setOf("leeg/ble_sleep/2026-11-18"), day(18)))
        faults = setOf("ble_sleep/2026-11-18")
        refuses(full(18), "leesfout in ble_sleep/2026-11-18")
    }

    @Test
    fun aRecordThatWaitsForItsUploadKeepsTheDay() {
        assertTrue(BandCleanup.waits(listOf("raw/ble_hr247/2026-11-20.json.nh"), day(20)))
        assertTrue(BandCleanup.waits(listOf("raw/ble_training/2026-11-11_U-0-X.json.nh"), day(20)))
        assertTrue(BandCleanup.waits(listOf("raw/_phone_parts/ble_nightly_recharge.2026-11-20.0a1b.json.nh"), day(20)))
        assertTrue(BandCleanup.waits(listOf("raw/ble_new/unknown.json.nh"), day(20)))
        assertFalse(BandCleanup.waits(listOf("raw/ble_hr247/2026-11-21.json.nh"), day(20)))
        assertFalse(BandCleanup.waits(emptyList(), day(20)))
        assertTrue(BandCleanup.waits(listOf("raw/ble_auto_raw/2019-01-01_ab.json.nh"), day(20)))
        outbox.record("ble_sleep", "2026-11-17", "test", mapOf("v" to 1))
        refuses(full(18), "wachten nog gegevens op de upload")
    }

    @Test
    fun aDayThatIsDifferentOnThePhoneStaysUntilItsRawFileIsInTheStorage() {
        val changed = listOf(
            // The number of samples or blocks.
            hr.drop(1) to ppi, hr to ppi.drop(1), listOf(B(0, 1), B(8, 4), B(23, 9)) to ppi, hr to listOf(B(0, 9), B(23, 129, 900)),
            hr.map { it.copy(hour = it.hour.coerceAtLeast(1)) } to ppi, emptyList<B>() to ppi, hr to emptyList(),
            // The same numbers, a different content.
            hr.map { if (it.hour == 8) it.copy(v = 61) else it } to ppi, hr.map { if (it.hour == 8) it.copy(trigger = 2) else it } to ppi,
            hr to ppi.map { it.copy(v = it.v + 1) }, hr to ppi.map { it.copy(err = 8) }, hr to ppi.map { it.copy(status = 3) }, hr to ppi.map { it.copy(trigger = 2) },
        )
        for ((h, p) in changed) {
            stateFile.delete(); log.clear(); today = day(24); bucket.clear(); File(tmp.root, "outbox").deleteRecursively()
            File(tmp.root, "outbox/pending").mkdirs()
            val box = Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { m, _ -> m })
            val band = full(18)
            store(day(18), h, p)
            suspend fun clean() = BandCleaner(band, local, CleanupState(stateFile), { faults }, box, index, { battery }, { busy }, { connected }, log::add).run(today.atTime(12, 0), SyncSummary())
            runBlocking { clean() }
            assertEquals("$h $p", emptyList<LocalDate>(), band.deletions)
            assertEquals(1, box.pending().size)
            assertEquals(log.toString(), 1, log.count { "${day(18)} blijft op de Loop: ble_" in it && "Het ruwe bestand gaat eerst naar de opslag" in it })
            box.pending().forEach { (name, file) -> box.done(file, box.sealed(file)!!, name, "e") }
            runBlocking { clean() } // the same day: not again
            assertEquals(0, band.deletions.size)
            today = day(25)
            runBlocking { clean() }
            assertEquals(listOf(day(18)), band.deletions)
        }
        stateFile.delete(); log.clear(); today = day(24)
        store(day(18), hr + B(12, 3), ppi + B(12, 3)) // more blocks on the phone is good
        val band = Band(day(18), day(24))
        run(band)
        assertEquals(listOf(day(18)), band.deletions)
        assertEquals(emptyList<String>(), raws())
    }

    @Test
    fun theLogNamesTheBlockAndItsSamplesWithoutTheValues() {
        val file = AutoDay.parse(bytes(day(18)))
        fun phone(h: List<B>, p: List<B>) = store(day(18), h, p).let { BandCleanup.difference(file, AutoDay.onPhone(local, day(18))) }
        assertNull(phone(hr, ppi))
        assertEquals("ble_hr247 blok 08:05:06.250: Loop 5 metingen, telefoon 4", phone(hr.map { if (it.hour == 8) it.copy(n = 4) else it }, ppi))
        assertEquals("ble_ppi247 blok 23:05:06.250: Loop 130 metingen, telefoon 130, met een andere inhoud", phone(hr, ppi.map { if (it.hour == 23) it.copy(v = 901) else it }))
        assertEquals("ble_hr247 blok 00:05:06.250: Loop 1 metingen, telefoon geen blok (en 2 andere blokken)", phone(emptyList(), ppi))
    }

    @Test
    fun eachUnknownFieldAndEachByteWithoutAnExplanationIsADifference() {
        val d = day(18)
        val date = 1 to datePb(d)
        val b = B(0, 2)
        val x = 9 to 1
        fun hrIn(t: ByteArray) = 2 to TestPb.msg(1 to 1, 2 to t, 3 to TestPb.packed(listOf(60, 60)))
        assertNull(AutoDay.parse(bytes(d)).extra)
        val cases = mapOf(
            "9" to TestPb.msg(date, x),
            "1.9" to TestPb.msg(1 to TestPb.msg(1 to d.year, 2 to 11, 3 to 18, x)),
            "2.9" to TestPb.msg(date, 2 to hrPb(b, x)),
            "2.2.9" to TestPb.msg(date, hrIn(TestPb.msg(*time(1), x))),
            "3.9" to TestPb.msg(date, 3 to ppiPb(b) + TestPb.msg(x)),
            "3.2.9" to TestPb.msg(date, 3 to TestPb.msg(2 to TestPb.msg(*time(1), x))),
            "3.3.9" to TestPb.msg(date, 3 to ppiPb(b, x)),
            // A field that must come one time: the value of the first one is not all.
            "1" to TestPb.msg(date, date),
            "2.2" to TestPb.msg(date, 2 to hrPb(b, 2 to TestPb.msg(*time(2)))),
            // No unknown field, but a longer form of a number than necessary.
            "?" to TestPb.msg(date, 2 to TestPb.msg(1 to 1, 2 to TestPb.msg(*time(1)), 3 to byteArrayOf(0xBC.toByte(), 0))),
        )
        for ((path, file) in cases) assertTrue("$path: ${AutoDay.parse(file).extra}", AutoDay.parse(file).extra.orEmpty().startsWith("onbekende velden $path ("))
        // Two values in the shorter form without a length hide the 2 bytes of the unknown field in the total.
        val short = 2 to TestPb.msg(1 to 1, 2 to TestPb.msg(*time(1)), 3 to 60)
        assertEquals("onbekende velden 9 (0 bytes)", AutoDay.parse(TestPb.msg(date, short, short, x)).extra)
        assertEquals("onbekende velden 9 (12 bytes)", AutoDay.parse(bytes(d) + TestPb.msg(9 to ByteArray(10))).extra)
    }

    /** Each block agrees, and the file has a field that the app does not know. */
    @Test
    fun aFileWithBytesThatTheAppDoesNotStoreGoesAsARawFileFirst() {
        val band = full(18)
        val file = bytes(day(18)) + TestPb.msg(9 to ByteArray(10))
        band.files["AUTOS000.BPB"] = file
        run(band)
        assertEquals(emptyList<LocalDate>(), band.deletions)
        assertEquals(listOf("raw/ble_auto_raw/${day(18)}_${sha256Hex(file)}.json.nh"), raws())
        assertTrue(log.toString(), log.any { "onbekende velden 9 (12 bytes)" in it })
        // The envelope holds the exact bytes.
        val sealed = outbox.sealed(outbox.pending().single().second)!!
        val data = com.google.gson.JsonParser.parseString(String(java.util.zip.GZIPInputStream(sealed.copyOfRange(Sealer.MAGIC.size, sealed.size).inputStream()).readBytes()))
            .asJsonObject.getAsJsonObject("data")
        assertTrue(java.util.Base64.getDecoder().decode(data["file"].asString).contentEquals(file))
        assertEquals("${day(18)}" to sha256Hex(file), data["date"].asString to data["sha256"].asString)
        // Without a confirmed upload, the day stays.
        today = day(25)
        run(band)
        assertEquals(emptyList<LocalDate>(), band.deletions)
        assertEquals(1, log.count { "wachten nog gegevens op de upload" in it })
        upload()
        // The file changed on the band after the upload: the new version goes first too.
        today = day(26)
        band.files["AUTOS000.BPB"] = file + TestPb.msg(9 to 5)
        run(band)
        assertEquals(emptyList<LocalDate>(), band.deletions)
        assertEquals(1, raws().size)
        upload()
        assertEquals(2, bucket.size)
        today = day(27)
        run(band)
        assertEquals(listOf(day(18)), band.deletions)
        assertNull(state.stopped)
    }

    @Test
    fun aRawFileThatIsInTheStorageAlreadyIsNoProblem() {
        val band = full(18)
        store(day(18), hr.drop(1))
        run(band)
        upload()
        // The app lost its index: the storage refuses the same name, thus it gets a name of its own.
        File(tmp.root, "outbox").deleteRecursively()
        val again = Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { m, _ -> m })
        val key = bucket.keys.single().removePrefix("raw/ble_auto_raw/").removeSuffix(".json.nh")
        again.record("ble_auto_raw", key, "test", mapOf("v" to 1))
        assertFalse(again.uploaded("ble_auto_raw", key))
        uploadPending(again, object : ObjectStore {
            override fun put(name: String, body: ByteArray, condition: PutIf): String? { if (name in bucket) throw PutRefused(name); bucket[name] = body; return "e" }
        }, null) {}
        assertTrue(again.uploaded("ble_auto_raw", key))
        assertTrue(bucket.keys.any { it.startsWith("raw/_phone_parts/ble_auto_raw.${day(18)}_") })
    }

    @Test
    fun whenEachDayIsDifferentTheCleanupKeepsItsSpeed() {
        val band = full(15)
        (15..24).forEach { store(day(it), hr.drop(1)) }
        val left = (24..27).map { d ->
            today = day(d)
            run(band)
            upload()
            band.days().first().dayOfMonth
        }
        assertEquals(listOf(15, 16, 17, 18), left)
    }

    @Test
    fun aCopyThatIsAbsentDamagedOrOfADifferentDayDoesNotCount() {
        val band = full(18)
        val file = File(local.dir, "ble_ppi247/${day(18)}.json")
        val good = file.readText()
        for (text in listOf(null, good.dropLast(40), good.replace("${day(18)}", "${day(19)}"), "")) {
            stateFile.delete(); log.clear()
            outbox.pending().forEach { it.second.delete() }
            if (text == null) file.delete() else file.writeText(text)
            refuses(band, "${day(18)} blijft op de Loop: ble_ppi247")
        }
    }

    @Test
    fun anOlderDayThatMustStayKeepsAllDaysAfterIt() {
        val band = full(17)
        trusted()
        store(day(18), hr.drop(1))
        run(band)
        assertEquals(listOf(day(17)), band.deletions)
        assertEquals(1, log.count { "${day(18)} blijft op de Loop: ble_hr247 blok 00:05:06.250: Loop 1 metingen, telefoon geen blok" in it })
        today = day(25)
        run(band)
        run(band)
        assertEquals(1, band.deletions.size)
        assertEquals("one line for each day", 2, log.count { "${day(18)} blijft" in it })
        upload()
        today = day(26)
        run(band)
        assertEquals(listOf(day(17), day(20)), band.deletions)
    }

    @Test
    fun aFileWithAWrongDateGoesAsARawFileFirst() {
        // The band lost its clock: the newest file name holds the year 2019, and the phone has no copy.
        val band = full(18)
        val old = LocalDate.of(2019, 1, 1)
        band.files["AUTOS900.BPB"] = bytes(old)
        refuses(band, "2019-01-01 blijft op de Loop")
        upload()
        today = day(25)
        run(band)
        assertEquals(listOf(old), band.deletions)
        today = day(26)
        run(band)
        assertEquals(listOf(old, day(18)), band.deletions)
    }

    @Test
    fun aDateInTheFutureStaysAndDoesNotStopTheCleanup() {
        val band = full(18)
        band.files["AUTOS900.BPB"] = bytes(LocalDate.of(2031, 1, 1))
        run(band)
        assertEquals(listOf(day(18)), band.deletions)
        assertEquals(LocalDate.of(2031, 1, 1), band.days().last())
        assertEquals(1, state.clean)
    }

    @Test
    fun aSecondFileOfTheDayCountsToo() {
        val band = full(18)
        band.files["AUTOS900.BPB"] = band.files.getValue("AUTOS000.BPB")
        band.files["AUTOS000.BPB"] = bytes(day(18), listOf(B(5, 1)), emptyList())
        refuses(band, "ble_hr247 blok 05:05:06.250: Loop 1 metingen, telefoon geen blok")
        assertEquals("both files", 2, raws().size)
        // One of the two changed after the upload.
        upload()
        band.files["AUTOS000.BPB"] = bytes(day(18), listOf(B(5, 2)), emptyList())
        today = day(25)
        run(band)
        assertEquals(emptyList<LocalDate>(), band.deletions)
        assertEquals(1, raws().size)
        // The first file agrees with the phone, and the second one does not.
        for (second in listOf(bytes(day(18), listOf(B(6, 1)), emptyList()), TestPb.msg(1 to datePb(day(18)), 9 to 1))) {
            stateFile.delete(); log.clear(); upload()
            refuses(full(18).apply { files["AUTOS900.BPB"] = second }, "${day(18)} blijft op de Loop")
        }
    }

    @Test
    fun aFileThatTheAppCannotReadStopsTheCleanup() {
        val good = bytes(day(22), hr, ppi)
        for (bad in listOf(ByteArray(0), good.copyOf(good.size - 1), byteArrayOf(1, 2, 3), TestPb.msg(2 to hrPb(hr[0])))) {
            stateFile.delete(); log.clear()
            refuses(full(18).apply { files["AUTOS004.BPB"] = bad }, "AUTOS004.BPB op de Loop is onleesbaar")
        }
    }

    @Test
    fun aFileThatTheSdkDeletesButDoesNotReadStopsTheCleanup() {
        for (name in listOf("AUTOS1000.BPB", "OTHER.BPB", "20261118/")) {
            stateFile.delete(); log.clear()
            refuses(full(18).apply { files[name] = bytes(day(18), hr, ppi) }, "onbekend bestand $name")
        }
    }

    @Test
    fun aLowOrUnknownBatteryStopsTheCleanup() {
        battery = 20
        refuses(full(18), "te laag")
        battery = null
        refuses(full(18), "onbekend")
        battery = 21
        val band = full(18)
        run(band)
        assertEquals(1, band.deletions.size)
    }

    @Test
    fun aTrainingOrALiveMeasurementStopsTheCleanup() {
        busy = true
        val idle = full(18)
        refuses(idle, "live-meting")
        assertEquals(0, idle.gets)
        // It starts during the count: no more downloads.
        busy = false
        val days = (18..24).map(::day).toTypedArray()
        val band = object : Band(*days) {
            override suspend fun get(name: String) = super.get(name).also { if (gets == 2) busy = true }
        }
        run(band)
        assertEquals(2, band.gets)
        assertEquals(emptyList<LocalDate>(), band.deletions)
        // It starts at the last file of the count.
        busy = false
        stateFile.delete()
        val late = object : Band(*days) {
            override suspend fun get(name: String) = super.get(name).also { if (gets == 7) busy = true }
        }
        run(late)
        assertEquals(emptyList<LocalDate>(), late.deletions)
    }

    @Test
    fun aRemainingDayThatChangedStopsTheCleanupForGood() {
        val changes = listOf<(Band) -> Unit>(
            { b -> b.files["AUTOS001.BPB"] = bytes(day(19), hr.drop(1), ppi) },
            { b -> b.files["AUTOS001.BPB"] = bytes(day(19), hr, ppi.drop(1)) },
            { b -> b.files["AUTOS001.BPB"] = bytes(day(19), hr, listOf(B(0, 9), B(23, 129, 900))) },
            { b -> b.files["AUTOS001.BPB"] = bytes(day(19), hr + B(12, 1), ppi) },
            { b -> b.files.remove("AUTOS003.BPB") },
            { b -> b.files["AUTOS006.BPB"] = bytes(day(24), hr, ppi.drop(1)) },
            { b -> b.files["AUTOS006.BPB"] = bytes(day(24), hr, listOf(B(0, 9), B(23, 129, 900))) },
            // The same totals, or more, but one block from before is not there or has a different content.
            { b -> b.files["AUTOS001.BPB"] = bytes(day(19), hr.map { it.copy(v = 61) }, ppi) },
            { b -> b.files["AUTOS005.BPB"] = bytes(day(23), hr.drop(1) + B(12, 9) + B(13, 9), ppi) },
            { b -> b.files["AUTOS006.BPB"] = bytes(day(24), hr.map { it.copy(n = it.n + 1, v = 61) }, ppi) },
            { b -> b.files["AUTOS006.BPB"] = bytes(day(24), hr, ppi.map { it.copy(status = 0) } + B(13, 9)) },
            { b -> b.files.remove("AUTOS006.BPB") }, // today
            { b -> b.files["AUTOS006.BPB"] = bytes(day(24), hr.drop(1), ppi) },
        )
        for (change in changes) {
            stateFile.delete(); log.clear()
            val days = (18..24).map(::day)
            days.forEach { store(it) }
            val band = object : Band(*days.toTypedArray()) {
                override suspend fun delete(until: LocalDate) { super.delete(until); change(this) }
            }
            today = day(24)
            run(band)
            assertNotNull(state.stopped)
            assertEquals(1, log.count { "FOUT bij het opruimen" in it && "zijn andere dagen veranderd: 2026-11-" in it })
            val gets = band.gets
            today = day(25)
            run(band)
            run(band)
            assertEquals(1, band.deletions.size)
            assertEquals(gets, band.gets)
            assertEquals(1, log.count { "staat uit" in it })
        }
    }

    @Test
    fun aDeletedDayThatIsStillThereGetsTwoMoreTries() {
        val band = full(18)
        val days = band.files.values.toList()
        fun stubborn(works: () -> Boolean) = object : Band() {
            init { days.forEachIndexed { i, b -> files["AUTOS%03d.BPB".format(i)] = b } }
            override suspend fun delete(until: LocalDate) { if (works()) super.delete(until) else deletions += until }
        }
        val dead = stubborn { false }
        for (d in 24..29) {
            today = day(d)
            run(dead); run(dead)
            assertEquals(d >= 26, state.stopped != null)
        }
        assertEquals(3, dead.deletions.size)
        assertEquals(2, log.count { "staat nog op de Loop na het wissen, er is niets verloren" in it })
        // A deletion that something interrupted is not such a result.
        stateFile.delete()
        val cut = object : Band() {
            init { days.forEachIndexed { i, b -> files["AUTOS%03d.BPB".format(i)] = b } }
            override suspend fun delete(until: LocalDate) { deletions += until; throw IOException("lost") }
        }
        for (d in 24..29) { today = day(d); run(cut) }
        assertEquals(6, cut.deletions.size)
        assertNull(state.stopped)
        // One good result starts the count again.
        stateFile.delete()
        var n = 0
        val shaky = stubborn { ++n % 3 == 0 }
        for (d in 24..29) { today = day(d); run(shaky) }
        assertNull(state.stopped)
        assertEquals(6 to 2, shaky.deletions.size to state.clean)
    }

    @Test
    fun aFactoryResetEndsTheCheckOfAnOpenDeletion() {
        for (known in listOf(true, false)) {
            stateFile.delete(); log.clear(); today = day(24)
            val days = (17..24).map(::day)
            days.forEach { store(it) }
            val band = object : Band(*days.toTypedArray()) {
                override suspend fun delete(until: LocalDate) { deletions += until; throw IOException("lost") }
            }
            run(band)
            assertNotNull(state.open)
            band.files.clear()
            band.files["AUTOS000.BPB"] = bytes(day(25), hr.take(1), emptyList())
            today = day(25)
            if (known) assertTrue(CleanupState(stateFile).reset(index))
            run(band)
            assertEquals(known, state.stopped == null)
        }
        // A reset gives no new life to a cleanup that stopped.
        CleanupState(stateFile).reset(index)
        assertNotNull(state.stopped)
        stateFile.delete()
        assertFalse(CleanupState(stateFile).reset(index))
        assertFalse(stateFile.exists())
    }

    @Test
    fun theLoopScreenSaysItOnlyWhenOldDataStaysForALongTime() {
        assertNull(BandCleanup.notice(CleanupState.Data()))
        assertNotNull(BandCleanup.notice(CleanupState.Data(stopped = "x")))
        // A file that the app cannot read, on three days.
        val band = full(18).apply { files["AUTOS004.BPB"] = ByteArray(0) }
        for (d in 24..26) {
            assertNull(BandCleanup.notice(state))
            today = day(d)
            run(band); run(band)
        }
        assertNotNull(BandCleanup.notice(state))
        band.files["AUTOS004.BPB"] = bytes(day(22))
        today = day(27)
        run(band)
        assertNull(BandCleanup.notice(state))
        // A read error that the app gave up keeps one day.
        faults = setOf("ble_sleep/2026-11-19")
        for (d in 28..30) { assertNull(BandCleanup.notice(state)); today = day(d); run(band) }
        assertNotNull(BandCleanup.notice(state))
        // A different day, or a battery that is low, does not count.
        stateFile.delete()
        for (d in 24..29) { today = day(d); faults = setOf("ble_sleep/2026-11-${if (d % 2 == 0) 19 else 20}"); run(Band(day(if (d % 2 == 0) 19 else 20), day(30))) }
        assertNull(BandCleanup.notice(state))
        stateFile.delete(); faults = emptySet(); battery = 10
        for (d in 24..29) { today = day(d); run(band) }
        assertNull(BandCleanup.notice(state))
    }

    @Test
    fun theFactsOfTheConnection() {
        val gate = BandGate()
        assertNull(gate.level)
        gate.battery(80)
        assertEquals(80, gate.level)
        gate.connecting()
        assertNull(gate.level)
        assertFalse(gate.busy(openExercise = false, waiting = 0, training = false, live = false))
        assertTrue(gate.busy(openExercise = true, waiting = 0, training = false, live = false))
        assertTrue(gate.busy(openExercise = false, waiting = 1, training = false, live = false))
        assertTrue(gate.busy(openExercise = false, waiting = 0, training = true, live = false))
        assertTrue(gate.busy(openExercise = false, waiting = 0, training = false, live = true))
    }

    /** The SDK classes do not load here, thus the text of the source is the only check of these calls. */
    @Test
    fun theSourceDeletesOnlyTheAutomaticSamplesAndGivesTheRealFacts() {
        val sources = File("src/main/java").walk().filter { it.extension == "kt" }.associate { it.name to it.readText().replace(Regex("//.*|/\\*[\\s\\S]*?\\*/"), "") }
        val all = sources.values.joinToString("\n")
        assertEquals(listOf("deleteStoredDeviceData(id, PolarStoredDataType.AUTO_SAMPLE, until)"),
            Regex("""\w*(?:delete|remove)\w*(?:Device|Directory|Exercise|Recording|Offline|Folder|Data)\w*\([^)]*\)""").findAll(all).map { it.value }.toList())
        assertEquals(setOf("AUTO_SAMPLE"), Regex("""PolarStoredDataType\.(\w+)""").findAll(all).map { it.groupValues[1] }.filter { it != "*" }.toSet())
        assertFalse(Regex("""api\.(delete|remove|doFactoryReset|doRestart|writeFile)(?!StoredDeviceData)""").containsMatchIn(all))
        val loop = sources.getValue("Loop.kt")
        assertEquals(1, Regex("""BandCleaner\(""").findAll(all.replace("class BandCleaner(", "")).count())
        assertTrue("val bandBusy = { gate.busy(openExercise, waiting.value, TrainingState.running.value, LiveBand.wanted) }" in loop)
        assertTrue("retries::ids, outbox, index, gate::level," in loop)
        assertTrue(Regex("""gate::level,\s+bandBusy, \{ connected\.value }, log, openBackup\(\),\s+\)\.run\(started, summary\)""").containsMatchIn(loop))
        // Without a bucket, only a backup outside the phone counts.
        assertTrue("openBackup = { if (cfg.hasStorage) null else Backups.safe(ctx) }," in sources.getValue("SyncWorker.kt"))
        assertTrue("uri?.takeIf { !gone && !onPhone(it) }" in sources.getValue("Backups.kt"))
        // The firmware version: one call, of this file, as the last step after the data and the cleanup.
        assertEquals("/DEVICE.BPB", BandFirmware.PATH)
        assertEquals(1, Regex("""BandFirmware\.read\(""").findAll(all).count())
        val firmware = Regex("""if \(!bandBusy\(\)\) summary\.firmware = BandFirmware\.read\(log\) \{ api\.getFile\(deviceId, BandFirmware\.PATH\) }\s+} finally \{""").find(loop)
        assertTrue(firmware != null && firmware.range.first > loop.indexOf(").run(started, summary)") && firmware.range.first > loop.indexOf(".days(SdkFiles("))
        assertTrue(loop.indexOf(").run(started, summary)") > loop.indexOf(".days(SdkFiles(") && ".days(SdkFiles(" in loop)
        // The full class: the date goes to the SDK as it is.
        assertEquals("""private class SdkAutoFiles(private val id: String) : AutoFiles {
            override suspend fun names() = api.getFileList(id, BandCleaner.FOLDER, false)
            override suspend fun get(name: String) = api.getFile(id, BandCleaner.FOLDER + name)
            override suspend fun delete(until: LocalDate) = api.deleteStoredDeviceData(id, PolarStoredDataType.AUTO_SAMPLE, until)
            }""".replace(Regex("\\s+"), " "), ("private class SdkAutoFiles(" + loop.substringAfter("private class SdkAutoFiles(").substringBefore("\n    }\n") + "\n}").replace(Regex("\\s+"), " "))
        // Each connection forgets the battery before it starts, and only the callback of the band gives a value.
        assertTrue(Regex("""fun <T> session\([^{]*\{\s+progress\.value = "[^"]*"\s+connect\(deviceId\)""").containsMatchIn(loop))
        assertTrue(Regex("""gate\.connecting\(\)\s+api\.connectToDevice\(""").containsMatchIn(loop))
        assertTrue(Regex("""fun batteryLevelReceived\(identifier: String, level: Int\) \{[^}]*gate\.battery\(level\)""").containsMatchIn(loop))
        assertEquals(1, Regex("""gate\.battery\(""").findAll(loop).count())
        assertTrue("if (own && control && local != null) {" in loop)
        assertTrue("if (setUp == false && cleanup.reset(index))" in loop)
    }

    /** The band can use the name of a deleted file again: an old date in the index can hide the new file. */
    @Test
    fun aDeletionAndAResetClearTheDatesOfTheFiles() {
        fun fill() = index.update(listOf(AutoEntry("AUTOS000.BPB", 9, "9", true)), mapOf("AUTOS000.BPB" to day(18)))
        fill()
        val days = (18..24).map(::day)
        days.forEach { store(it) }
        var atDeletion: Boolean? = null
        val band = object : Band(*days.toTypedArray()) {
            override suspend fun delete(until: LocalDate) { atDeletion = index.isEmpty; super.delete(until) }
        }
        run(band)
        assertEquals(listOf(day(18)), band.deletions)
        assertEquals("before the deletion, for a stop in the middle", true, atDeletion)
        fill()
        run(band) // the same day: no deletion
        assertFalse(index.isEmpty)
        CleanupState(stateFile).reset(index)
        assertTrue(index.isEmpty)
    }

    /** The parts of a read that need the SDK or Android: the text of the source is the only check. */
    @Test
    fun theSourceGivesTheRealFilesAndRunsTheStepsInOrder() {
        fun source(name: String) = File("src/main/java/nl/neverhealth/loop/$name").readText().replace(Regex("//.*|/\\*[\\s\\S]*?\\*/"), "").replace(Regex("\\s+"), " ")
        val loop = source("Loop.kt")
        assertTrue("""
            override suspend fun autoFile(name: String) = api.getFile(id, BandCleaner.FOLDER + name)
            override fun autoDate(file: ByteArray): LocalDate = PbAutomaticSampleSessions.parseFrom(file).day.let { LocalDate.of(it.year, it.month, it.day) }
            override fun autoHr(file: ByteArray) = Polar247HrSamplesData.fromProto(PbAutomaticSampleSessions.parseFrom(file))
            override fun autoPpi(file: ByteArray) = PbAutomaticSampleSessions.parseFrom(file).let { f ->
                val date = LocalDate.of(f.day.year, f.day.month, f.day.day)
                f.ppiSamplesList.map { Polar247PPiSamplesData(date, fromPbPPiDataSamples(it)) }
            }""".trim().replace(Regex("\\s+"), " ") in loop)
        val steps = listOf("val index = openIndex()", "cleanup.reset(index)", ".days(SdkFiles(deviceId), fromDate, started.toLocalDate(), index, steps)", " onData(summary) ", "BandCleaner( ")
            .map { step -> loop.indexOf(step).also { assertTrue(step, it > 0 && it == loop.lastIndexOf(step)) } }
        assertEquals(steps.sorted(), steps)
        val worker = source("SyncWorker.kt")
        assertTrue("onData = { afterData(); if (it.read) status.lastLoopSync = Instant.now().toString() })" in worker)
        assertTrue("if (stored) return stored = true" in worker)
        val after = worker.substringAfter("fun afterData() {").substringBefore("Loop.sync(")
        assertTrue("ScoreRows.update(" in after && "nightPlanned = runCatching { planNightRead(" in after)
        assertEquals("one plan for each read", 1, Regex("""\{ planNightRead\(""").findAll(worker).count())
        // The setup screen writes the body data to a band after a reset.
        assertTrue(".reset(AutoIndex.get(this@MainActivity, cfg.deviceId))" in source("MainActivity.kt"))
    }

    @Test
    fun newSamplesOfTodayAreNoError() {
        val days = (18..24).map(::day)
        days.forEach { store(it) }
        val band = object : Band(*days.toTypedArray()) {
            override suspend fun delete(until: LocalDate) { super.delete(until);
                files["AUTOS005.BPB"] = bytes(day(23), hr, ppi + B(22, 4))
                files["AUTOS006.BPB"] = bytes(day(24), hr.map { it.copy(n = it.n + 2) } + B(23, 1), ppi) // a block grows, and a new one comes
            }
        }
        run(band)
        assertNull(state.stopped)
        assertEquals(1, state.clean)
    }

    @Test
    fun aLostConnectionDuringTheDeletionIsCheckedBeforeTheNextOne() {
        for (gone in listOf(true, false)) {
            stateFile.delete(); log.clear(); connected = true; today = day(24)
            val days = (17..24).map(::day)
            days.forEach { store(it) }
            val band = object : Band(*days.toTypedArray()) {
                override suspend fun delete(until: LocalDate) {
                    if (gone) super.delete(until) else deletions += until
                    if (deletions.size == 1) connected = false // the SDK hides the error
                }
            }
            run(band)
            assertNotNull(state.open)
            assertEquals(0, state.clean)
            connected = true
            run(band) // the same day: only the check
            assertEquals(1, band.deletions.size)
            assertNull(state.open)
            assertNull(state.stopped)
            assertEquals(if (gone) 1 else 0, state.clean)
            assertEquals(0, state.kept)
        }
    }

    @Test
    fun aLossDuringAnInterruptedDeletionStopsTheCleanupForGood() {
        val days = (17..24).map(::day)
        days.forEach { store(it) }
        val band = object : Band(*days.toTypedArray()) {
            override suspend fun delete(until: LocalDate) { super.delete(until); files.remove("AUTOS003.BPB"); throw IOException("lost") }
        }
        run(band)
        assertNull(state.stopped)
        today = day(25)
        run(band)
        assertNotNull(state.stopped)
        assertEquals(1, band.deletions.size)
    }

    @Test
    fun anEmptyListAfterTheDeletionIsNoProof() {
        val days = (18..24).map(::day)
        days.forEach { store(it) }
        var hide = false
        val band = object : Band(*days.toTypedArray()) {
            override suspend fun names() = if (hide) emptyList() else super.names()
            override suspend fun delete(until: LocalDate) { super.delete(until); hide = true }
        }
        run(band)
        assertNull(state.stopped)
        assertNotNull(state.open)
        hide = false
        run(band)
        assertEquals(1, state.clean)
    }

    @Test
    fun whenAndroidStopsTheJobNothingMoreHappens() {
        val days = (18..24).map(::day)
        days.forEach { store(it) }
        for (at in listOf("get", "delete")) {
            stateFile.delete(); log.clear()
            var job: Job? = null
            val band = object : Band(*days.toTypedArray()) {
                override suspend fun get(name: String) = super.get(name).also { if (at == "get" && gets == 2) currentCoroutineContext().cancel() }
                // The SDK catches the stop of the job.
                override suspend fun delete(until: LocalDate) { super.delete(until); currentCoroutineContext().cancel() }
            }
            var stopped = false
            runBlocking {
                job = launch {
                    try { clean(band) } catch (e: CancellationException) { stopped = true; throw e }
                }
            }
            assertTrue(job!!.isCancelled && stopped)
            assertEquals(if (at == "get") 2 else 7, band.gets)
            assertEquals(if (at == "get") 0 else 1, band.deletions.size)
            assertEquals(at == "delete", state.open?.finished == false)
        }
    }

    @Test
    fun aCleanupThatIsInterruptedEachTimeStopsForThatDay() {
        val days = (18..24).map(::day)
        days.forEach { store(it) }
        val band = object : Band(*days.toTypedArray()) {
            override suspend fun get(name: String): ByteArray { super.get(name); throw IOException("busy") }
        }
        repeat(6) { run(band) }
        assertEquals(BandCleaner.MAX_TRIES, band.gets)
        assertEquals(1, log.count { "onderbroken: IOException" in it })
        assertEquals(1, log.count { "vandaag al 3 keer" in it })
    }

    @Test
    fun aDamagedStateStopsTheCleanup() {
        for (text in listOf("{", "")) {
            stateFile.writeText(text)
            assertNotNull(state.stopped)
        }
        val band = full(18)
        run(band)
        assertEquals(0, band.gets)
    }

    @Test
    fun theStateIsOnTheDiskBeforeTheDeletion() {
        val days = (18..24).map(::day)
        days.forEach { store(it) }
        var open: CleanupState.Open? = null
        run(object : Band(*days.toTypedArray()) {
            override suspend fun delete(until: LocalDate) { open = state.open; super.delete(until) }
        })
        assertEquals(listOf("${day(18)}"), open!!.days)
        assertEquals(7, open!!.before.size)
        assertEquals(listOf(5, null, 5), listOf(open!!.before["${day(19)}"]!!.blocks, open!!.before["${day(22)}"]!!.open, open!!.before["${day(23)}"]!!.open!!.size))
    }

    @Test
    fun theLoopScreenAsksForHelpOnlyWhenTheBandIsAlmostFull() {
        assertFalse(BandCleanup.almostFull(null))
        assertFalse(BandCleanup.almostFull(3L to 15L))
        assertTrue(BandCleanup.almostFull(2L to 15L))
    }
}
