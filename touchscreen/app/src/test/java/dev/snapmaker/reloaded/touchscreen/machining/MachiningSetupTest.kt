package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.machining.SetupStep.*
import org.junit.Assert.*
import org.junit.Test

class MachiningSetupTest {
    private fun module(id: Int, serial: Long = 7) = ModuleInfo(7, id, 0, 2, serial, 1, "2.8")
    private val rotary = module(6, 8).copy(key = 8)

    @Test fun rotaryReplacesLaserCalibrationButPreservesTheCncGuide() {
        for (id in laserHeads + cncHeads) {
            val head = module(id)
            val flat = checkNotNull(MachiningSetup.from(123, listOf(head)))
            val four = checkNotNull(MachiningSetup.from(123, listOf(head, rotary)))
            assertNotEquals(flat.key, four.key)
            if (id in cncHeads) {
                assertEquals(listOf(GOGGLES, MATERIAL, BIT, TOOLS), flat.steps)
                assertEquals(flat.steps, four.steps)
                assertEquals(GOGGLES, flat.resume(BIT.name))
            } else {
                assertEquals(listOf(CENTER), four.steps)
                assertEquals(CENTER, four.resume(CAMERA.name))
                assertEquals(when (id) {
                    2 -> listOf(MANUAL_FOCUS, CAMERA)
                    14 -> listOf(THICKNESS, CAMERA)
                    else -> listOf(PLATFORM)
                }, flat.steps)
                assertEquals(flat.steps.last(), flat.resume(CAMERA.name))
            }
        }
    }

    @Test fun historyFollowsPhysicalModulesAndAmbiguousInventoryCannotResume() {
        val head = module(14)
        val modules = listOf(head, rotary)
        val guide = checkNotNull(MachiningSetup.from(123, modules))
        assertEquals(guide, MachiningSetup.from(123, modules.map { it.copy(key = it.key + 10) }))
        assertNotEquals(guide, MachiningSetup.from(124, modules))
        assertNotEquals(guide, MachiningSetup.from(123, listOf(head.copy(serialNumber = 100), rotary)))
        assertNotEquals(guide, MachiningSetup.from(123, listOf(head, rotary.copy(serialNumber = 42))))
        assertNull(MachiningSetup.from(123, modules + module(1)))
        assertNull(MachiningSetup.from(123, modules + rotary))
        assertNull(MachiningSetup.from(123, listOf(head, rotary.copy(status = 5))))
        assertNull(MachiningSetup.from(123, listOf(module(13))))
        assertNull(MachiningSetup.from(0, modules))
    }
}
