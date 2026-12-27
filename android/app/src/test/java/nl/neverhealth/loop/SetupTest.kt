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
    fun theDeviceIdComesFromTheBluetoothName() {
        assertEquals(FoundBand("0A1B2C3D", "Polar Loop 0A1B2C3D"), FoundBand.of("Polar Loop 0A1B2C3D"))
        assertEquals("0A1B2C3D", FoundBand.of("Polar Loop Gen 2 0a1b2c3d", paired = true)?.id)
        for (name in listOf(null, "", "Polar", "Polar Loop", "Polar Loop 1234", "Headphones 0A1B2C3D")) assertEquals(null, FoundBand.of(name))
    }

    @Test
    fun theListOfBands() {
        val h10 = FoundBand("11111111", "Polar H10 11111111", paired = true)
        val mine = FoundBand("0A1B2C3D", "Polar Loop 0A1B2C3D", paired = true)
        val other = FoundBand("0A1B2C3E", "Polar Loop 0A1B2C3E")
        assertEquals(listOf(mine, other, h10), FoundBand.list(listOf(h10, mine), listOf(other, mine.copy(paired = false))))
        assertEquals("a chest strap is no Loop", mine, FoundBand.certain(listOf(h10, mine)))
        assertEquals("two Loops need a question", null, FoundBand.certain(listOf(mine, other.copy(paired = true))))
        assertEquals(null, FoundBand.certain(listOf(h10)))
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
