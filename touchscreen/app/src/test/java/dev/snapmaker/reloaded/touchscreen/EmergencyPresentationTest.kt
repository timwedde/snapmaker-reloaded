package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.machine.EmergencyObservation
import org.junit.Assert.*
import org.junit.Test

class EmergencyPresentationTest {
    @Test fun staleTapCannotRouteWhilePressedOrDuplicateAnActiveRecovery() {
        val emergency = EmergencyPresentation()
        emergency.observe(EmergencyObservation(false))
        emergency.updateExisting(EmergencyObservation(true))
        emergency.requestRecovery()
        assertEquals(0L, emergency.state.value.request)
        emergency.updateExisting(EmergencyObservation(false))
        emergency.requestRecovery()
        val first = emergency.state.value.request
        assertTrue(first > 0L)
        emergency.requestRecovery()
        assertEquals(first, emergency.state.value.request)
        emergency.verified()
        emergency.observe(EmergencyObservation())
        emergency.requestRecovery()
        assertTrue(emergency.state.value.request > first)
    }
}
