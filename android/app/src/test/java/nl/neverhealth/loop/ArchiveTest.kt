package nl.neverhealth.loop

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/** The history on the phone: no step, no error and no stop loses a record (all data synthetic). */
class ArchiveTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val today = LocalDate.of(2026, 11, 10)
    private val old = today.minusDays(40)
    private val log = mutableListOf<String>()

    /** The app stops here: not an [Exception], thus no code of the app cleans up after it. */
    private class Stop : Error()

    /** Counts the steps. At step [at], half of a write is done, or nothing of another step, and then [why] comes. */
    private open class Faulty(private val at: Int = -1, private val why: () -> Throwable = { Stop() }) : Disk() {
        val steps = mutableListOf<String>()
        private fun step(name: String): Boolean = (steps.size == at).also { steps += name }
        override fun write(file: File, content: (OutputStream) -> Unit) {
            if (!step("write ${file.name}")) return super.write(file, content)
            super.write(file) { out ->
                content(object : FilterOutputStream(out) {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        out.write(b, off, len / 2)
                        throw why()
                    }
                })
            }
        }
        override fun sync(out: FileOutputStream) { if (step("sync content")) throw why(); super.sync(out) }
        override fun rename(from: File, to: File) { if (step("rename ${to.name}")) throw why(); super.rename(from, to) }
        override fun syncDir(dir: File) { if (step("sync ${dir.name}")) throw why(); super.syncDir(dir) }
        override fun delete(file: File) { if (step("delete ${file.name}")) throw why(); super.delete(file) }
        override fun free(dir: File) = 5_000_000_000L
    }

    private fun store(name: String = "a", disk: Disk = Faulty(), date: LocalDate = today) =
        LocalStore(File(tmp.root, "$name/local"), Archive(File(tmp.root, "$name/archive"), disk), log::add) { date }

    private fun json(s: String): JsonElement = JsonParser.parseString(s)
    private fun hr(day: LocalDate, vararg hours: Int) =
        json("""[{"date":"$day","samples":[${hours.joinToString(",") { """{"startTime":"%02d:00:00.000","hrSamples":[${50 + it}]}""".format(it) }}]}]""")
    private fun hours(e: JsonElement?) = e!!.asJsonArray.flatMap { it.asJsonObject.getAsJsonArray("samples") }.map { it.asJsonObject["startTime"].asString.take(2).toInt() }

    private fun LocalStore.all(kind: String, key: String) = data(kind, key) ?: archive.data(kind, key)
    private fun packed(name: String = "a") = File(tmp.root, "$name/archive/packed").walkTopDown().filter { it.isFile }.map { it.name }.sorted().toList()
    private fun waiting(name: String = "a") = File(tmp.root, "$name/archive/waiting").walkTopDown().filter { it.isFile }.map { it.name }.sorted().toList()

    // ── The move ────────────────────────────────────────────────────────────

    @Test
    fun anOldRecordIsPackedAndNotDeleted() {
        val disk = Faulty()
        val s = store(disk = disk)
        s.put("ble_hr247", "$old", "test", hr(old, 1, 2))
        s.put("ble_hr247", "${today.minusDays(30)}", "test", hr(old, 3))
        val bytes = File(s.dir, "ble_hr247/$old.json").readBytes()
        disk.steps.clear()
        s.prune()
        assertEquals(listOf("${today.minusDays(30)}"), s.keys("ble_hr247"))
        val file = File(s.archive.dir, "packed/ble_hr247/$old.json.gz")
        assertTrue(bytes.contentEquals(GZIPInputStream(file.inputStream()).readBytes()))
        assertEquals(hr(old, 1, 2), s.archive.data("ble_hr247", "$old"))
        assertEquals(emptyList<String>(), waiting())
        // The deletion is the last step.
        assertEquals(listOf("rename $old.json", "write $old.json.gz.tmp", "sync content", "rename $old.json.gz", "sync ble_hr247", "sync packed",
            "sync archive", "sync a", // the folder above it, one time
            "delete $old.json"), disk.steps)
        assertEquals(emptyList<String>(), log)
    }

    /** Each step of the move of 3 records, one of them for the second time, fails or stops the app. */
    private fun atEachStep(why: () -> Throwable) {
        val days = listOf(old, old.plusDays(1))
        fun fill(name: String) = store(name).apply {
            put("ble_hr247", "$old", "test", hr(old, 1, 2))
            prune()
            for (d in days) put("ble_hr247", "$d", "test", hr(d, 5, 6, 7))
        }
        fun check(where: String, s: LocalStore) {
            assertEquals(where, listOf(1, 2, 5, 6, 7), hours(s.all("ble_hr247", "$old")))
            assertEquals(where, listOf(5, 6, 7), hours(s.all("ble_hr247", "${days[1]}")))
            assertEquals(where, 2, s.stored().days)
        }
        val count = Faulty().also { fill("count"); store("count", it).prune() }.steps.size
        assertTrue("$count steps", count >= 14)
        for (i in 0 until count) {
            val name = "case$i"
            fill(name)
            val disk = Faulty(i, why)
            try {
                store(name, disk).prune()
            } catch (e: Stop) {
                assertEquals(i, disk.steps.size - 1)
            }
            val where = "after a stop or an error at step $i, ${disk.steps[i]}"
            // The app starts again.
            val next = store(name)
            check(where, next)
            // A read of one of these days at this moment also keeps all.
            next.prune()
            check(where, next)
            assertEquals(where, emptyList<String>(), waiting(name))
            assertEquals(where, listOf("$old.json.gz", "${days[1]}.json.gz", "$old~2.json.gz").sorted(), packed(name))
        }
    }

    @Test
    fun aStopAtEachStepLosesNothing() = atEachStep { Stop() }

    @Test
    fun anErrorAtEachStepLosesNothingAndDoesNotReachTheRead() {
        atEachStep { IOException("No space left on device") }
        assertTrue(log.any { "No space left" in it })
    }

    @Test
    fun aPackedFileThatDiffersKeepsTheOriginal() {
        for (damage in listOf<(File) -> Unit>({ f -> f.writeBytes(f.readBytes().dropLast(9).toByteArray()) },
            { f -> f.writeBytes(f.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }) },
            { f -> f.outputStream().use { o -> java.util.zip.GZIPOutputStream(o).use { it.write("{}".toByteArray()) } } })) {
            val name = "d${tmp.root.list()!!.size}"
            // The disk says that all is good, but the file has other bytes.
            val bad = object : Faulty() {
                override fun rename(from: File, to: File) { super.rename(from, to); if (to.name.endsWith(".gz")) damage(to) }
            }
            val s = store(name, bad)
            s.put("ble_hr247", "$old", "test", hr(old, 1, 2))
            s.prune()
            assertEquals(listOf("$old.json"), waiting(name))
            assertEquals(hr(old, 1, 2), s.archive.data("ble_hr247", "$old"))
            assertTrue(log.last(), "anders dan het origineel" in log.last())
            store(name).prune()
            assertEquals(emptyList<String>(), waiting(name))
            assertEquals(hr(old, 1, 2), store(name).archive.data("ble_hr247", "$old"))
        }
    }

    private fun space(bytes: () -> Long) = object : Faulty() { override fun free(dir: File) = bytes() }

    /** Packing gives space, thus it goes on below the limit of the line on the screen. */
    @Test
    fun withLittleFreeSpaceARecordIsStillPacked() {
        val s = store(disk = space { 500_000_000L })
        s.put("ble_hr247", "$old", "test", hr(old, 1))
        s.prune()
        assertEquals(listOf("$old.json.gz"), packed())
        assertEquals(emptyList<String>(), waiting())
        assertEquals(hr(old, 1), s.archive.data("ble_hr247", "$old"))
        assertTrue(s.stored().low)
        assertEquals(emptyList<String>(), log)
    }

    /** The oldest record does not fit: it stays whole, and it does not hold the smaller ones, also without time left. */
    @Test
    fun aRecordThatDoesNotFitWaitsAndASmallerOneIsPacked() {
        var free = Archive.MARGIN + 50_000
        val disk = space { free }
        val s = store(disk = disk)
        val large = hr(old, *IntArray(24) { it }).asJsonArray.apply { repeat(3000) { add(get(0).deepCopy()) } }
        s.put("ble_ppi247", "$old", "test", large)
        val bytes = File(s.dir, "ble_ppi247/$old.json").readBytes()
        assertTrue("${bytes.size}", bytes.size > 50_000)
        for (i in 1L..2L) s.put("ble_hr247", "${old.plusDays(i)}", "test", hr(old, 1))
        disk.steps.clear()
        for (i in 1..3) {
            s.prune(budgetMs = 0)
            assertEquals(minOf(i, 2), packed().size)
            assertEquals("one line for each call", i, log.count { "te weinig vrije ruimte om 1 bestand(en)" in it })
        }
        assertEquals(3, log.size)
        assertFalse(disk.steps.any { it == "delete $old.json" || it == "write $old.json.gz.tmp" })
        assertTrue(bytes.contentEquals(File(s.archive.dir, "waiting/ble_ppi247/$old.json").readBytes()))
        assertEquals(large, s.archive.data("ble_ppi247", "$old"))
        for (i in 1L..2L) assertEquals(hr(old, 1), s.archive.data("ble_hr247", "${old.plusDays(i)}"))
        // Exactly the size of the file and the margin is sufficient.
        free = Archive.MARGIN + bytes.size - 1
        s.prune()
        assertEquals(listOf("$old.json"), waiting())
        free++
        s.prune()
        assertEquals(emptyList<String>(), waiting())
        assertEquals(large, s.archive.data("ble_ppi247", "$old"))
    }

    /** One record that cannot move stays readable for the next call, and the others move. */
    @Test
    fun oneFailedMoveDoesNotHoldTheOthers() {
        var broken = true
        val s = store(disk = object : Faulty() {
            override fun rename(from: File, to: File) = if (broken && to.path.endsWith("waiting/ble_hr247/$old.json")) throw IOException("bad") else super.rename(from, to)
        })
        for (i in 0L..2L) s.put("ble_hr247", "${old.plusDays(i)}", "test", hr(old, 1))
        s.put("ble_sleep", "$old", "test", hr(old, 1))
        s.prune()
        assertEquals(listOf("$old"), s.keys("ble_hr247"))
        assertEquals(3, packed().size)
        assertTrue(log.single(), "verplaatsen mislukt" in log.single())
        broken = false
        s.prune()
        assertEquals(4, packed().size)
    }

    /** What a stop left goes away, but not the file of a write that is in progress. */
    @Test
    fun halfFilesOfAStopGoAway() {
        val s = store()
        s.put("ble_hr247", "$old", "test", hr(old, 1))
        s.put("ble_hr247", "$today", "test", hr(today, 1))
        val half = listOf(File(s.dir, "ble_hr247/$today.json.tmp"), File(s.archive.dir, "packed/ble_hr247/${old.plusDays(1)}.json.gz.tmp"))
        val size = s.stored()
        for (f in half) { f.parentFile!!.mkdirs(); f.writeText("half") }
        assertEquals("the count has no half files", size, s.stored())
        s.prune()
        assertTrue(half.none { it.exists() })
        assertEquals(listOf("$today"), s.keys("ble_hr247"))
        assertEquals(listOf("$old.json.gz"), packed())

        val writing = CountDownLatch(1)
        val go = CountDownLatch(1)
        val slow = store(disk = object : Faulty() {
            override fun sync(out: FileOutputStream) { writing.countDown(); go.await(30, TimeUnit.SECONDS); super.sync(out) }
        })
        val writer = thread { slow.put("ble_hr247", "$today", "test", hr(today, 1, 2)) }
        assertTrue(writing.await(10, TimeUnit.SECONDS))
        val cleaner = thread { slow.prune() }
        cleaner.join(300)
        assertTrue("the file of the write", half[0].exists())
        go.countDown()
        writer.join()
        cleaner.join()
        assertEquals(hr(today, 1, 2), slow.data("ble_hr247", "$today"))
    }

    // ── A large backlog ─────────────────────────────────────────────────────

    @Test
    fun aBacklogGoesInSmallPartsAndReadersSeeNoneOfIt() {
        val s = store()
        for (i in 31L..50L) s.put("ble_hr247", "${today.minusDays(i)}", "test", hr(today.minusDays(i), 1))
        s.put("ble_hr247", "$today", "test", hr(today, 1))
        for (i in 1..20) {
            s.prune(budgetMs = 0)
            assertEquals(listOf("$today"), s.keys("ble_hr247"))
            assertEquals(i, packed().size)
            assertEquals("the oldest first", "${today.minusDays(51L - i)}.json.gz", packed().last())
            assertEquals(21, s.stored().days)
        }
        assertEquals(emptyList<String>(), waiting())
    }

    @Test
    fun oneBadRecordDoesNotHoldTheOthers() {
        val bad = object : Faulty() {
            override fun write(file: File, content: (OutputStream) -> Unit) = if (file.name == "$old.json.gz.tmp") throw IOException("bad") else super.write(file, content)
        }
        val s = store(disk = bad)
        for (i in 0L..2L) s.put("ble_hr247", "${old.plusDays(i)}", "test", hr(old, 1))
        repeat(3) { s.prune(budgetMs = 0) }
        assertEquals(listOf("$old.json"), waiting())
        assertEquals(2, packed().size)
    }

    @Test
    fun aReadAndAStoreDoNotWaitForThePacking() {
        val started = CountDownLatch(1)
        val go = CountDownLatch(1)
        val slow = object : Faulty() {
            override fun write(file: File, content: (OutputStream) -> Unit) {
                if (file.name.endsWith(".gz.tmp")) { started.countDown(); go.await(30, TimeUnit.SECONDS) }
                super.write(file, content)
            }
        }
        val s = store(disk = slow)
        s.put("ble_hr247", "$old", "test", hr(old, 1, 2))
        s.put("ble_hr247", "$today", "test", hr(today, 1))
        val packer = thread { s.prune() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val other = thread {
            assertEquals(1, s.keys("ble_hr247").size)
            assertNotNull(s.data("ble_hr247", "$today"))
            s.put("ble_hr247", "$today", "test", hr(today, 1, 2))
            s.put("ble_hr247", "$old", "test", hr(old, 3)) // the day that is being packed
            s.prune() // a second one leaves the packing to the first
        }
        other.join(10_000)
        val waited = other.isAlive
        go.countDown()
        packer.join()
        other.join()
        assertFalse("a store waited for the packing", waited)
        assertEquals(listOf(1, 2), hours(s.data("ble_hr247", "$today")))
        assertEquals(listOf(1, 2, 3), hours(s.all("ble_hr247", "$old")))
        s.prune()
        assertEquals(listOf("$old.json.gz", "$old~2.json.gz"), packed())
    }

    /** ble_ppi247 has 10 to 20 MB for each day. */
    @Test
    fun aLargeRecordIsPackedAsAStream() {
        val s = store()
        val f = File(s.dir, "ble_ppi247/$old.json").apply { parentFile!!.mkdirs() }
        f.bufferedWriter().use { w ->
            w.write("""{"kind":"ble_ppi247","key":"$old","source":"test","data":[""")
            repeat(900_000) { w.write("""{"ppi":${600 + it * 7919L % 900}},""") }
            w.write("{}]}")
        }
        val size = f.length()
        // com.sun.management is not in the Android classes that the test compiles with.
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val used = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        @Suppress("DEPRECATION") fun allocated() = used.invoke(bean, Thread.currentThread().id) as Long
        val before = allocated()
        s.prune()
        val memory = allocated() - before
        assertEquals(listOf("$old.json.gz"), packed())
        assertTrue("$memory bytes of memory for $size bytes", size > 8_000_000 && memory < 3_000_000)
    }

    // ── A later read of an archived day ─────────────────────────────────────

    /** The read of the app, with its own outbox. */
    private fun read(s: LocalStore, name: String, block: suspend BandRead.() -> Unit): SyncSummary = runBlocking {
        val summary = SyncSummary()
        val outbox = Outbox(File(tmp.root, "$name/outbox"), Sealer(ByteArray(32)) { message, _ -> message })
        BandRead(outbox, s, Retries(File(tmp.root, "$name/retries.json")), summary, { true }, log::add).block()
        summary
    }

    @Test
    fun aLaterReadMergesWithTheArchive() {
        val s = store()
        s.put("ble_hr247", "$old", "test", hr(old, 1, 2, 3))
        s.put("ble_daily_summary", "$old", "test", json("""[{"steps":8000,"activityCalories":300}]"""))
        s.prune()
        // After a reset, the band has less of the day.
        read(s, "a") {
            take("ble_hr247", "$old") { hr(old, 3, 9) }
            take("ble_daily_summary", "$old") { json("""[{"steps":12,"activityCalories":0}]""") }
        }
        assertEquals(listOf(1, 2, 3, 9), hours(s.data("ble_hr247", "$old")))
        assertEquals(8000, s.data("ble_daily_summary", "$old")!!.asJsonArray[0].asJsonObject["steps"].asInt)
        s.prune()
        assertEquals(listOf(1, 2, 3, 9), hours(s.archive.data("ble_hr247", "$old")))
        // Both versions of the heart rate stay. The day totals are the same as before, thus they need no second version.
        assertEquals(listOf("$old.json.gz", "$old.json.gz", "$old~2.json.gz"), packed())
        val first = GZIPInputStream(File(s.archive.dir, "packed/ble_hr247/$old.json.gz").inputStream()).reader().readText()
        assertEquals(hr(old, 1, 2, 3), json(first).asJsonObject["data"])
        // The same read again and again takes no more space.
        repeat(3) { read(s, "a") { take("ble_hr247", "$old") { hr(old, 3, 9) } }; s.prune() }
        assertEquals(3, packed().size)
    }

    @Test
    fun theRechargeStaysWithItsNight() {
        fun night(end: String, made: String) = json("""[{"date":"$old","result":{"sleepStartTime":"${old.minusDays(1)}T23:00+01:00","sleepEndTime":"${old}T$end+01:00","lastModified":"${old}T$made"}}]""")
        fun recharge(made: String, hrv: Int) = json("""[{"createdTimestamp":"${old}T$made","meanNightlyRecoveryRMSSD":$hrv}]""")
        val s = store()
        s.put("ble_sleep", "$old", "test", night("07:00", "06:30:00"))
        s.put("ble_nightly_recharge", "$old", "test", recharge("06:30:00", 45))
        s.prune()
        // A short sleep after a reset, with its own recharge. The night in the archive wins, and its recharge too.
        read(s, "a") {
            take("ble_sleep", "$old") { night("01:00", "09:00:00") }
            take("ble_nightly_recharge", "$old") { recharge("09:00:00", 20) }
        }
        assertEquals(night("07:00", "06:30:00"), s.data("ble_sleep", "$old"))
        assertEquals(recharge("06:30:00", 45), s.data("ble_nightly_recharge", "$old"))
        // Also when the band gives only the recharge.
        s.prune()
        read(s, "a") { take("ble_nightly_recharge", "$old") { recharge("09:00:00", 20) } }
        assertEquals(recharge("06:30:00", 45), s.data("ble_nightly_recharge", "$old"))
    }

    /** Versions that are equal for more than one buffer of the comparison. */
    @Test
    fun aDifferenceAtTheEndOfALargeRecordCounts() {
        val s = store()
        val key = "${old}T10-00-00"
        fun ride(end: Int) = json("""{"hr":[${List(100_000) { 60 }.joinToString(",")}],"end":$end}""")
        for (end in 1..2) {
            s.put("phone_training", key, "test", ride(end))
            s.prune()
        }
        assertEquals(listOf("$key.json.gz", "$key~2.json.gz"), packed())
        for ((i, name) in packed().withIndex()) {
            val text = GZIPInputStream(File(s.archive.dir, "packed/phone_training/$name").inputStream()).reader().readText()
            assertTrue(text.length > 200_000)
            assertEquals(ride(i + 1), json(text).asJsonObject["data"])
        }
    }

    /** The third version came in before the second one, which is equal to the first, was packed. */
    @Test
    fun anEqualVersionStaysWhenANewerOneIsThere() {
        var free = Long.MAX_VALUE
        val s = store(disk = space { free })
        s.put("ble_hr247", "$old", "test", hr(old, 1))
        s.prune()
        free = 0
        for (read in listOf(hr(old, 1), hr(old, 1, 2))) {
            s.put("ble_hr247", "$old", "test", read)
            s.prune()
        }
        assertEquals(listOf("$old~2.json", "$old~3.json"), waiting())
        free = Long.MAX_VALUE
        s.prune()
        assertEquals(hr(old, 1, 2), s.archive.data("ble_hr247", "$old"))
        assertEquals(3, packed().size)
        assertEquals(emptyList<String>(), waiting())
    }

    @Test
    fun anEqualVersionGoesAfterTheFoldersAreOnTheDisk() {
        val disk = Faulty()
        val s = store(disk = disk)
        for (i in 1..2) {
            s.put("ble_hr247", "$old", "test", hr(old, 1))
            disk.steps.clear()
            s.prune()
        }
        assertEquals(listOf("rename $old~2.json", "sync ble_hr247", "sync packed", "sync archive", "delete $old~2.json"), disk.steps)
        assertEquals(listOf("$old.json.gz"), packed())
    }

    @Test
    fun withADamagedNewestVersionTheMergeUsesTheOneBeforeIt() {
        val s = store()
        for (read in listOf(hr(old, 1, 2), hr(old, 1, 2, 3))) {
            s.put("ble_hr247", "$old", "test", read)
            s.prune()
        }
        val newest = File(s.archive.dir, "packed/ble_hr247/$old~2.json.gz")
        val damaged = newest.readBytes().dropLast(20).toByteArray().also(newest::writeBytes)
        for (i in 1..2) s.put("ble_hr247", "$old", "test", hr(old, 9))
        assertEquals(listOf(1, 2, 9), hours(s.data("ble_hr247", "$old")))
        assertEquals("Archief: ble_hr247 $old~2 is onleesbaar en doet niet mee bij het samenvoegen. Alle versies blijven", log.single())
        s.prune()
        assertEquals(listOf("$old.json.gz", "$old~2.json.gz", "$old~3.json.gz"), packed())
        assertTrue(damaged.contentEquals(newest.readBytes()))
    }

    /** A damaged file of the last days: the new read takes its place, and the old bytes stay. */
    @Test
    fun anUnreadableFileGoesToTheArchive() {
        for ((i, text) in listOf("", """{"kind":"ble_hr247","data":[{"date":""", """{"kind":"ble_hr247"}""").withIndex()) {
            log.clear()
            val name = "bad$i"
            val s = store(name)
            val file = File(s.dir, "ble_hr247/$today.json").apply { parentFile!!.mkdirs() }
            file.writeText(text)
            s.put("ble_hr247", "$today", "test", hr(today, 1))
            assertEquals(hr(today, 1), s.data("ble_hr247", "$today"))
            assertEquals(text, File(s.archive.dir, "waiting/ble_hr247/$today.json").readText())
            assertEquals("ble_hr247 $today: het bestand op de telefoon was onleesbaar. Het staat nu in het archief", log.single())
            // A readable file does not go there.
            s.put("ble_hr247", "$today", "test", hr(today, 1, 2))
            assertEquals(listOf("$today.json"), waiting(name))
        }
        // When the move fails, nothing changes.
        val s = store("fails", Faulty(0) { IOException("bad") })
        val file = File(s.dir, "ble_hr247/$today.json").apply { parentFile!!.mkdirs(); writeText("{") }
        assertThrows(IOException::class.java) { s.put("ble_hr247", "$today", "test", hr(today, 1)) }
        assertEquals("{", file.readText())
    }

    @Test
    fun aDamagedVersionStaysAndTheNewReadComesNextToIt() {
        val s = store()
        s.put("ble_hr247", "$old", "test", hr(old, 1, 2))
        s.prune()
        val file = File(s.archive.dir, "packed/ble_hr247/$old.json.gz")
        val damaged = file.readBytes().dropLast(20).toByteArray().also(file::writeBytes)
        s.put("ble_hr247", "$old", "test", hr(old, 2))
        s.prune()
        assertTrue(damaged.contentEquals(file.readBytes()))
        assertEquals(hr(old, 2), s.archive.data("ble_hr247", "$old"))
    }

    // ── put ─────────────────────────────────────────────────────────────────

    @Test
    fun aStopOrAnErrorInPutKeepsTheRecordBeforeIt() {
        for ((i, why) in listOf<() -> Throwable>({ Stop() }, { IOException("No space left on device") }).withIndex()) for (step in 0..2) {
            val name = "put$i$step"
            store(name).put("ble_hr247", "$today", "test", hr(today, 1))
            val s = store(name, Faulty(step, why))
            assertThrows(Throwable::class.java) { s.put("ble_hr247", "$today", "test", hr(today, 1, 2)) }
            assertEquals(hr(today, 1), store(name).data("ble_hr247", "$today"))
            assertEquals(listOf("$today"), store(name).keys("ble_hr247"))
            store(name).put("ble_hr247", "$today", "test", hr(today, 1, 2))
            assertEquals(hr(today, 1, 2), store(name).data("ble_hr247", "$today"))
        }
    }

    /** A rename of Android gives only false. A folder with this name lets it fail for real. */
    @Test
    fun aFailedRenameIsAnError() {
        val target = File(tmp.root, "real/record.json")
        File(target, "x").mkdirs()
        assertThrows(IOException::class.java) { Disk().replace(target) { it.write(1) } }
        assertEquals(listOf("record.json"), target.parentFile!!.list()!!.toList()) // no half file
    }

    /** The caller of [LocalStore.put] in a read: the day stays open, the read goes on, and the next one gets it. */
    @Test
    fun aRecordThatDoesNotFitKeepsTheDayOpen() {
        for (step in 0..2) {
            val s = store("full$step", Faulty(step) { IOException("No space left on device") })
            val first = read(s, "full$step") {
                take("ble_hr247", "$today") { hr(today, 1) }
                take("ble_daily_summary", "$today") { json("""[{"steps":5}]""") }
            }
            assertEquals(1, first.errors)
            assertFalse(first.complete)
            assertNull(s.data("ble_hr247", "$today"))
            assertNotNull(s.data("ble_daily_summary", "$today"))
            val second = read(s, "full$step") { take("ble_hr247", "$today") { hr(today, 1) } }
            assertTrue(second.complete)
            assertEquals(1, second.queued)
            assertEquals(hr(today, 1), s.data("ble_hr247", "$today"))
        }
    }

    // ── The readers ─────────────────────────────────────────────────────────

    /** With and without the archive, the screens, the scores and the bucket get the same. */
    @Test
    fun readersOfTheLastDaysSeeNoArchive() {
        val day = today
        val with = store("with")
        Demo(with, day, day.atTime(17, 41)).write()
        with.prune(budgetMs = 60_000)
        assertTrue("${packed("with").size}", packed("with").size > 50)
        // As before this change: the old records are gone.
        with.dir.copyRecursively(File(tmp.root, "without/local"))
        val without = store("without")

        fun rows(s: LocalStore) = ScoreStore(tmp.newFolder()).also {
            ScoreRows.update(s, it, null, Demo.FTU, day.minusDays(30), day)
            ScoreRows.update(s, it, null, Demo.FTU, day.minusDays(35), day)
        }
        val a = rows(with)
        val b = rows(without)
        assertEquals(b.all(), a.all())
        assertTrue(a.all().size > 25)
        // As JSON: not each class has a text with its values.
        fun today(s: LocalStore, scores: ScoreStore) = Records.gson.toJson(TodayData.load(s, scores, day, bodyOf(Demo.FTU)))
        assertTrue(today(with, a).length > 10_000)
        assertEquals(today(without, b), today(with, a))
        assertNull(with.data("ble_sleep", "$old"))
        assertNull(with.reader("ble_ppi247", "$old"))
        assertEquals(without.isEmpty(), with.isEmpty())
        for (kind in with.dir.list()!!) assertEquals(without.keys(kind), with.keys(kind))
        // What goes to the bucket after a later read of an archived day does not change.
        val sent = listOf(with to "with", without to "without").map { (s, name) ->
            read(s, name) { take("ble_hr247", "$old") { hr(old, 9) } }
            Outbox(File(tmp.root, "$name/outbox"), Sealer(ByteArray(32)) { message, _ -> message }).pending().map { (object_, _) -> object_ }
        }
        assertEquals(sent[1], sent[0])
        val index = listOf("with", "without").map { json(File(tmp.root, "$it/outbox/index.json").readText()).asJsonObject["ble_hr247/$old"].asJsonObject["sha256"] }
        assertEquals(index[1], index[0])
    }

    /** Each day uses the body values of its own date, also when its records are in the archive (docs/scores.md, "The Polar snapshots"). */
    @Test
    fun anArchivedDayKeepsTheBodyValuesOfItsDate() {
        val s = store()
        val change = today.minusDays(35)
        val first = PolarBase("2026-01-01", "MALE", 60.0, 210.0, 45.0)
        val later = PolarBase("$change", "MALE", 50.0, 220.0, 55.0)
        Demo(s, today, today.atTime(17, 41), days = 45).write()
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(s, scores, null, BodyData(listOf(first)), today.minusDays(44), today)
        val before = scores.all()
        val reads = listOf(change.minusDays(3) to 60.0, change.plusDays(2) to 50.0)
        val full = reads.associate { (d, _) -> d to Days.hr247(s, d) }
        s.prune(budgetMs = 60_000)
        assertNull(s.data("ble_hr247", "${change.plusDays(2)}"))

        // New body data from a day in the archive: only the days with their full history change.
        val body = BodyData(listOf(first, later))
        ScoreRows.update(s, scores, null, body, today, today)
        val after = scores.all()
        assertEquals(before.keys, after.keys)
        assertTrue(before.keys.count { it.isBefore(today.minusDays(30)) } > 10)
        for (d in before.keys.filter { it.isBefore(today.minusDays(22)) }) assertEquals("$d", before[d], after[d])
        assertEquals(60.0, before.getValue(today.minusDays(10)).hrRest!!, 0.0)
        assertEquals(50.0, after.getValue(today.minusDays(10)).hrRest!!, 0.0)

        // A late read gives a part of an archived day: all of its heart rate counts, with the values of its date.
        for ((d, rest) in reads) {
            val part = s.archive.data("ble_hr247", "$d")!!.deepCopy()
            part.asJsonArray[0].asJsonObject.getAsJsonArray("samples").let { while (it.size() > 1) it.remove(1) }
            s.put("ble_hr247", "$d", "test", part)
            assertTrue(full.getValue(d).size > 100)
            assertEquals(full[d], Days.hr247(s, d))
            ScoreRows.update(s, scores, null, body, d, today)
            val row = scores.all().getValue(d)
            assertEquals("$d", rest, row.hrRest!!, 0.0)
            assertEquals("$d", if (rest == 60.0) 210.0 else 220.0, row.hrMax!!, 0.0)
        }
        // The days next to them, without a new read, still have their rows.
        for (d in listOf(change, change.minusDays(1))) assertEquals(before[d], scores.all()[d])
    }

    @Test
    fun aStoreWithOnlyOldDaysIsEmptyForTheReadPlan() {
        val s = store()
        assertTrue(s.isEmpty())
        s.put("ble_hr247", "$old", "test", hr(old, 1))
        assertFalse(s.isEmpty())
        s.prune()
        assertTrue(s.isEmpty()) // as before: the next read gets a month
    }

    @Test
    fun theCountHasEachDayOneTime() {
        val s = store()
        assertEquals(Stored(0, 0), s.stored())
        for (d in listOf(old, today)) for (kind in listOf("ble_hr247", "ble_sleep", "ble_ppi247")) s.put(kind, "$d", "test", hr(d, 1))
        s.put("ble_training", "${old.minusDays(5)}_x", "test", mapOf("a" to 1))
        s.prune()
        s.put("ble_hr247", "$old", "test", hr(old, 1, 2)) // a second version of the day
        val all = s.stored()
        assertEquals(2, all.days)
        assertEquals(tmp.root.walkTopDown().filter { it.isFile }.sumOf { it.length() }, all.bytes)
        assertFalse(all.low)
        assertEquals("1.2 GB", sizeText(1_240_000_000))
        assertEquals("214 MB", sizeText(214_000_000))
        assertEquals("0.3 MB", sizeText(300_000))
    }
}
