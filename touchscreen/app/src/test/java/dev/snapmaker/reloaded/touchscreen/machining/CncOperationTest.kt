package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.touchscreen.reportScope
import dev.snapmaker.reloaded.controller.AccessoryWorkType
import dev.snapmaker.reloaded.controller.EnclosureCommands
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.machine.DashboardSnapshot
import dev.snapmaker.reloaded.machine.DashboardState
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class CncOperationTest {
    @Test fun stageAndStartRequireLiveSessionAndMonitorStopsOnExitOrDisabledDoorDetection() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val peer = SimulatedJobController(toolheadId = 15, subscriptionScope = scope.reportScope())
        val wire = ControllerSession(scope, { peer })
        try {
            withTimeout(20_000) {
                wire.connect()
                suspend fun door(enabled: Boolean) {
                    val request = EnclosureCommands.doorDetection(9, AccessoryWorkType.CNC, enabled)
                    assertEquals(0, request.decodeImmediateResult(wire.request(request.commandSet, request.commandId, request.payload)))
                }
                door(true)
                wire.subscribeEnclosureTelemetry()
                wire.subscribeControllerState()
                wire.enclosureReports.first { it != null }
                val report = wire.nextControllerState()
                val status = ReadOnlyCommands.cncStatus(7)
                val initial = wire.query(status)
                val snapshot = DashboardSnapshot(wire.query(ReadOnlyCommands.productInfo()), wire.query(ReadOnlyCommands.modules()),
                    wire.query(ReadOnlyCommands.coordinates()), emptyList(), emptyList(), cnc = listOf(initial),
                    enclosures = listOf(wire.query(ReadOnlyCommands.enclosureStatus(9))))
                val refreshed = Channel<Unit>(Channel.CONFLATED)
                val machine = MachiningMachine(scope, wire, MutableStateFlow(DashboardState(ConnectionState.CONNECTED,
                    snapshot, controllerState = report)), { true }, { refreshed.trySend(Unit) })
                suspend fun settle() {
                    while (machine.busy) refreshed.receive()
                    assertNull(machine.error)
                }
                machine.perform { machine.stageTarget(it, initial, 9000) }
                settle()
                assertTrue(wire.query(status).stopped())
                assertEquals(9000L, wire.query(status).targetRpm)

                val visible = AtomicBoolean(true)
                machine.perform { machine.startCnc(it, 9000, 9, visible) }
                visible.set(false)
                while (machine.busy) refreshed.receive()
                assertNotNull(machine.error)
                assertTrue(wire.query(status).stopped())

                repeat(2) { index ->
                    machine.perform { machine.startCnc(it, 9000, 9, AtomicBoolean(true)) }
                    settle()
                    assertEquals(1, wire.query(status).runState)
                    assertFalse(machine.canLeave)
                    if (index == 0) machine.stopSpindleOnExit() else door(false)
                    while (machine.spindleArmed) refreshed.receive()
                    settle()
                    assertTrue(wire.query(status).stopped())
                }
                machine.close()
            }
        } finally {
            wire.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }
}
