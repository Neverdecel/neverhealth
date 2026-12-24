package nl.neverhealth.loop

/**
 * A fault of the Polar SDK 9.0.0 (also in 9.1.0) that can stop the app. After each connection, the SDK
 * starts its own coroutines that watch the services of the band (`BDBleApiImpl`, "Data monitor"). When the connection
 * drops before such a coroutine starts to listen, it throws BleDisconnected, and nothing in the SDK catches it. Our
 * code cannot catch it either: the scope is private to the SDK. The calls of the read itself fail as usual.
 */
object SdkCrash {
    /**
     * The handler of the app. A lost monitor gives a line in the log. Each other exception goes to the log and to
     * [previous], which stops the app.
     */
    fun handler(
        previous: Thread.UncaughtExceptionHandler?, log: (String) -> Unit, lostMonitor: (Throwable) -> Boolean = ::isLostMonitor,
    ) = Thread.UncaughtExceptionHandler { thread, e ->
        if (lostMonitor(e)) {
            runCatching { log("Verbinding met de Loop viel weg tijdens het verbinden (${e.javaClass.simpleName} in de SDK)") }
        } else {
            runCatching { log("CRASH in ${thread.name}: ${e.stackTraceToString().take(6000)}") }
            previous?.uncaughtException(thread, e)
        }
    }

    /** Only this exception, thrown by the monitor of the SDK. Each other exception is a fault and stops the app. */
    fun isLostMonitor(e: Throwable): Boolean = isLostMonitor(e.javaClass.name, e.stackTrace)

    fun isLostMonitor(exception: String, stack: Array<StackTraceElement>): Boolean =
        exception == "com.polar.androidcommunications.api.ble.exceptions.BleDisconnected" &&
            stack.firstOrNull()?.className?.startsWith("com.polar.androidcommunications.common.ble.ChannelUtils\$Companion\$monitorNotifications") == true
}
