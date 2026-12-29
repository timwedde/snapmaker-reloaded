package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.machine.MachineSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class SimulatedControllerTest {
    @Test fun `all normal scenarios complete discovery through real session and wire parser`() = runBlocking {
        for (scenario in Scenario.entries.filter { it != Scenario.REJECTED_QUERY && it != Scenario.SILENT_CONTROLLER }) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = MachineSession(scope, { SimulatedController(scenario) })
            try {
                session.connect()
                val state = withTimeout(4000) { session.state.first {
                    it.connection == ConnectionState.CONNECTED || it.connection == ConnectionState.ERROR
                } }
                assertEquals("$scenario: ${state.error}", ConnectionState.CONNECTED, state.connection)
                val snapshot = requireNotNull(state.snapshot)
                when (scenario) {
                    Scenario.PRINTING -> {
                        assertEquals(dev.snapmaker.reloaded.protocol.ControllerMode.PRINTING, state.controllerState?.mode)
                        assertTrue(state.controllerState!!.motionQueued)
                    }
                    Scenario.DUAL_EXTRUDER -> assertEquals(2, snapshot.fdm.single().extruders.size)
                    Scenario.FDM_WITH_ACCESSORIES -> {
                        assertEquals(2, snapshot.fdm.single().extruders.size)
                        assertEquals(9, snapshot.enclosures.single().key)
                        assertEquals(10, snapshot.purifiers.single().key)
                    }
                    Scenario.OFFLINE_MODULE -> { assertTrue(snapshot.fdm.isEmpty()); assertEquals(5, snapshot.modules.first().status) }
                    Scenario.CONTROLLER_FAULT -> assertEquals(517, state.faults!!.faults.single().owner)
                    Scenario.UNKNOWN_MODULE -> assertTrue(snapshot.modules.any { it.deviceId == 400 })
                    Scenario.LASER -> {
                        assertTrue(snapshot.laserLocks.getValue(7).enabled)
                        assertFalse(snapshot.enclosures.single().doorOpen)
                        assertTrue(snapshot.purifiers.single().filterPresent)
                    }
                    Scenario.CNC -> assertEquals(0L, snapshot.cnc.single().currentRpm)
                    else -> error("Unexpected scenario")
                }
                session.disconnect()
                assertNull(session.state.value.snapshot)
            } finally { session.close(); scope.coroutineContext.job.cancelAndJoin() }
        }
    }

    @Test fun `rejected discovery never publishes sample readings`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(scope, { SimulatedController(Scenario.REJECTED_QUERY) })
        try {
            session.connect()
            val state = withTimeout(4000) { session.state.first { it.connection == ConnectionState.ERROR } }
            assertNull(state.snapshot)
            assertNotNull(state.error)
        } finally { session.close(); scope.coroutineContext.job.cancelAndJoin() }
    }
}
