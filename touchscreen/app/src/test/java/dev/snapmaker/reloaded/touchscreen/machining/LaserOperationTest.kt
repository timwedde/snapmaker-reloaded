package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.touchscreen.reportScope
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.LaserCommands
import dev.snapmaker.reloaded.machine.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class LaserOperationTest {
    @Test fun changingContactOrStoredSettingsInvalidatesTheReviewedWrite() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val wire = ControllerSession(scope, { SimulatedJobController(toolheadId = 20, rotary = true, subscriptionScope = scope.reportScope()) })
        try {
            withTimeout(20_000) {
                wire.connect()
                wire.subscribeEnclosureTelemetry()
                wire.subscribeControllerState()
                wire.enclosureReports.first { it != null }
                val report = wire.nextControllerState()
                val position = wire.query(ReadOnlyCommands.coordinates())
                val status = wire.laserOffStatus(7)
                val snapshot = DashboardSnapshot(wire.query(ReadOnlyCommands.productInfo()),
                    wire.query(ReadOnlyCommands.modules()), position, emptyList(), emptyList(),
                    lasers = listOf(status), enclosures = listOf(wire.query(ReadOnlyCommands.enclosureStatus(9))))
                val refreshed = Channel<Unit>(Channel.CONFLATED)
                val machine = MachiningMachine(scope, wire, MutableStateFlow(DashboardState(ConnectionState.CONNECTED,
                    snapshot, controllerState = report)), { true }, { refreshed.trySend(Unit) })
                val field = LaserField.CENTER
                val initial = field.reported(status)
                val revised = listOf(FixedPoint(132375))
                suspend fun submit(contact: CoordinateInfo, new: List<FixedPoint>) {
                    machine.perform { machine.writeLaserSetting(it, field, initial, new, contact) }
                    while (machine.busy) refreshed.receive()
                }
                submit(position.copy(homed = !position.homed), revised)
                assertNotNull(machine.error)
                assertEquals(initial, field.read(wire, 7))
                submit(position, revised)
                assertNull(machine.error)
                assertEquals(revised, field.read(wire, 7))
                submit(position, listOf(FixedPoint(155000)))
                assertNotNull(machine.error)
                assertEquals(revised, field.read(wire, 7))

                val offsets = listOf(FixedPoint(-1250), FixedPoint(1725))
                machine.perform {
                    val before = LaserField.CROSS.read(it, 7)
                    machine.writeLaserSetting(it, LaserField.CROSS, before, offsets)
                    machine.send(it, LaserCommands.crosslight(7, true))
                }
                while (machine.busy) refreshed.receive()
                assertNull(machine.error)
                assertEquals(offsets, LaserField.CROSS.read(wire, 7))
                assertTrue(wire.laserRead(LaserCommands.readCrosslight(7)))
                assertTrue(wire.laserOffStatus(7).outputZero())
                machine.close()
            }
        } finally {
            wire.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }
}
