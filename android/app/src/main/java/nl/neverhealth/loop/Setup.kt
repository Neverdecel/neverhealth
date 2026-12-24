package nl.neverhealth.loop

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager

/** The wizard's steps, in order. FTU only appears for a band that was factory reset. */
enum class Step { INTRO, PERMISSIONS, FIND, FTU, BACKGROUND, FIRST_READ, DONE }

/** Everything the wizard needs to decide where the user is. Live checks plus remembered progress. */
data class SetupState(
    val introSeen: Boolean,
    val bluetoothPermission: Boolean,
    val bluetoothOn: Boolean,
    val probeOk: Boolean,
    val ftuNeeded: Boolean,
    val associated: Boolean,
    val backgroundSkipped: Boolean,
    val firstReadOk: Boolean,
)

fun currentStep(s: SetupState): Step = when {
    !s.introSeen -> Step.INTRO
    !s.bluetoothPermission || !s.bluetoothOn -> Step.PERMISSIONS
    !s.probeOk -> Step.FIND
    s.ftuNeeded -> Step.FTU
    !s.associated && !s.backgroundSkipped -> Step.BACKGROUND
    !s.firstReadOk -> Step.FIRST_READ
    else -> Step.DONE
}

fun visibleSteps(s: SetupState): List<Step> = Step.entries.filter { it != Step.FTU || s.ftuNeeded }

/** Phone-side checks and the wizard's remembered progress. No health data in here. */
class Setup(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("setup", Context.MODE_PRIVATE)

    var introSeen by flag("intro_seen")
    var probeOk by flag("probe_ok")
    var ftuNeeded by flag("ftu_needed")
    var backgroundSkipped by flag("background_skipped")
    var finished by flag("finished")
    var probeSummary: String?
        get() = prefs.getString("probe_summary", null)
        set(v) = prefs.edit().putString("probe_summary", v).apply()
    /** The band's Bluetooth address, from the first connection or the existing pairing. */
    var address: String?
        get() = prefs.getString("address", null)
        set(v) = prefs.edit().putString("address", v).apply()

    fun bluetoothPermission() = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        .all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun notificationPermission() =
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun bluetoothOn() = ctx.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    fun batteryUnrestricted() =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    fun flowInstalled() = runCatching { ctx.packageManager.getPackageInfo(FLOW_PACKAGE, 0) }.isSuccess

    /** The band in this phone's Bluetooth pairings (made by Polar Flow), if any. */
    @SuppressLint("MissingPermission")
    fun pairedLoop(deviceId: String): PairedLoop? {
        if (!bluetoothPermission()) return null
        return runCatching {
            ctx.getSystemService(BluetoothManager::class.java).adapter.bondedDevices
                .firstOrNull { it.name?.contains(deviceId, ignoreCase = true) == true }
                ?.let { PairedLoop(it.name, it.address) }
        }.getOrNull()
    }

    fun associated(): Boolean = runCatching {
        val known = address
        if (known != null) Loop.api.isAssociated(known) else Loop.api.getAssociatedDeviceAddresses().isNotEmpty()
    }.getOrDefault(false)

    fun state(status: Status) = SetupState(
        introSeen = introSeen,
        bluetoothPermission = bluetoothPermission(),
        bluetoothOn = bluetoothOn(),
        probeOk = probeOk,
        ftuNeeded = ftuNeeded,
        associated = associated(),
        backgroundSkipped = backgroundSkipped,
        firstReadOk = status.lastLoopSync != null,
    )

    private fun flag(key: String) = object : kotlin.properties.ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = prefs.getBoolean(key, false)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
        }
    }

    companion object {
        const val FLOW_PACKAGE = "fi.polar.polarflow"
    }
}

data class PairedLoop(val name: String, val address: String)
