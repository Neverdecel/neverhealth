package nl.neverhealth.loop

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Looper
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.Tracer
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.StartStopToken
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.foreground.SystemForegroundService
import androidx.work.impl.model.WorkGenerationalId
import androidx.work.impl.model.WorkSpec
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config as Robo
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A read that runs in the foreground until something stops it, with the start of [SyncWorker] and without a band. */
class FakeRead(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val mine = test.get()
        starts.incrementAndGet()
        if (hold) while (test.get() == mine) Thread.sleep(1) // experiment: not before the next test began
        setForeground(ForegroundInfo(42, Notification.Builder(applicationContext, "sync").build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE))
        try {
            while (true) delay(50) // not awaitCancellation: the garbage collector then ends the job
        } catch (e: CancellationException) {
            reason = stopReason
            throw e
        }
    }

    companion object {
        val starts = AtomicInteger()
        @Volatile var reason = 0
        @Volatile var hold = false
        val test = AtomicInteger()
    }
}

/**
 * A read whose data is in ([SyncWorker]: onData), and that then cleans the band until something stops it. The rule for
 * the start and the plan for the night are the real ones. The morning is invented: no night on the band yet.
 */
class FakeCleanup(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val real = SyncWorker(ctx, params)

    override suspend fun doWork(): Result {
        val status = Status(applicationContext)
        real.skipReason(status, inputData.getString("mode")!!)?.let { skipped += it; return Result.success() }
        assertTrue(real.planNightRead(status, SharedLocal.get(applicationContext), MORNING))
        status.lastLoopSync = Instant.now().toString()
        reads.incrementAndGet()
        while (true) delay(50)
    }

    companion object {
        val MORNING: LocalDateTime = LocalDateTime.of(2026, 11, 10, 7, 0)
        val reads = AtomicInteger()
        val skipped = CopyOnWriteArrayList<String>()
    }
}

/** WorkManager leaves a trace section open when it refuses an early start. Robolectric stops the job for that. */
private object NoTrace : Tracer {
    override fun isEnabled() = false
    override fun beginSection(label: String) = Unit
    override fun endSection() = Unit
    override fun beginAsyncSection(methodName: String, cookie: Int) = Unit
    override fun endAsyncSection(methodName: String, cookie: Int) = Unit
}

/**
 * The real WorkManager with a phone on the charger with a low battery (invented values). Android 17 starts a job with the constraint "battery not
 * low" when the phone started on the charger (BatteryService), and WorkManager wants more than 15%. The test takes
 * the place of Android: it starts each job that waits, and it gives the intents to the foreground service.
 */
@RunWith(RobolectricTestRunner::class)
@Robo(sdk = [35], application = Application::class)
class SyncLoopTest {
    private val app = RuntimeEnvironment.getApplication()
    private lateinit var wm: WorkManagerImpl
    private lateinit var foreground: ServiceController<SystemForegroundService>
    private var foregroundStarts = 0
    private val foregroundIds = mutableListOf<String?>()
    /** False: also the jobs that read are the real [SyncWorker]. Without a configuration, it ends with a failure. */
    private var fakeReads = true
    private var cleanups = false

    @Before
    fun start() {
        app.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("sync", "Sync", NotificationManager.IMPORTANCE_LOW))
        FakeRead.starts.set(0)
        FakeRead.reason = 0
        process()
        FakeRead.hold = false
        FakeRead.test.incrementAndGet()
    }

    /** A new process of the app, with the jobs that the database holds. */
    private fun process() {
        // The job that reads is a fake; each other job is the real SyncWorker.
        val factory = object : WorkerFactory() {
            override fun createWorker(ctx: Context, name: String, params: WorkerParameters): ListenableWorker? =
                if (fakeReads && name == SyncWorker::class.java.name && params.inputData.getBoolean("reads", false)) if (cleanups) FakeCleanup(ctx, params) else FakeRead(ctx, params)
                else null
        }
        WorkManager.initialize(app, Configuration.Builder().setWorkerFactory(factory).setTracer(NoTrace).build())
        wm = WorkManagerImpl.getInstance(app)
        WorkManagerImpl.setDelegate(wm)
        foreground = Robolectric.buildService(SystemForegroundService::class.java).create()
    }

    private val db = Executors.newSingleThreadExecutor()

    @After
    fun stop() {
        // A read can still be on its way to the foreground when its test ends. Robolectric gives its intent to the test
        // that runs at that moment, thus the next test counts it. WorkManager refuses the foreground to a cancelled job.
        wm.cancelAllWork().result.get()
        end()
        db.shutdown()
    }

    private fun end() {
        wm.workTaskExecutor.serialTaskExecutor.execute {}
        db.submit { wm.closeDatabase() }.get()
        // The next process gets a new instance.
        for (f in listOf("sDelegatedInstance", "sDefaultInstance")) WorkManagerImpl::class.java.getDeclaredField(f).apply { isAccessible = true }.set(null, null)
    }

    private fun battery(percent: Int) {
        app.sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL, percent)
            .putExtra(BatteryManager.EXTRA_SCALE, 100).putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
            .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC))
    }

    /** [android] until [done]: the first start of WorkManager in a test run is slow. */
    private fun androidUntil(vararg names: String, id: UUID? = null, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done() && System.nanoTime() < end) android(id, *names, ms = 20)
        assertTrue("not in 20 s: ${names.map { it to states(it) }}", done())
        // A short job can start in the foreground and end after the last look at the queue. WorkManager sends the
        // intent before the job continues, thus the intent of a job that ended is in the queue now.
        intents()
    }

    private fun ended(name: String) = states(name).let { it.isNotEmpty() && it.all(WorkInfo.State::isFinished) }

    /** Android for [ms]: starts [id], and the jobs with [names], each time that they wait and their time is there. */
    private fun android(id: UUID?, vararg names: String, ms: Long = 2_000) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            val ids = listOfNotNull(id?.toString()) + names.flatMap { n -> wm.getWorkInfosForUniqueWork(n).get().map { it.id.toString() } }
            for (i in ids) {
                val spec = db.submit<WorkSpec?> { wm.workDatabase.workSpecDao().getWorkSpec(i) }.get() ?: continue
                if (spec.state == WorkInfo.State.ENQUEUED && spec.calculateNextRunTime() <= System.currentTimeMillis() && !wm.processor.isEnqueued(i)) {
                    db.submit { wm.processor.startWork(StartStopToken(WorkGenerationalId(i, spec.generation))) }.get()
                }
            }
            intents()
            Thread.sleep(5)
        }
    }

    /** Gives the intents that wait to the foreground service, and counts the starts in the foreground. */
    private fun intents() {
        while (true) {
            val intent = shadowOf(app).nextStartedService ?: break
            if (intent.component?.className == SystemForegroundService::class.java.name) {
                if (intent.action == "ACTION_START_FOREGROUND") { foregroundStarts++; foregroundIds += intent.getStringExtra("KEY_WORKSPEC_ID") }
                foreground.get().onStartCommand(intent, 0, 1)
            }
        }
    }

    /** The periodic read of the versions up to 0.17.0, in the foreground, with the constraint of [SyncWorker.periodic]. */
    private fun old() = PeriodicWorkRequestBuilder<FakeRead>(SyncWorker.SYNC_HOURS, TimeUnit.HOURS)
        .setConstraints(SyncWorker.periodic().workSpec.constraints)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES).build()

    /** The last run of the job ended [hours] ago. WorkManager counts the wait after a stop from this time. */
    private fun waitedFor(hours: Long, vararg ids: UUID) = db.submit {
        for (id in ids) wm.workDatabase.workSpecDao().setLastEnqueueTime(id.toString(), System.currentTimeMillis() - TimeUnit.HOURS.toMillis(hours))
    }.get()

    /** The fault of the versions before this rule: a read with the constraint, in the foreground. */
    @Test
    fun aForegroundReadWithTheBatteryConstraintLoops() {
        battery(LOW)
        val job = old()
        wm.enqueue(job).result.get()
        waitedFor(10, job.id)
        androidUntil(id = job.id) { FakeRead.starts.get() > 10 }
        assertEquals(WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW, FakeRead.reason)
    }

    /** The third condition of the loop: a job that ran less than some hours ago gets its wait after a stop. */
    @Test
    fun aRecentJobWaitsAfterTheStop() {
        battery(LOW)
        val job = old()
        wm.enqueue(job).result.get()
        androidUntil(id = job.id) { FakeRead.reason != 0 }
        android(job.id)
        assertEquals(1, FakeRead.starts.get())
    }

    @Test
    fun above15PercentTheSameReadDoesNotStop() {
        battery(ENOUGH)
        val job = old()
        wm.enqueue(job).result.get()
        waitedFor(10, job.id)
        androidUntil(id = job.id) { FakeRead.starts.get() > 0 }
        android(job.id)
        assertEquals(1, FakeRead.starts.get())
        assertEquals(WorkInfo.State.RUNNING, wm.getWorkInfoById(job.id).get()!!.state)
    }

    @Test
    fun thePeriodicJobStartsOneReadThatKeepsRunning() {
        battery(LOW)
        SyncWorker.schedule(app)
        waitedFor(10, wm.getWorkInfosForUniqueWork("periodic").get().single().id)
        androidUntil("periodic", "periodic-read") { FakeRead.starts.get() > 0 }
        android(null, "periodic", "periodic-read")
        assertEquals(1, FakeRead.starts.get())
        assertEquals(listOf(WorkInfo.State.RUNNING), wm.getWorkInfosForUniqueWork("periodic-read").get().map { it.state })
    }

    @Test
    fun theNightJobStartsOneReadThatKeepsRunning() {
        battery(LOW)
        wm.enqueueUniqueWork("night", ExistingWorkPolicy.REPLACE, SyncWorker.night()).result.get()
        waitedFor(10, wm.getWorkInfosForUniqueWork("night").get().single().id)
        androidUntil("night", "night-read") { FakeRead.starts.get() > 0 }
        android(null, "night", "night-read")
        assertEquals(1, FakeRead.starts.get())
        assertEquals(listOf(WorkInfo.State.RUNNING), wm.getWorkInfosForUniqueWork("night-read").get().map { it.state })
    }

    /** The jobs of version 0.16.0 stay in the database after a kill or an update, also when they were running. */
    @Test
    fun aStoredLoopOfAnOlderVersionEndsAfterARestart() {
        battery(LOW)
        val constraint = Constraints.Builder().setRequiresBatteryNotLow(true).build()
        val periodic = PeriodicWorkRequestBuilder<SyncWorker>(2, TimeUnit.HOURS).setConstraints(constraint).build()
        val night = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraint).setInputData(workDataOf("mode" to "night")).build()
        wm.enqueueUniquePeriodicWork("periodic", ExistingPeriodicWorkPolicy.KEEP, periodic).result.get()
        wm.enqueueUniqueWork("night", ExistingWorkPolicy.KEEP, night).result.get()
        waitedFor(10, periodic.id, night.id)
        db.submit {
            for (id in listOf(periodic, night)) wm.workDatabase.workSpecDao().setState(WorkInfo.State.RUNNING, id.id.toString())
        }.get()
        end()
        process()
        SyncWorker.schedule(app) // App.onCreate
        androidUntil("periodic", "periodic-read", "night", "night-read") { FakeRead.starts.get() > 1 && ended("night") }
        android(null, "periodic", "periodic-read", "night", "night-read")
        assertEquals(2, FakeRead.starts.get()) // one for each kind; the read lock lets one of them read
        assertEquals(WorkInfo.State.SUCCEEDED, wm.getWorkInfosForUniqueWork("night").get().single().state)
        for (n in listOf("periodic-read", "night-read")) assertEquals(WorkInfo.State.RUNNING, wm.getWorkInfosForUniqueWork(n).get().single().state)
    }

    @Test
    fun theStateHoldsTheMainThreadOfAnAnr() {
        val trace = """
            ----- pid 1 at 2026-11-10 -----
            "Signal Catcher" daemon prio=10 tid=6 Runnable
              at a.Other.run(Other.java:1)

            "main" prio=5 tid=1 Blocked
              | group="main" sCount=1
              at a.Lock.take(Lock.java:7)
              - waiting to lock <0x1> (a a.Lock) held by thread 9

            "worker" prio=5 tid=9 Native
              at a.Worker.run(Worker.java:2)
        """.trimIndent()
        assertEquals(listOf("at a.Lock.take(Lock.java:7)", "- waiting to lock <0x1> (a a.Lock) held by thread 9"), Diagnostics.mainThread(trace.lineSequence()))
    }

    private fun jobs(name: String) = wm.getWorkInfosForUniqueWork(name).get()
    private fun states(name: String) = jobs(name).map { it.state }
    private fun full(kind: String) = repeat(JobGuard.MAX_STARTS) { assertTrue(JobGuard.start(app, kind)) }

    private fun startRead(kind: String) =
        wm.enqueueUniqueWork("$kind-read", ExistingWorkPolicy.REPLACE, SyncWorker.read(kind)).result.get()

    @Test
    fun aRefusedStartComesBackAfterTheWindow() {
        fakeReads = false
        full("periodic") // something unknown stopped this kind again and again
        startRead("periodic")
        androidUntil("periodic-read", "periodic-later") { ended("periodic-read") }
        assertEquals(listOf(WorkInfo.State.SUCCEEDED), states("periodic-read"))
        val later = jobs("periodic-later").single()
        assertEquals(WorkInfo.State.ENQUEUED, later.state)
        assertEquals(JobGuard.WINDOW_MIN * 60_000, later.initialDelayMillis)
        // It read nothing, thus it makes no day final.
        assertEquals(null, Status(app).lastCompleteRead)
        assertEquals(null, Status(app).lastAttempt)
        // An other kind of job does not wait for it.
        assertTrue(JobGuard.start(app, "night"))

        // The later job is refused too: it plans the next one, and does not lose the read.
        waitedFor(1, later.id)
        androidUntil("periodic-later") { wm.getWorkInfoById(later.id).get()!!.state.isFinished }
        assertEquals(WorkInfo.State.SUCCEEDED, wm.getWorkInfoById(later.id).get()!!.state)
        val next = jobs("periodic-later").single { it.id != later.id }
        assertEquals(WorkInfo.State.ENQUEUED, next.state)

        // After the window, the later job itself reads the band.
        JobGuard.ended(app, "periodic")
        fakeReads = true
        waitedFor(1, next.id)
        FakeRead.hold = true
        androidUntil("periodic-later", "periodic-read") { FakeRead.starts.get() > 0 }
        assertEquals(1, FakeRead.starts.get())
        assertEquals(WorkInfo.State.RUNNING, wm.getWorkInfoById(next.id).get()!!.state)
    }

    /** Android stops the read in the cleanup, and WorkManager starts the job again. */
    @Test
    fun aStopInTheCleanupKeepsOnePlanForTheNight() {
        SharedLocal.get(app).raw("ble_activity_samples", "2026-11-10", """[{"polarActivitySamplesDataList":[{"startTime":"2026-11-10T00:00",
            "metRecordingInterval":60,"stepRecordingInterval":60,"metSamples":[${List(420) { "1.0" }.joinToString(",")}],"stepSamples":[${List(420) { "0" }.joinToString(",")}],"activityInfoList":[
            {"activityClass":"SLEEP","timeStamp":"2026-11-10T00:00"},{"activityClass":"LIGHT","timeStamp":"2026-11-10T06:00"}]}]}]""")
        cleanups = true
        for (kind in listOf("night", "periodic")) {
            FakeCleanup.reads.set(0)
            FakeCleanup.skipped.clear()
            Status(app).lastLoopSync = null
            // The job that Android starts at the planned time, and the read that it starts.
            wm.enqueueUniqueWork("night", ExistingWorkPolicy.REPLACE, SyncWorker.night()).result.get()
            Status(app).nightReadAt = FakeCleanup.MORNING
            if (kind == "night") {
                waitedFor(1, jobs("night").single().id)
                androidUntil("night", "night-read") { ended("night") || FakeCleanup.reads.get() > 0 }
            } else startRead(kind)
            androidUntil("$kind-read") { FakeCleanup.reads.get() == 1 }
            val read = jobs("$kind-read").single().id
            fun plans() = jobs("night").filter { !it.state.isFinished }
            fun stop() {
                db.submit { wm.processor.stopForegroundWork(StartStopToken(WorkGenerationalId("$read", 0)), WorkInfo.STOP_REASON_TIMEOUT) }.get()
                androidUntil { states("$kind-read") != listOf(WorkInfo.State.RUNNING) }
            }
            assertEquals(kind, listOf(WorkInfo.State.ENQUEUED), plans().map { it.state })
            assertEquals(NightWait.RETRY_MIN * 60_000, plans().single().initialDelayMillis)
            stop()
            // No day became final, and the plan is there.
            assertEquals(null, Status(app).lastCompleteRead)
            assertEquals(kind, 1, plans().size)

            // A restart after the time without a new read: it reads again, and the plan moves.
            Status(app).lastLoopSync = Instant.now().minusSeconds(61 * 60).toString()
            waitedFor(1, read)
            androidUntil("$kind-read") { FakeCleanup.reads.get() == 2 }
            assertEquals(kind, 1, plans().size)
            stop()

            // WorkManager starts a job that waited before at once. The data is in, thus only an upload. The plan stays.
            androidUntil("$kind-read") { ended("$kind-read") }
            assertEquals(listOf("Loop is kort geleden gelezen: alleen uploaden"), FakeCleanup.skipped.toList())
            assertEquals(2, FakeCleanup.reads.get())
            assertEquals(kind, 1, plans().size)
            assertEquals(FakeCleanup.MORNING.plusMinutes(NightWait.RETRY_MIN), Status(app).nightReadAt)
        }
    }

    /** A read sets the time of the last read before its cleanup. The planned night read comes later than the gap. */
    @Test
    fun theEarlyTimeOfTheLastReadDoesNotHoldTheNightOrTheUser() {
        val worker = SyncWorker(app, params())
        val status = Status(app)
        fun after(minutes: Long, mode: String): String? {
            status.lastLoopSync = Instant.now().minusSeconds(minutes * 60).toString()
            return worker.skipReason(status, mode)
        }
        status.nightReadAt = FakeCleanup.MORNING
        assertTrue(after(0, "night") != null && after(9, "now") != null && after(59, "periodic") != null)
        assertEquals(null, after(0, "forced"))
        assertEquals(null, after(NightWait.RETRY_MIN, "night"))
        assertEquals(null, after(11, "now"))
        assertEquals(null, after(61, "periodic"))
    }

    private fun params(): WorkerParameters {
        var found: WorkerParameters? = null
        val factory = object : WorkerFactory() {
            override fun createWorker(ctx: Context, name: String, p: WorkerParameters): ListenableWorker? = null.also { found = p }
        }
        end()
        WorkManager.initialize(app, Configuration.Builder().setWorkerFactory(factory).setTracer(NoTrace).build())
        wm = WorkManagerImpl.getInstance(app)
        WorkManagerImpl.setDelegate(wm)
        startRead("periodic")
        androidUntil("periodic-read") { found != null && ended("periodic-read") }
        return found!!
    }

    /** A read holds the lock during its cleanup. A refused start must leave it, and its state on the screen. */
    @Test
    fun aRefusedStartLeavesTheLockOfTheReadThatRuns() {
        fakeReads = false
        assertTrue(SyncWorker.readLock.tryLock())
        SyncWorker.running.value = true
        try {
            full("periodic")
            startRead("periodic")
            androidUntil("periodic-read") { ended("periodic-read") }
            assertEquals(listOf(WorkInfo.State.SUCCEEDED), states("periodic-read"))
            assertEquals(listOf(WorkInfo.State.ENQUEUED), states("periodic-later"))
            assertTrue(SyncWorker.readLock.isLocked && SyncWorker.running.value)
            assertEquals(null, Status(app).lastAttempt)
        } finally {
            SyncWorker.running.value = false
            SyncWorker.readLock.unlock()
        }
        // The real worker needs classes that do not load here: the text shows that only the job with the lock frees it.
        val source = File("src/main/java/nl/neverhealth/loop/SyncWorker.kt").readText()
        assertTrue(Regex("""finally \{\s+if \(reading\) \{\s+running\.value = false\s+readLock\.unlock\(\)""").containsMatchIn(source))
        assertEquals(1, Regex("""readLock\.unlock\(""").findAll(source).count())
    }

    @Test
    fun aSecondPeriodicJobDoesNotStopTheReadThatRuns() {
        repeat(2) {
            wm.enqueueUniqueWork("night", ExistingWorkPolicy.REPLACE, SyncWorker.night()).result.get()
            waitedFor(1, jobs("night").single().id)
            androidUntil("night", "night-read") { ended("night") && FakeRead.starts.get() > 0 }
            android(null, "night", "night-read", ms = 300) // a read that REPLACE starts
            assertEquals(listOf(WorkInfo.State.SUCCEEDED), states("night"))
        }
        assertEquals(1, FakeRead.starts.get())
        assertEquals(listOf(WorkInfo.State.RUNNING), states("night-read"))
    }

    @Test
    fun sixNormalStartsAreNotRefused() {
        fakeReads = false
        repeat(JobGuard.MAX_STARTS + 1) {
            startRead("periodic")
            androidUntil("periodic-read") { ended("periodic-read") }
            assertEquals(listOf(WorkInfo.State.FAILED), states("periodic-read")) // no configuration: a normal end
        }
        assertEquals(emptyList<WorkInfo>(), jobs("periodic-later"))
    }

    @Test
    fun aStartByTheUserIsNeverRefused() {
        full("now")
        full("forced")
        for ((replace, kind) in listOf(false to "now", true to "forced")) {
            SyncWorker.runNow(app, replace)
            androidUntil("now") { ended("now") }
            assertEquals(listOf(WorkInfo.State.FAILED), states("now")) // it ran; there is no configuration
            assertEquals(emptyList<WorkInfo>(), jobs("$kind-later"))
        }
    }

    /** WorkManager can also repeat a stopped "now" job without the user. */
    @Test
    fun aRepeatedStartOfTheSameNowJobHasTheLimit() {
        full("now")
        val job = OneTimeWorkRequestBuilder<SyncWorker>().setInputData(workDataOf("mode" to "now")).setInitialRunAttemptCount(5).build()
        wm.enqueueUniqueWork("repeated", ExistingWorkPolicy.KEEP, job).result.get()
        waitedFor(10, job.id)
        androidUntil("repeated") { ended("repeated") }
        assertEquals(listOf(WorkInfo.State.SUCCEEDED), states("repeated"))
        assertEquals(listOf(WorkInfo.State.ENQUEUED), states("now-later"))
    }

    /** Version 0.16.0 planned a retry after a failed read. After the update, it waits, and then one read starts. */
    @Test
    fun aStoredRetryOfAnOlderVersionStartsOneRead() {
        battery(LOW)
        val job = PeriodicWorkRequestBuilder<SyncWorker>(2, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES).setInitialRunAttemptCount(1).build()
        wm.enqueueUniquePeriodicWork("periodic", ExistingPeriodicWorkPolicy.KEEP, job).result.get()
        end()
        process()
        SyncWorker.schedule(app) // App.onCreate
        android(null, "periodic", "periodic-read", ms = 500)
        assertEquals(0, FakeRead.starts.get())
        waitedFor(1, job.id)
        androidUntil("periodic", "periodic-read") { FakeRead.starts.get() > 0 }
        android(null, "periodic", "periodic-read", ms = 500)
        assertEquals(1, FakeRead.starts.get())
        assertEquals(listOf(WorkInfo.State.RUNNING), states("periodic-read"))
        assertEquals(listOf(WorkInfo.State.ENQUEUED), states("periodic"))
    }

    /** An upload has a constraint (network), thus it must not run in the foreground. */
    @Test
    fun anUploadDoesNotRunInTheForeground() {
        app.getSharedPreferences("neverhealth", Context.MODE_PRIVATE).edit().putString("config", """{"endpoint":"https://example.invalid",
            "bucket":"b","accessKeyId":"a","secretAccessKey":"s","publicKey":"${"A".repeat(43)}=","deviceId":"00000000"}""").commit()
        SyncWorker.sendLogs(app)
        androidUntil("upload") { ended("upload") }
        android(null, "upload", ms = 1_000)
        assertEquals("a job of a different test", emptyList<String?>(), foregroundIds - jobs("upload").map { "${it.id}" }.toSet())
        assertEquals(0, foregroundStarts)
        // The same way with a read: this test sees a job in the foreground.
        SyncWorker.runNow(app)
        androidUntil("now") { ended("now") }
        assertEquals(1, foregroundStarts)
    }

    @Test
    fun onlyStartsWithoutANormalEndCount() = runBlocking {
        suspend fun run(stopped: Boolean = false, always: Boolean = false, work: suspend () -> String = { "ran" }) =
            JobGuard.limited(app, "x", always, { stopped }, { "refused" }, work)
        repeat(20) { assertEquals("ran", run()) }
        // A stop during an upload that blocks: the work still returns, but it is no normal end.
        repeat(JobGuard.MAX_STARTS) { assertEquals("ran", run(stopped = true)) }
        assertEquals("refused", run())
        assertEquals("ran", run(stopped = true, always = true))
        assertEquals("refused", run())
        JobGuard.ended(app, "x")
        // The work never returns: a stop, or the end of the process.
        repeat(JobGuard.MAX_STARTS) { runCatching { run { throw CancellationException() } } }
        assertEquals("refused", run())
    }

    @Test
    fun theGuardLimitsTheStartsInTheWindow() {
        val t = 1_000_000_000L
        val minute = 60_000L
        fun start(now: Long) = JobGuard.start(app, "x", now = now)
        for (i in 0 until JobGuard.MAX_STARTS) assertTrue(start(t + i))
        assertFalse(start(t + 10))
        assertFalse(start(t + JobGuard.WINDOW_MIN * minute - 1))
        // The refused starts did not count, thus the later job runs.
        assertTrue(start(t + JobGuard.WINDOW_MIN * minute + 10))
        // The clock went back: the old times do not block.
        assertTrue(start(t - 1_000 * minute))
    }

    @Test
    fun theStateListsTheLaterJobs() {
        for (kind in listOf("periodic", "night", "now", "forced", "upload")) assertTrue(kind, "$kind-later" in Diagnostics.JOBS)
    }

    private companion object {
        const val LOW = 10
        const val ENOUGH = 50
    }
}
