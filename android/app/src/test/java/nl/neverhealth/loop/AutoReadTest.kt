package nl.neverhealth.loop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.LocalDate

/** The downloads of the 24/7 files, against a band of the test that counts them (all data synthetic). */
class AutoReadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val today = LocalDate.of(2026, 11, 24)
    private val log = mutableListOf<String>()
    private var connected = true

    private fun name(i: Int) = "AUTOS%03d.BPB".format(i)

    /** One heart rate block and one PPI block, both with [n] samples. */
    private fun bytes(d: LocalDate, n: Int = 40, v: Int = 60): ByteArray {
        val time = TestPb.msg(1 to 8, 2 to 5)
        val values = TestPb.packed(List(n) { if (it == 0) 2 * v else 2 })
        return TestPb.msg(
            1 to TestPb.msg(1 to d.year, 2 to d.monthValue, 3 to d.dayOfMonth),
            2 to TestPb.msg(1 to 1, 2 to time, 3 to TestPb.packed(List(n) { v })),
            3 to TestPb.msg(1 to 1, 2 to time, 3 to TestPb.msg(1 to values, 2 to values, 3 to TestPb.packed(List(n) { 1 }))),
        )
    }

    private open inner class Band(days: Int = 15) : BandFiles {
        val files = sortedMapOf<String, ByteArray>().apply { for (i in 0 until days) put(name(i), bytes(today.minusDays(days - 1L - i))) }
        val asked = mutableListOf<String>()
        val order = mutableListOf<String>()
        var sent = 0L

        /** The size in the list, when it is not the size of the file. */
        val sizes = mutableMapOf<String, Int>()

        /** The hour of the last change in the list; null: the band gives no time. */
        val hours = mutableMapOf<String, Int?>()
        private fun entry(n: String, f: ByteArray): ByteArray {
            val size = arrayOf<Pair<Int, Any>>(1 to n.toByteArray(), 2 to (sizes[n] ?: f.size))
            val hour = if (n in hours) hours[n] else 1
            return if (hour == null) TestPb.msg(*size) else TestPb.msg(*size, 4 to TestPb.msg(1 to TestPb.msg(1 to 2026, 2 to 11, 3 to 24), 2 to TestPb.msg(1 to hour), 3 to 1))
        }

        override suspend fun autoFile(name: String): ByteArray {
            if (name.isEmpty()) return files.map { (n, f) -> 1 to entry(n, f) }
                .let { TestPb.msg(*it.toTypedArray(), 1 to TestPb.msg(1 to "OTHER.TXT".toByteArray(), 2 to 3)) }
            order += "auto"
            asked += name
            return files.getValue(name).also { sent += it.size }
        }
        override fun autoDate(file: ByteArray) = AutoDay.parse(file).date
        override fun autoHr(file: ByteArray): Any = AutoDay.parse(file).let { d ->
            mapOf("date" to d.date, "samples" to d.blocks.filter { it.kind == "ble_hr247" }.map { mapOf("startTime" to "${it.start}", "hrSamples" to it.parts[0].toList()) })
        }
        override fun autoPpi(file: ByteArray): List<Any> = AutoDay.parse(file).let { d ->
            d.blocks.filter { it.kind == "ble_ppi247" }.map { mapOf("date" to d.date, "samples" to mapOf("startTime" to "${it.start}",
                "ppiValueList" to it.parts[0].toList(), "ppiErrorEstimateList" to it.parts[1].toList(), "statusList" to it.parts[2].toList())) }
        }
        private fun small(kind: String, day: LocalDate): Any { order += kind; return listOf(mapOf("date" to day)) }
        override suspend fun trainings(first: LocalDate, last: LocalDate) = emptyList<TrainingRef>().also { order += "trainings" }
        override suspend fun sleep(day: LocalDate): Any? { order += "sleep"; return night(day) }
        fun night(day: LocalDate, skin: Boolean = true) = listOf(mapOf("date" to day, "result" to
            mapOf("sleepStartTime" to "${day.minusDays(1)}T23:00:00+01:00", "sleepEndTime" to "${day}T07:00:00+01:00", "sleepSkinTemperatureResult" to if (skin) mapOf("v" to 1) else null)))
        override suspend fun recharge(day: LocalDate): Any? = small("recharge", day)
        override suspend fun activity(day: LocalDate): Any? = listOf(mapOf("polarActivitySamplesDataList" to listOf(mapOf("startTime" to "${day}T00:00", "metSamples" to listOf(1.0)))))
        override suspend fun dayTotals(day: LocalDate): Any? { order += "totals"; return listOf(mapOf("steps" to 5)) }
        override suspend fun skinTemperature(day: LocalDate): Any? = small("skin", day)
    }

    /** A phone: its folder, its outbox with a fixed clock, and what it remembers. */
    private inner class Phone(name: String) {
        val dir = tmp.newFolder(name)
        val local = LocalStore(File(dir, "local"))
        val outbox = Outbox(File(dir, "outbox"), Sealer(ByteArray(32)) { m, _ -> m }) { "2026-11-24T10:00:00Z" }
        val index get() = AutoIndex(File(dir, "auto_files.json"), "A")
        val retries get() = Retries(File(dir, "retries.json"))

        suspend fun reads(band: BandFiles, from: LocalDate, day: LocalDate = today) = SyncSummary().also {
            BandRead(outbox, local, retries, it, { connected }, log::add).days(band, from, day, index, Steps()) { _, _ -> }
        }
        fun read(band: BandFiles, from: LocalDate = today, day: LocalDate = today) = runBlocking { reads(band, from, day) }

        /** The read before this change: the SDK downloads each file for the heart rate, and again for the PPI. */
        fun oldRead(band: Band, from: LocalDate): SyncSummary = SyncSummary().also { s ->
            runBlocking {
                suspend fun all() = AutoEntry.list(band.autoFile("")).filter { BandCleaner.FILE.matches(it.name) }
                    .map { band.autoFile(it.name) }.filter { band.autoDate(it) in from..today }
                val read = BandRead(outbox, local, retries, s, { connected }, log::add)
                val hr = all().groupBy(band::autoDate) { band.autoHr(it) }
                val ppi = all().flatMap { f -> band.autoPpi(f).map { band.autoDate(f) to it } }.groupBy({ it.first }, { it.second })
                var d = from
                while (!d.isAfter(today)) {
                    val day = d
                    read.take("ble_sleep", "$day") { band.sleep(day) }
                    read.take("ble_nightly_recharge", "$day") { band.recharge(day) }
                    read.take("ble_hr247", "$day") { hr[day] }
                    read.take("ble_ppi247", "$day") { ppi[day] }
                    read.take("ble_activity_samples", "$day") { band.activity(day) }
                    read.take("ble_daily_summary", "$day") { band.dayTotals(day) }
                    read.take("ble_skin_temp", "$day") { band.skinTemperature(day) }
                    d = d.plusDays(1)
                }
            }
        }

        fun pending() = outbox.pending().associate { (n, f) -> n to sha256Hex(f.readBytes()) }
    }

    @Test
    fun theOldAndTheNewWayGiveTheSameBytesInTheOutbox() {
        for (from in listOf(today, today.minusDays(1), today.minusDays(9))) {
            val old = Phone("old$from")
            val new = Phone("new$from")
            val a = Band()
            val b = Band()
            // A day with two files, in the order of the band.
            for (x in listOf(a, b)) x.files[name(20)] = bytes(today, 7, 90)
            val s = old.oldRead(a, from)
            val t = new.read(b, from)
            assertEquals(old.pending(), new.pending())
            assertTrue(old.pending().size >= 7)
            assertEquals(0 to 0, s.errors to t.errors)
            for (kind in listOf("ble_hr247", "ble_ppi247")) assertEquals(old.local.data(kind, "$today"), new.local.data(kind, "$today"))
        }
    }

    @Test
    fun aNormalReadDownloadsOnlyTheFileOfItsDay() {
        val phone = Phone("p")
        val old = Band()
        Phone("o").oldRead(old, today)
        assertEquals(30, old.asked.size)
        val band = Band()
        phone.read(band)
        assertEquals("the first read learns the dates", 15, band.asked.size)
        band.asked.clear(); band.sent = 0
        phone.read(band)
        assertEquals(listOf(name(14)), band.asked)
        assertEquals(old.sent, 30 * band.sent)
        band.asked.clear()
        phone.read(band, today.minusDays(1))
        assertEquals(listOf(name(14), name(13)), band.asked)
    }

    @Test
    fun aChangedFileOfTheSameSizeIsFound() {
        val phone = Phone("p")
        val band = Band()
        phone.read(band)
        band.files[name(14)] = bytes(today, v = 61)
        assertEquals(bytes(today).size, bytes(today, v = 61).size)
        assertEquals(2, phone.read(band).queued)
        assertTrue("61" in phone.local.data("ble_hr247", "$today").toString())
    }

    @Test
    fun aNewDayAndANewFileComeIn() {
        val phone = Phone("p")
        val band = Band()
        phone.read(band)
        val tomorrow = today.plusDays(1)
        band.files[name(15)] = bytes(tomorrow)
        band.asked.clear()
        assertTrue(phone.read(band, today, tomorrow).complete)
        assertEquals(listOf(name(15), name(14)), band.asked)
        assertTrue(phone.local.data("ble_ppi247", "$tomorrow") != null)
    }

    /** The band wrote the needed day over an old file, with the same size: the index is wrong. */
    @Test
    fun aNeededDayWithoutAFileMakesTheReadLookInEachFile() {
        val phone = Phone("p")
        val band = Band(14)
        val missing = today.plusDays(1)
        phone.read(band)
        band.files[name(2)] = bytes(missing)
        band.asked.clear()
        phone.read(band, missing, missing.plusDays(1))
        assertEquals(14, band.asked.size)
        assertTrue(phone.local.data("ble_hr247", "$missing") != null)
        // Today without a file (the band is off): one time each day, not at each read.
        val off = Band(14)
        val other = Phone("q")
        val day = today.plusDays(1)
        other.read(off, today) // learns the dates
        off.asked.clear()
        repeat(3) { other.read(off, day, day) }
        assertEquals(14, off.asked.size)
    }

    @Test
    fun aLostConnectionKeepsTheDaysOpenAndKeepsWhatCame() {
        val phone = Phone("p")
        val band = object : Band() {
            var left = 1
            override suspend fun autoFile(name: String): ByteArray {
                if (name.isNotEmpty() && left-- <= 0) { connected = false; throw IOException("lost") }
                return super.autoFile(name)
            }
        }
        val s = phone.read(band, today.minusDays(1))
        assertEquals(2, s.errors)
        assertFalse(s.complete)
        assertTrue(phone.local.data("ble_hr247", "$today") != null) // the newest file comes first
        assertNull(phone.local.data("ble_hr247", "${today.minusDays(1)}"))
        assertEquals(emptySet<String>(), phone.retries.ids())
        connected = true
        band.left = 99
        assertTrue(phone.read(band, today.minusDays(1)).complete)
        assertTrue(phone.local.data("ble_hr247", "${today.minusDays(1)}") != null)
    }

    @Test
    fun aDamagedFileIsAnErrorAtEachReadAndHoldsTheCleanup() {
        val phone = Phone("p")
        val band = Band()
        phone.read(band)
        val good = band.files.getValue(name(14))
        band.files[name(14)] = good.copyOf(good.size - 5) + ByteArray(5) { -1 }
        repeat(2) {
            val s = phone.read(band)
            assertEquals(2, s.errors)
            assertEquals(setOf("ble_hr247:/U/0/AUTOS/AUTOS014.BPB", "ble_ppi247:/U/0/AUTOS/AUTOS014.BPB"), phone.retries.ids())
        }
        // A read of a different day still sees the bad file.
        band.files[name(15)] = bytes(today.plusDays(1))
        assertFalse(phone.read(band, today.plusDays(1), today.plusDays(1)).complete)
        band.files[name(14)] = good
        assertTrue(phone.read(band).complete)
        assertEquals(emptySet<String>(), phone.retries.ids())
    }

    @Test
    fun anAnswerThatIsShorterThanTheListIsNotTrusted() {
        val phone = Phone("p")
        val whole = bytes(today)
        // The end of this file is a complete block: without the size, the short answer looks good.
        val cut = whole.copyOf(whole.size - TestPb.msg(3 to AutoReadTail).size)
        var n = 0
        val band = object : Band(1) {
            override suspend fun autoFile(name: String): ByteArray =
                if (name.isEmpty()) super.autoFile(name) else { asked += name; if (n++ == 0) cut else whole }
        }
        band.files[name(0)] = whole
        phone.read(band)
        assertEquals(2, band.asked.size)
        assertEquals(1, phone.local.data("ble_ppi247", "$today")!!.asJsonArray.size())
        // The list always gives a larger number: two equal answers are the file.
        val more = Band(1).apply { sizes[name(0)] = whole.size + 3 }
        assertTrue(Phone("q").read(more).complete)
        assertEquals(2, more.asked.size)
        // Two different short answers: an error.
        val bad = object : Band(1) {
            override suspend fun autoFile(name: String): ByteArray = if (name.isEmpty()) super.autoFile(name) else ByteArray(++n)
        }
        assertEquals(2, Phone("r").read(bad).errors)
    }

    @Test
    fun anEmptyAnswerIsAnErrorWhenTheBandHadFiles() {
        val phone = Phone("p")
        val band = Band()
        phone.read(band)
        assertEquals(2, phone.read(Band(0)).errors)
        assertTrue(phone.read(band).complete)
        // A band after a reset, and a new phone: an empty folder is normal.
        phone.index.clear()
        assertTrue(phone.read(Band(0)).complete)
        val empty = object : Band() {
            override suspend fun autoFile(name: String) = if (name.isEmpty()) super.autoFile(name) else ByteArray(0)
        }
        assertFalse(Phone("q").read(empty).complete)
    }

    @Test
    fun aStopByAndroidStopsTheReadAndIsNoError() {
        for (at in listOf("", name(14))) {
            val phone = Phone("p$at")
            val band = object : Band() {
                override suspend fun autoFile(name: String): ByteArray {
                    if (name == at) { currentCoroutineContext()[Job]!!.cancel(); throw IOException("hidden by the SDK") }
                    return super.autoFile(name)
                }
            }
            var result: Any? = null
            runBlocking {
                launch { result = try { phone.reads(band, today) } catch (e: CancellationException) { "stopped"; } }.join()
            }
            assertEquals("stopped", result)
            assertEquals(emptySet<String>(), phone.retries.ids())
            assertTrue(log.toString(), log.none { "ble_hr247" in it })
        }
    }

    @Test
    fun theNightComesFirstAndTheIndexOfADifferentBandIsNotUsed() {
        val phone = Phone("p")
        val band = Band(2)
        phone.read(band)
        assertEquals(listOf("sleep", "recharge", "trainings", "auto", "auto", "totals", "skin"), band.order)
        assertFalse(phone.index.isEmpty)
        assertTrue(AutoIndex(File(phone.dir, "auto_files.json"), "B").isEmpty)
        File(phone.dir, "auto_files.json").writeText("{half")
        assertTrue(phone.index.isEmpty)
        assertTrue(phone.read(band).complete)
    }

    /** The band writes a second file for a day, under a name that the index knows with a different date. */
    @Test
    fun aKnownNameWithANewTimeOrSizeIsReadAgain() {
        for (change in listOf("time", "size")) {
            val phone = Phone("p$change")
            val band = Band()
            phone.read(band)
            val more = bytes(today, if (change == "size") 41 else 40, 50)
            band.files[name(3)] = more
            if (change == "time") band.hours[name(3)] = 2
            assertEquals(change == "time", more.size == bytes(today).size)
            band.asked.clear()
            assertTrue(phone.read(band).complete)
            assertEquals(change, listOf(name(14), name(3)), band.asked)
        }
    }

    @Test
    fun aFileWithoutATimeIsNotTrustedWhenOthersHaveOne() {
        val phone = Phone("p")
        val band = Band()
        band.hours[name(3)] = null
        phone.read(band)
        band.asked.clear()
        assertEquals("2 van 15 24/7-bestanden, ${2 * bytes(today).size / 1000} kB, 1 zonder tijd in de lijst", phone.read(band).auto)
        assertEquals(listOf(name(14), name(3)), band.asked)
        // No file has a time: the size must be sufficient, and the log says it.
        val none = Band()
        for (i in 0..14) none.hours[name(i)] = null
        val other = Phone("q")
        other.read(none)
        none.asked.clear()
        assertTrue(other.read(none).auto.endsWith(", 15 zonder tijd in de lijst"))
        assertEquals(listOf(name(14)), none.asked)
        assertFalse("zonder" in Phone("r").read(Band()).auto)
    }

    @Test
    fun aNightThatWasNotCompleteAtTheStartIsAskedAgainAtTheEnd() {
        fun band(sleeps: List<Any?>, recharges: List<Any?>) = object : Band(2) {
            val s = ArrayDeque(sleeps); val r = ArrayDeque(recharges)
            override suspend fun sleep(day: LocalDate): Any? { super.sleep(day); return s.removeFirst() }
            override suspend fun recharge(day: LocalDate): Any? { super.recharge(day); return r.removeFirst() }
        }
        val good = Band(1).night(today)
        val bare = Band(1).night(today, skin = false)
        val charge = listOf(mapOf("sleepResultDate" to today))
        val cases = listOf(
            listOf(emptyList<Any>(), good) to listOf(emptyList<Any>(), charge),
            listOf(null, good) to listOf(charge, charge),
            listOf(bare, good) to listOf(charge, charge),
            listOf(good, good) to listOf(emptyList<Any>(), charge),
            // The second answer holds less: the first one stays.
            listOf(good, emptyList<Any>()) to listOf(emptyList<Any>(), charge),
            listOf(bare, emptyList<Any>()) to listOf(charge, emptyList<Any>()),
        )
        cases.forEachIndexed { i, (s, r) ->
            val phone = Phone("p$i")
            val band = band(s, r)
            assertTrue(phone.read(band).complete)
            assertEquals("$i", listOf("sleep", "recharge"), band.order.takeLast(2))
            assertEquals("$i", 2, band.order.count { it == "sleep" })
            assertEquals("$i", Records.gson.toJsonTree(if (i == 5) bare else good), phone.local.data("ble_sleep", "$today"))
            assertEquals("$i", Records.gson.toJsonTree(charge), phone.local.data("ble_nightly_recharge", "$today"))
        }
        val whole = band(listOf(good, good), listOf(charge, charge)) // two days, each asked one time
        Phone("whole").read(whole, today.minusDays(1))
        assertEquals(2, whole.order.count { it == "sleep" })
    }

    @Test
    fun aStopInTheMiddleKeepsTheFilesThatCameAndTheDaysStayOpen() {
        val phone = Phone("p")
        val yesterday = today.minusDays(1)
        val band = object : Band() {
            override suspend fun autoFile(name: String): ByteArray {
                if (name == name(13)) { currentCoroutineContext()[Job]!!.cancel(); throw IOException("hidden by the SDK") }
                return super.autoFile(name)
            }
        }
        var done = false
        runBlocking { launch { phone.reads(band, yesterday); done = true }.join() }
        assertFalse("no summary, thus no day becomes final", done)
        for (kind in listOf("ble_hr247", "ble_ppi247")) {
            assertTrue(phone.local.data(kind, "$today") != null)
            assertNull(phone.local.data(kind, "$yesterday"))
            assertTrue("raw/$kind/$today.json.nh" in phone.pending())
        }
        // The next read gives the same records as a read without a stop.
        val other = Phone("q")
        assertTrue(phone.read(Band(), yesterday).complete && other.read(Band(), yesterday).complete)
        assertEquals(other.pending(), phone.pending())
    }

    @Test
    fun theStepsAddUp() {
        var t = 0L
        val steps = Steps { t }
        t = 1_500_000_000; steps.done("a")
        t = 2_000_000_000; steps.done("b")
        t = 3_000_000_000; steps.done("a")
        assertEquals("a 2.5 s, b 0.5 s", "$steps")
    }

    private companion object {
        /** The PPI message in [bytes]: 40 samples in three lists. */
        val AutoReadTail: ByteArray = run {
            val values = TestPb.packed(List(40) { if (it == 0) 120 else 2 })
            TestPb.msg(1 to 1, 2 to TestPb.msg(1 to 8, 2 to 5), 3 to TestPb.msg(1 to values, 2 to values, 3 to TestPb.packed(List(40) { 1 })))
        }
    }
}
