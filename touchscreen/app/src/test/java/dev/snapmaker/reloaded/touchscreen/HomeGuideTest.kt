package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.machine.DashboardSnapshot
import dev.snapmaker.reloaded.machine.DashboardState
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.machining.SetupStep
import org.junit.Assert.*
import org.junit.Test

class HomeGuideTest {
    private val head = ModuleInfo(3, 15, 0, 2, 45, 1, "2.8")
    private val machine = DashboardSnapshot(ProductInfo(1, 1, 123, "2.8", "Artisan"), listOf(head),
        CoordinateInfo(false, 0, false, emptyList(), emptyList()), emptyList(), emptyList())
    private val idle = DashboardState(ConnectionState.CONNECTED, machine,
        controllerState = ControllerStateReport(ControllerMode.IDLE.code, false))

    @Test fun onlyAnIdleIdentifiableConfigurationCanPrompt() {
        assertNull(homeGuide(123, listOf(head.copy(deviceId = 13))))
        val guide = checkNotNull(idle.idleGuide())
        assertEquals(guide.key, homeGuide(123, listOf(head.copy(key = 5)))?.key)
        assertNotEquals(guide.key, homeGuide(123, listOf(head.copy(serialNumber = 46)))?.key)
        assertNull(homeGuide(123, listOf(head.copy(serialNumber = -1))))
        assertNull(homeGuide(123, listOf(head, head.copy(deviceId = 14))))
        assertNull(idle.copy(connection = ConnectionState.DISCONNECTED).idleGuide())
        assertNull(idle.copy(controllerState = ControllerStateReport(0, true)).idleGuide())
        assertNull(idle.copy(controllerState = ControllerStateReport(ControllerMode.POWER_LOSS.code, false)).idleGuide())
        assertNull(idle.copy(snapshot = machine.copy(modules = listOf(head.copy(deviceId = 14)),
            laserLocks = mapOf(head.key to LaserSafetyLock(true)))).idleGuide())
    }

    @Test fun switchingBackFromRotaryRequiresFreshSetupEvenWithOldCompletion() {
        val laser = head.copy(deviceId = 14)
        val flat = checkNotNull(homeGuide(123, listOf(laser))?.plan)
        val rotary = checkNotNull(homeGuide(123, listOf(laser, head.copy(deviceId = 6, key = 4, serialNumber = 56)))?.plan)
        assertEquals(flat.configurationKey, rotary.configurationKey)
        assertEquals(SetupStep.CAMERA, flat.resume(SetupStep.CAMERA.name, flat.key))
        assertEquals(SetupStep.THICKNESS, flat.resume(SetupStep.COMPLETE.name, rotary.key))
        assertEquals(SetupStep.CENTER, rotary.resume(SetupStep.COMPLETE.name, flat.key))
    }
}
