package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.touchscreen.reportScope
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.simulator.JobScenario
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class MachiningMotionSessionTest {
    @Test fun earlyRotaryCompletionStaleConfirmationAndShiftedWorkFrame() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val peer = SimulatedJobController(JobScenario.EARLY_COMPLETION, toolheadId = 15, rotary = true, subscriptionScope = scope.reportScope())
        val wire = ControllerSession(scope, { peer })
        try {
            withTimeout(20_000) {
                wire.connect()
                wire.subscribeEnclosureTelemetry()
                wire.subscribeControllerState()
                wire.enclosureReports.first { it != null }
                val report = wire.nextControllerState()
                val coordinates = ReadOnlyCommands.coordinates()
                val initial = wire.query(coordinates)
                val snapshot = DashboardSnapshot(wire.query(ReadOnlyCommands.productInfo()),
                    wire.query(ReadOnlyCommands.modules()), initial, emptyList(), emptyList(),
                    cnc = listOf(wire.query(ReadOnlyCommands.cncStatus(7))),
                    enclosures = listOf(wire.query(ReadOnlyCommands.enclosureStatus(9))))
                val refreshed = Channel<Unit>(Channel.CONFLATED)
                val machine = MachiningMachine(scope, wire, MutableStateFlow(DashboardState(ConnectionState.CONNECTED,
                    snapshot, controllerState = report)), { true }, { refreshed.trySend(Unit) })
                suspend fun run(block: suspend (ControllerSession) -> Unit): CoordinateInfo {
                    machine.perform(block = block)
                    while (machine.busy) refreshed.receive()
                    assertNull(machine.error)
                    return wire.query(coordinates)
                }
                fun b(degrees: Int) = listOf(AxisPosition(MotionAxis.B, FixedPoint.wholeUnits(degrees)))
                val rotated = run { machine.moveChecked(it, initial, b(90), idleMotion) }
                assertEquals(90.0, rotated.logical(MotionAxis.B), 0.0)
                machine.perform { machine.moveChecked(it, initial, b(-90), idleMotion) }
                while (machine.busy) refreshed.receive()
                assertNotNull(machine.error)
                assertEquals(rotated, wire.query(coordinates))
                val zero = run { machine.originChecked(it, rotated, b(0), idleMotion) }
                assertEquals(0.0, zero.logical(MotionAxis.B), 0.0)
                assertEquals(90.0, zero.machinePosition(MotionAxis.B), 0.0)
                val moved = run { machine.moveChecked(it, zero, b(-10), idleMotion) }
                assertEquals(80.0, moved.machinePosition(MotionAxis.B), 0.0)
                val absolute = run { machine.frameChecked(it, moved, CoordinateSystem.MACHINE, idleMotion) }
                assertEquals(80.0, absolute.logical(MotionAxis.B), 0.0)
                machine.close()
            }
        } finally {
            wire.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }
}
