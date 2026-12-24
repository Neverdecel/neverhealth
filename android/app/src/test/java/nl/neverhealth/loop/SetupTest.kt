package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.Instant

class SetupTest {
    private val fresh = SetupState(
        introSeen = false, bluetoothPermission = false, bluetoothOn = false, probeOk = false,
        ftuNeeded = false, associated = false, backgroundSkipped = false, firstReadOk = false,
    )

    @Test
    fun stepsFollowInOrder() {
        assertEquals(Step.INTRO, currentStep(fresh))
        var s = fresh.copy(introSeen = true)
        assertEquals(Step.PERMISSIONS, currentStep(s))
        s = s.copy(bluetoothPermission = true)
        assertEquals("Bluetooth off still blocks", Step.PERMISSIONS, currentStep(s))
        s = s.copy(bluetoothOn = true)
        assertEquals(Step.FIND, currentStep(s))
        s = s.copy(probeOk = true)
        assertEquals(Step.BACKGROUND, currentStep(s))
        assertEquals(Step.FIRST_READ, currentStep(s.copy(backgroundSkipped = true)))
        s = s.copy(associated = true)
        assertEquals(Step.FIRST_READ, currentStep(s))
        assertEquals(Step.DONE, currentStep(s.copy(firstReadOk = true)))
    }

    @Test
    fun ftuOnlyForAResetBand() {
        val connected = fresh.copy(introSeen = true, bluetoothPermission = true, bluetoothOn = true, probeOk = true)
        assertFalse(Step.FTU in visibleSteps(connected))
        val reset = connected.copy(ftuNeeded = true)
        assertEquals(Step.FTU, currentStep(reset))
        assertEquals(Step.entries.toList(), visibleSteps(reset))
    }

    @Test
    fun revokedPermissionSendsBackToPermissions() {
        val done = SetupState(true, true, true, true, false, true, false, true)
        assertEquals(Step.DONE, currentStep(done))
        assertEquals(Step.PERMISSIONS, currentStep(done.copy(bluetoothOn = false)))
    }

    @Test
    fun ftuTimeIsUtcWithLiteralZ() {
        assertEquals("2026-11-09T12:00:00Z", ftuDeviceTime(Instant.parse("2026-11-09T12:00:00.500Z")))
        assertEquals("2026-11-09T12:00:05Z", ftuDeviceTime(Instant.parse("2026-11-09T12:00:05Z")))
    }
}
