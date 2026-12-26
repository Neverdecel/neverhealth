package nl.neverhealth.loop

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDate

/** The phone copy as the only copy: no hidden error replaces a good record or a good score row (all data synthetic). */
class NoMemoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val day = LocalDate.of(2026, 11, 10)
    private val old = day.minusDays(40)
    private val log = mutableListOf<String>()

    /** The app stops here: not an [Exception]. */
    private class Stop : Error()

    /** The memory runs out in the middle of each file that [poor] names. */
    internal class Poor(var poor: (File) -> Boolean = { false }) : Disk() {
        override fun read(file: File): InputStream {
            val s = super.read(file)
            if (!poor(file)) return s
            var left = file.length() / 2
            return object : FilterInputStream(s) {
                override fun read(): Int = if (left-- > 0) super.read() else throw OutOfMemoryError("test")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left <= 0) throw OutOfMemoryError("test")
                    return super.read(b, off, minOf(len.toLong(), left).toInt()).also { left -= it }
                }
            }
        }
    }

    private fun store(disk: Disk, name: String = "a") =
        LocalStore(File(tmp.root, "$name/local"), Archive(File(tmp.root, "$name/archive"), disk), log::add) { day }

    private fun json(s: String): JsonElement = JsonParser.parseString(s)
    private fun hr(d: LocalDate, vararg hours: Int) =
        json("""[{"date":"$d","samples":[${hours.joinToString(",") { """{"startTime":"%02d:00:00.000","hrSamples":[${50 + it}]}""".format(it) }}]}]""")
    private fun hours(e: JsonElement?) = e!!.asJsonArray.flatMap { it.asJsonObject.getAsJsonArray("samples") }.map { it.asJsonObject["startTime"].asString.take(2).toInt() }

    private fun outbox() = Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { m, _ -> m })
    private fun read(s: LocalStore, block: suspend BandRead.() -> Unit): SyncSummary = runBlocking {
        SyncSummary().also { BandRead(outbox(), s, Retries(File(tmp.root, "retries.json")), it, { true }, log::add).block() }
    }

    private fun files(name: String = "a") = File(tmp.root, name).walkTopDown().filter { it.isFile }.associate { it.path to it.readText(Charsets.ISO_8859_1) }

    // ── The records of the band ─────────────────────────────────────────────

    @Test
    fun tooLittleMemoryIsNotAnAbsentRecord() {
        val disk = Poor()
        val s = store(disk)
        s.put("ble_hr247", "$day", "test", hr(day, 1, 2))
        for (h in 1..2) { // two versions in the archive
            s.put("ble_hr247", "$old", "test", hr(old, *IntArray(h) { it }))
            s.prune()
        }
        val before = files()
        disk.poor = { it.name == "$day.json" }
        assertThrows(NoMemory::class.java) { s.data("ble_hr247", "$day") }
        // The older version is no answer: the newest one is there.
        disk.poor = { "~2" in it.name }
        assertThrows(NoMemory::class.java) { s.archive.data("ble_hr247", "$old", log::add) }
        assertThrows(NoMemory::class.java) { s.put("ble_hr247", "$old", "test", hr(old, 9)) }
        assertEquals(before, files())
        assertEquals(emptyList<String>(), log) // no line that says "damaged"
        disk.poor = { false }
        s.put("ble_hr247", "$old", "test", hr(old, 9))
        assertEquals(listOf(0, 1, 9), hours(s.data("ble_hr247", "$old")))
    }

    /** [LocalStore.put] looks if the file is readable: too little memory there does not move a good file to the archive. */
    @Test
    fun aGoodFileDoesNotGoToTheArchiveAsDamaged() {
        val disk = Poor()
        val s = store(disk)
        s.put("ble_hr247", "$day", "test", hr(day, 1, 2))
        val before = files()
        disk.poor = { true }
        assertThrows(NoMemory::class.java) { s.put("ble_hr247", "$day", "test", hr(day, 1)) }
        assertEquals(before, files())
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun aReadWithTooLittleMemoryKeepsTheOldFileAndTheOtherDaysGoOn() {
        val disk = Poor()
        val s = store(disk)
        val next = day.minusDays(1)
        s.put("ble_hr247", "$day", "test", hr(day, 1, 2, 3))
        val file = File(s.dir, "ble_hr247/$day.json")
        val bytes = file.readBytes()
        disk.poor = { it == file }
        val first = read(s) {
            take("ble_hr247", "$day") { hr(day, 9) }
            take("ble_hr247", "$next") { hr(next, 5) }
        }
        assertEquals(1, first.errors)
        assertFalse(first.complete)
        assertTrue(bytes.contentEquals(file.readBytes()))
        assertEquals(listOf(5), hours(s.data("ble_hr247", "$next")))
        assertEquals("ble_hr247 $day: NoMemory te weinig geheugen", log.single())
        // Nothing of this day goes to the upload.
        assertEquals(listOf("raw/ble_hr247/$next.json.nh"), outbox().pending().map { it.first })
        disk.poor = { false }
        val second = read(s) { take("ble_hr247", "$day") { hr(day, 9) } }
        assertTrue(second.complete)
        assertEquals(listOf(1, 2, 3, 9), hours(s.data("ble_hr247", "$day")))
    }

    @Test
    fun aTrainingAndTheCheckOfADayDoNotStopTheRead() {
        val disk = Poor()
        val s = store(disk)
        val key = "${day}_x"
        val session = json("""{"reference":{"fileSize":900},"sessionSummary":"CgA=","exercises":[{"exerciseDataTypes":["EXERCISE_SUMMARY"],"exerciseSummary":"CgA="}]}""")
        s.put("ble_training", key, "test", session)
        s.put("ble_hr247", "${day.minusDays(1)}", "test", hr(day.minusDays(1), 1))
        val before = files()
        disk.poor = { true }
        val none = object : BandFiles {
            override suspend fun autoFile(name: String) = ByteArray(0)
            override fun autoDate(file: ByteArray): LocalDate = error("no file")
            override fun autoHr(file: ByteArray): Any = error("no file")
            override fun autoPpi(file: ByteArray): List<Any> = error("no file")
            override suspend fun trainings(first: LocalDate, last: LocalDate) = listOf(TrainingRef(day, "x", 901) { session })
            override suspend fun sleep(day: LocalDate): Any? = null
            override suspend fun recharge(day: LocalDate): Any? = null
            override suspend fun activity(day: LocalDate): Any? = null
            override suspend fun dayTotals(day: LocalDate): Any? = null
            override suspend fun skinTemperature(day: LocalDate): Any? = null
        }
        val summary = read(s) { days(none, day.minusDays(1), day, AutoIndex(File(tmp.root, "auto.json"), "A"), Steps()) { _, _ -> } }
        assertFalse(summary.complete)
        assertEquals(listOf("ble_training $key", "controle ${day.minusDays(1)}"), log.filter { "NoMemory" in it }.map { it.substringBefore(": ") })
        assertEquals(before, files())
    }

    /** Without its rule, [BandMerge] takes the larger version, and the other one is lost. */
    @Test
    fun aMergeWithTooLittleMemoryDoesNotDropOneVersion() {
        /** [data], but the memory runs out the first [left] times that the merge looks into it. */
        @Suppress("DEPRECATION")
        class Poor(val data: JsonElement, var left: Int) : JsonElement() {
            override fun deepCopy(): JsonElement = data.deepCopy()
            override fun getAsJsonArray(): JsonArray { if (left-- > 0) throw OutOfMemoryError("test"); return data.asJsonArray }
            override fun toString() = data.toString()
        }
        val night = json("""[{"date":"$day","result":{"sleepStartTime":"${day.minusDays(1)}T23:00+01:00","sleepEndTime":"${day}T07:00+01:00"}}]""")
        val nap = json("""[{"date":"$day","result":{"sleepStartTime":"${day}T05:00+01:00","sleepEndTime":"${day}T07:00+01:00"}}]""")
        // One failure, and a failure at each try.
        for (times in listOf(1, Int.MAX_VALUE)) {
            for ((kind, a, b) in listOf(
                Triple("ble_hr247", hr(day, 1, 2, 3), hr(day, 9)), Triple("ble_hr247", hr(day, 9), hr(day, 1, 2, 3)), Triple("ble_sleep", night, nap),
            )) {
                assertThrows(NoMemory::class.java) { BandMerge.combine(kind, Poor(a, times), b) }
                assertThrows(NoMemory::class.java) { BandMerge.combine(kind, a, Poor(b, times)) }
            }
        }
        assertEquals(listOf(1, 2, 3, 9), hours(BandMerge.combine("ble_hr247", hr(day, 1, 2, 3), hr(day, 9))))
        // A correct result is not an error: a read that holds all, an empty read, and an unknown form (the longer text).
        val full = hr(day, 1, 2)
        assertSame(full, BandMerge.combine("ble_hr247", hr(day, 1), full))
        assertSame(full, BandMerge.combine("ble_hr247", full, JsonArray()))
        val odd = json("""[{"date":"$day","other":"a long text without samples"}]""")
        val short = json("""[{"x":1}]""")
        assertSame(odd, BandMerge.combine("ble_hr247", odd, short))
        assertSame(odd, BandMerge.combine("ble_hr247", short, odd))
    }

    /** A damaged file that waits for the upload stays until the copy of the phone is readable. The other files go up. */
    @Test
    fun anUploadWaitsForTheCopyOfThePhone() {
        val disk = Poor()
        val s = store(disk)
        read(s) { take("ble_hr247", "$day") { hr(day, 1) }; take("ble_daily_summary", "$day") { json("""[{"steps":5}]""") } }
        val outbox = outbox()
        val file = outbox.pending().first { "hr247" in it.first }.second
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        val sent = mutableListOf<String>()
        val bucket = object : ObjectStore {
            override fun put(name: String, body: ByteArray, condition: PutIf): String { sent += name; return "e" }
        }
        val again = mutableListOf<LocalDate>()
        val phone = PhoneCopy({ kind, key -> s.data(kind, key) }, again::add)
        disk.poor = { true }
        assertEquals(1, uploadPending(outbox, bucket, phone, log::add))
        assertEquals(listOf("raw/ble_daily_summary/$day.json.nh"), sent)
        assertTrue(file.exists())
        assertEquals(emptyList<LocalDate>(), again)
        disk.poor = { false }
        assertEquals(1, uploadPending(outbox, bucket, phone, log::add))
        assertEquals("raw/ble_hr247/$day.json.nh", sent.last())
    }

    /** The copy of the phone is readable, but the memory runs out when the outbox makes the file again. */
    @Test
    fun anUploadThatCannotMakeAFileAgainSendsTheOthers() {
        val s = store(Disk())
        read(s) { take("ble_hr247", "$day") { hr(day, 1) }; take("ble_daily_summary", "$day") { json("""[{"steps":5}]""") } }
        var poor = true
        val outbox = Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { m, _ -> if (poor) throw OutOfMemoryError("test") else m })
        val file = outbox.pending().first { "hr247" in it.first }.second
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        val sent = mutableListOf<String>()
        val bucket = object : ObjectStore {
            override fun put(name: String, body: ByteArray, condition: PutIf): String { sent += name; return "e" }
        }
        val again = mutableListOf<LocalDate>()
        val phone = PhoneCopy({ kind, key -> s.data(kind, key) }, again::add)
        assertEquals(1, uploadPending(outbox, bucket, phone, log::add))
        assertEquals(listOf("raw/ble_daily_summary/$day.json.nh"), sent)
        assertTrue(file.exists())
        assertEquals(emptyList<LocalDate>(), again)
        poor = false
        assertEquals(1, uploadPending(outbox, bucket, phone, log::add))
        assertEquals("raw/ble_hr247/$day.json.nh", sent.last())
    }

    // ── The score rows ──────────────────────────────────────────────────────

    /** Step [at] fails with [why]: 0 the write (half of it is done), 1 its sync, 2 the rename, 3 the sync of the folder. */
    private class Bad(private val at: Int, private val name: String, private val why: () -> Throwable) : Disk() {
        private var target = false
        override fun write(file: File, content: (OutputStream) -> Unit) {
            target = file.name == "$name.tmp"
            if (at == 0 && target) { file.writeText("{\"date\":"); throw why() }
            super.write(file, content)
        }
        override fun sync(out: FileOutputStream) { if (at == 1 && target) throw why(); super.sync(out) }
        override fun rename(from: File, to: File) { if (at == 2 && target) throw why(); super.rename(from, to) }
        override fun syncDir(dir: File) { if (at == 3 && target) throw why(); super.syncDir(dir) }
    }

    @Test
    fun aStopOrAnErrorAtEachStepKeepsAWholeRow() {
        val a = ScoreRow("$day", sleep = 70, peakHr = 180.0)
        val b = a.copy(sleep = 71)
        for (why in listOf<() -> Throwable>({ Stop() }, { IOException("No space left on device") })) for (step in 0..3) {
            val dir = tmp.newFolder()
            ScoreStore(dir).put(a)
            assertThrows("step $step", Throwable::class.java) { ScoreStore(dir, Bad(step, "$day.json", why)).put(b) }
            // After the rename, the new row is there. Before it, the old one.
            assertEquals("step $step", mapOf(day to if (step == 3) b else a), ScoreStore(dir).all())
            ScoreStore(dir).put(b)
            assertEquals(mapOf(day to b), ScoreStore(dir).all())
        }
    }

    /** The method and the body key: half a file means "version 1", and then the app calculates old rows again. */
    @Test
    fun theMethodAndTheBodyKeyAreAlsoWholeFiles() {
        for (step in 0..2) for (name in listOf("method", "body")) {
            val dir = tmp.newFolder()
            ScoreStore(dir).apply { method = 7; bodyKey = listOf("a", "b") }
            val bad = ScoreStore(dir, Bad(step, name) { Stop() })
            assertThrows(Stop::class.java) { if (name == "method") bad.method = 8 else bad.bodyKey = listOf("c") }
            assertEquals(7, ScoreStore(dir).method)
            assertEquals(listOf("a", "b"), ScoreStore(dir).bodyKey)
        }
    }

    @Test
    fun aRowThatIsThereNeverLooksAbsent() {
        val dir = tmp.newFolder()
        val disk = Poor()
        val scores = ScoreStore(dir, disk)
        scores.put(ScoreRow("$day", sleep = 70))
        File(dir, "${day.minusDays(1)}.json").writeText("{") // damaged: as before, no row
        assertEquals(setOf(day), scores.all().keys)
        disk.poor = { it.name == "$day.json" }
        assertThrows(NoMemory::class.java) { scores.all() }
    }

    private val body = bodyOf(Demo.FTU)
    private fun update(s: LocalStore, scores: ScoreStore, outbox: Outbox? = null) = ScoreRows.update(s, scores, outbox, body, day.minusDays(2), day)

    /** The read goes on: the other rows are stored, the days stay open, and the next read corrects the row. */
    @Test
    fun aRowThatTheDiskRefusesIsAnErrorAndComesLater() {
        val s = LocalStore(File(tmp.root, "scores/local")) { day }.apply { synthetic(day, day.atTime(19, 45), nights = 20) }
        val good = ScoreStore(tmp.newFolder()).also { update(s, it) }.all()
        val bad = day.minusDays(1)
        for (step in 0..3) {
            val dir = tmp.newFolder()
            val box = Outbox(tmp.newFolder(), Sealer(ByteArray(32)) { m, _ -> m })
            val stale = good.getValue(bad).copy(sleep = 1)
            ScoreStore(dir).apply { for (r in good.values) put(if (r.date == "$bad") stale else r.copy(load = 1)); method = Scores.METHOD_VERSION; bodyKey = body.scoreKey }
            val e = assertThrows(ScoresOpen::class.java) { update(s, ScoreStore(dir, Bad(step, "$bad.json") { IOException("No space left on device") }), box) }
            assertEquals("$bad: IOException No space left on device", e.message)
            val after = ScoreStore(dir).all()
            assertEquals(if (step == 3) good.getValue(bad).sleep else 1, after.getValue(bad).sleep)
            for (d in listOf(day.minusDays(2), day)) assertEquals("$d", good.getValue(d).load, after.getValue(d).load)
            assertTrue(SyncSummary().apply { scores(e) }.let { !it.complete && it.errors == 0 })
            update(s, ScoreStore(dir), box)
            assertEquals(good.getValue(bad).sleep, ScoreStore(dir).all().getValue(bad).sleep)
            // The bucket gets each row, also the one that failed after its rename.
            assertEquals(3, box.pending().size)
        }
    }

    /** Without the error, the row of a day with data would become a row of a day without data. */
    @Test
    fun noRowIsMadeFromADayThatDidNotFitInTheMemory() {
        val disk = Poor()
        val s = LocalStore(File(tmp.root, "b/local"), Archive(File(tmp.root, "b/archive"), disk)) { day }
        Demo(s, day, day.atTime(17, 41)).write()
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(s, scores, null, body, day.minusDays(10), day)
        val good = scores.all()
        // The first day that fails. The Energy of yesterday uses the night to today,
        // thus also the sleep and the heart rate of today.
        val yesterday = day.minusDays(1)
        for ((kind, first) in listOf("ble_hr247" to yesterday, "ble_sleep" to yesterday, "ble_ppi247" to day)) {
            assertNotNull(kind, s.reader(kind, "$day")?.close())
            disk.poor = { it.path.endsWith("$kind/$day.json") }
            val e = assertThrows(kind, ScoresOpen::class.java) { ScoreRows.update(s, scores, null, body, day.minusDays(1), day) }
            assertEquals(kind, "$first: NoMemory te weinig geheugen", e.message)
            assertEquals(kind, good, scores.all())
        }
        // The other days go on: only today needs its beat-to-beat data, and the row of yesterday comes back.
        scores.put(good.getValue(yesterday).copy(sleep = 1))
        assertThrows(ScoresOpen::class.java) { ScoreRows.update(s, scores, null, body, day.minusDays(1), day) }
        assertEquals(good, scores.all())
        // The inputs of all days: no day changes.
        disk.poor = { "ble_training" in it.path || "phone_training" in it.path }
        val all = assertThrows(IOException::class.java) { ScoreRows.update(s, scores, null, body, day.minusDays(1), day) }
        assertFalse(SyncSummary().apply { scores(all) }.complete)
        assertEquals(good, scores.all())
    }

    /** Only a lack of memory or of space holds the days open: another error of the scores comes back at each read. */
    @Test
    fun otherScoreErrorsDoNotHoldTheDaysOpen() {
        assertTrue(SyncSummary().apply { scores(null); scores(IllegalStateException("x")); scores(IOException("x")) }.complete)
        assertFalse(SyncSummary().apply { scores(NoMemory()) }.complete)
        // The worker needs a band, thus only its text shows that it uses the rule before [Status.readDone].
        fun source(name: String) = File("src/main/java/nl/neverhealth/loop/$name").readText()
        assertTrue("onFailure { scoreError = it;" in source("SyncWorker.kt"))
        assertTrue(Regex("""summary\.scores\(scoreError\)\s+status\.readDone\(summary, started, from\)""").containsMatchIn(source("SyncWorker.kt")))
        // A training starts also when the scores are not readable.
        assertTrue("runCatching { SharedScores.get(this).all() }" in source("TrainingService.kt"))
    }

    @Test
    fun aDamagedFileIsStillNoRecord() {
        val s = store(Disk())
        val file = File(s.dir, "ble_hr247/$day.json").apply { parentFile!!.mkdirs() }
        for (text in listOf("", "{", """{"kind":"ble_hr247"}""")) {
            file.writeText(text)
            assertNull(s.data("ble_hr247", "$day"))
        }
        assertNull(s.data("ble_hr247", "$old"))
        assertNull(s.archive.data("ble_hr247", "$old"))
    }
}
