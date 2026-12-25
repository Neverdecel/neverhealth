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
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A read that runs in the foreground until something stops it, with the start of [SyncWorker] and without a band. */
class FakeRead(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        starts.incrementAndGet()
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
 * The real WorkManager with a phone on the charger at 4%. Android 17 starts a job with the constraint "battery not
 * low" when the phone started on the charger (BatteryService), and WorkManager wants more than 15%. The test takes
 * the place of Android: it starts each job that waits, and it gives the intents to the foreground service.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SyncLoopTest {
    private val app = RuntimeEnvironment.getApplication()
    private lateinit var wm: WorkManagerImpl
    private lateinit var foreground: ServiceController<SystemForegroundService>

    @Before
    fun start() {
        app.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("sync", "Sync", NotificationManager.IMPORTANCE_LOW))
        FakeRead.starts.set(0)
        FakeRead.reason = 0
        process()
    }

    /** A new process of the app, with the jobs that the database holds. */
    private fun process() {
        // The job that reads is a fake; each other job is the real SyncWorker.
        val factory = object : WorkerFactory() {
            override fun createWorker(ctx: Context, name: String, params: WorkerParameters): ListenableWorker? =
                if (name == SyncWorker::class.java.name && params.inputData.getBoolean("reads", false)) FakeRead(ctx, params) else null
        }
        WorkManager.initialize(app, Configuration.Builder().setWorkerFactory(factory).setTracer(NoTrace).build())
        wm = WorkManagerImpl.getInstance(app)
        WorkManagerImpl.setDelegate(wm)
        foreground = Robolectric.buildService(SystemForegroundService::class.java).create()
    }

    private val db = Executors.newSingleThreadExecutor()

    @After
    fun stop() {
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

    /** Android for [ms]: starts [id], and the jobs with [names], each time that they wait. */
    private fun android(id: UUID?, vararg names: String, ms: Long = 2_000) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            val ids = listOfNotNull(id?.toString()) + names.flatMap { n -> wm.getWorkInfosForUniqueWork(n).get().map { it.id.toString() } }
            for (i in ids) {
                val spec = db.submit<WorkSpec?> { wm.workDatabase.workSpecDao().getWorkSpec(i) }.get() ?: continue
                if (spec.state == WorkInfo.State.ENQUEUED && !wm.processor.isEnqueued(i)) {
                    db.submit { wm.processor.startWork(StartStopToken(WorkGenerationalId(i, spec.generation))) }.get()
                }
            }
            while (true) {
                val intent = shadowOf(app).nextStartedService ?: break
                if (intent.component?.className == SystemForegroundService::class.java.name) foreground.get().onStartCommand(intent, 0, 1)
            }
            Thread.sleep(5)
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
        battery(4)
        val job = old()
        wm.enqueue(job).result.get()
        waitedFor(10, job.id)
        android(job.id)
        assertTrue("${FakeRead.starts.get()} starts", FakeRead.starts.get() > 10)
        assertEquals(WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW, FakeRead.reason)
    }

    /** Why the stops of other days made no loop: a job that did not wait for hours gets its wait after a stop. */
    @Test
    fun aRecentJobWaitsAfterTheStop() {
        battery(4)
        val job = old()
        wm.enqueue(job).result.get()
        android(job.id)
        assertEquals(1, FakeRead.starts.get())
    }

    @Test
    fun above15PercentTheSameReadDoesNotStop() {
        battery(16)
        val job = old()
        wm.enqueue(job).result.get()
        waitedFor(10, job.id)
        android(job.id)
        assertEquals(1, FakeRead.starts.get())
        assertEquals(WorkInfo.State.RUNNING, wm.getWorkInfoById(job.id).get()!!.state)
    }

    @Test
    fun thePeriodicJobStartsOneReadThatKeepsRunning() {
        battery(4)
        SyncWorker.schedule(app)
        waitedFor(10, wm.getWorkInfosForUniqueWork("periodic").get().single().id)
        android(null, "periodic", "periodic-read")
        assertEquals(1, FakeRead.starts.get())
        assertEquals(listOf(WorkInfo.State.RUNNING), wm.getWorkInfosForUniqueWork("periodic-read").get().map { it.state })
    }

    @Test
    fun theNightJobStartsOneReadThatKeepsRunning() {
        battery(4)
        wm.enqueueUniqueWork("night", ExistingWorkPolicy.REPLACE, SyncWorker.night()).result.get()
        waitedFor(10, wm.getWorkInfosForUniqueWork("night").get().single().id)
        android(null, "night", "night-read")
        assertEquals(1, FakeRead.starts.get())
        assertEquals(listOf(WorkInfo.State.RUNNING), wm.getWorkInfosForUniqueWork("night-read").get().map { it.state })
    }

    /** The jobs of version 0.16.0 stay in the database after a kill or an update, also when they were running. */
    @Test
    fun aStoredLoopOfAnOlderVersionEndsAfterARestart() {
        battery(4)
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

    @Test
    fun aRefusedStartComesBackAfterTheWindow() {
        // No battery problem here: something unknown starts the same read again and again.
        repeat(JobGuard.MAX_STARTS) { assertTrue(JobGuard.start(app, "now")) }
        SyncWorker.runNow(app)
        android(null, "now", ms = 1_000)
        assertEquals(listOf(WorkInfo.State.SUCCEEDED), wm.getWorkInfosForUniqueWork("now").get().map { it.state })
        val later = wm.getWorkInfosForUniqueWork("now-later").get().single()
        assertEquals(WorkInfo.State.ENQUEUED, later.state)
        assertEquals(JobGuard.WINDOW_MIN * 60_000, later.initialDelayMillis)
        // It read nothing, thus it makes no day final.
        assertEquals(null, Status(app).lastCompleteRead)
        assertEquals(null, Status(app).lastAttempt)
        // An other kind of job does not wait for it.
        assertTrue(JobGuard.start(app, "forced"))
    }

    @Test
    fun theGuardLimitsTheStartsInTheWindow() {
        val t = 1_000_000_000L
        val minute = 60_000L
        for (i in 0 until JobGuard.MAX_STARTS) assertTrue(JobGuard.start(app, "x", t + i))
        assertFalse(JobGuard.start(app, "x", t + 10))
        assertFalse(JobGuard.start(app, "x", t + JobGuard.WINDOW_MIN * minute - 1))
        // The refused starts did not count, thus the later job runs.
        assertTrue(JobGuard.start(app, "x", t + JobGuard.WINDOW_MIN * minute + 10))
        // The clock went back: the old times do not block.
        assertTrue(JobGuard.start(app, "x", t - 1_000 * minute))
    }
}
