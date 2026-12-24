package nl.neverhealth.loop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SdkCrashTest {
    private fun frame(cls: String, method: String) = StackTraceElement(cls, method, "x.kt", 1)

    /** The first frames of a crash of version 0.13.1. */
    private val monitor = arrayOf(
        frame("com.polar.androidcommunications.common.ble.ChannelUtils\$Companion\$monitorNotifications\$1", "invokeSuspend"),
        frame("kotlinx.coroutines.flow.ChannelFlowBuilder", "collectTo\$suspendImpl"),
    )
    private val lost = "com.polar.androidcommunications.api.ble.exceptions.BleDisconnected"

    @Test
    fun onlyTheLostConnectionInTheMonitorsOfTheSdkCounts() {
        assertTrue(SdkCrash.isLostMonitor(lost, monitor))
        // The same exception from a different place, and a different exception from the same place, are faults.
        assertFalse(SdkCrash.isLostMonitor(lost, arrayOf(frame("nl.neverhealth.loop.Loop", "sync")) + monitor))
        assertFalse(SdkCrash.isLostMonitor("java.lang.IllegalStateException", monitor))
        assertFalse(SdkCrash.isLostMonitor(lost, emptyArray()))
    }

    @Test
    fun theHandlerStopsTheAppForEachOtherException() {
        val log = mutableListOf<String>()
        val stopped = mutableListOf<Throwable>()
        val handler = SdkCrash.handler({ _, e -> stopped += e }, log::add) { it is java.io.IOException }
        handler.uncaughtException(Thread.currentThread(), java.io.IOException("lost"))
        assertEquals(0, stopped.size)
        assertTrue(log.single().startsWith("Verbinding met de Loop viel weg"))
        val fault = IllegalStateException("fault")
        handler.uncaughtException(Thread.currentThread(), fault)
        assertEquals(listOf<Throwable>(fault), stopped)
        assertTrue(log.last().startsWith("CRASH in"))
        // Without a different test, the handler accepts only the exception of the SDK.
        SdkCrash.handler({ _, e -> stopped += e }, log::add).uncaughtException(Thread.currentThread(), java.io.IOException("other"))
        assertEquals(2, stopped.size)
    }

    /** The app goes on after the handler returns: the scope of the SDK and its threads still work. */
    @Test
    fun theThreadsSurviveAnExceptionThatTheHandlerTakes() = runBlocking {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        val seen = mutableListOf<Throwable>()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> synchronized(seen) { seen += e } }
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope.launch { launch { throw IllegalStateException("monitor") } }.join()
            assertEquals(5, scope.async { 5 }.await())
            assertEquals(listOf("monitor"), synchronized(seen) { seen.map { it.message } })
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }
}
