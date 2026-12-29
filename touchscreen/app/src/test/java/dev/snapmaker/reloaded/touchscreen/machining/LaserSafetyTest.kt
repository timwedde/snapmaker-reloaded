package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.machine.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.touchscreen.reportScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class LaserSafetyTest {
    @Test fun onlyPositiveUnambiguousDoorChecksPermitAiming() {
        val check = EnclosureDoorCheck(1, true)
        val closed = EnclosureStatus(9, 2, 0, listOf(check), false, 0)
        assertTrue(closed.permitsLaser(9))
        assertFalse(closed.permitsLaser(8))
        assertFalse(closed.copy(doorOpen = true).permitsLaser(9))
        assertFalse(closed.copy(status = 5).permitsLaser(9))
        for (checks in listOf(emptyList(), listOf(check, check), listOf(check.copy(enabled = false)),
            listOf(check.copy(workType = 2)))) {
            assertFalse(closed.copy(doorChecks = checks).permitsLaser(9))
        }
    }

    @Test fun unlockRequiresProductSuffixAndAimingStopsOnSafetyReportOrOperatorLoss() = runBlocking {
        exerciseLaser(stock = false)
    }

    @Test fun stockUnlockChecksPasswordButDoesNotOfferUnprotectedTimedOutput() = runBlocking {
        exerciseLaser(stock = true)
    }

    private suspend fun CoroutineScope.exerciseLaser(stock: Boolean) {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val peer = SimulatedJobController(toolheadId = 20, laserLocked = true, stockInventory = stock, subscriptionScope = scope.reportScope())
        val wire = ControllerSession(scope, { peer })
        try {
            withTimeout(20_000) {
                wire.connect()
                wire.subscribeEnclosureTelemetry()
                wire.subscribeLaserSafetyTelemetry()
                wire.subscribeControllerState()
                wire.enclosureReports.first { it != null }
                wire.laserSafetyReports.first { it != null }
                val report = wire.nextControllerState()
                val product = wire.query(ReadOnlyCommands.productInfo())
                val snapshot = DashboardSnapshot(product, wire.query(ReadOnlyCommands.modules()),
                    wire.query(ReadOnlyCommands.coordinates()), emptyList(), emptyList())
                val refreshed = Channel<Unit>(Channel.CONFLATED)
                val machine = MachiningMachine(scope, wire, MutableStateFlow(DashboardState(ConnectionState.CONNECTED,
                    snapshot, controllerState = report)), { true }, { refreshed.trySend(Unit) })
                val visible = AtomicBoolean(true)
                val lock = ReadOnlyCommands.laserSafetyLock(machine.head.key)
                val output = MachineInformationCommands.laserStatus(machine.head.key)
                val password = product.productSerialNumber.takeLast(4).lowercase()
                assertTrue(runCatching { machine.unlockAtStartup(password.drop(1), visible) }.isFailure)
                assertTrue(wire.query(lock).enabled)
                assertTrue(runCatching { machine.aimLaser(wire, visible) }.isFailure)
                assertTrue(wire.query(output).outputZero())
                machine.unlockAtStartup(password, visible)
                assertFalse(wire.query(lock).enabled)
                if (stock) {
                    assertFalse(machine.guardedLaserOutput)
                    assertTrue(runCatching { machine.aimLaser(wire, visible) }.isFailure)
                    assertTrue(wire.query(output).outputZero())
                    machine.close()
                    return@withTimeout
                }
                suspend fun aim() {
                    machine.perform { machine.aimLaser(it, visible) }
                    while (machine.busy) refreshed.receive()
                    assertNull(machine.error)
                    assertTrue(machine.laserArmed)
                    assertEquals(0.2, wire.query(output).currentPower, 0.0001)
                }
                suspend fun awaitStop() = withTimeout(4000) {
                    while (machine.laserArmed || machine.busy) refreshed.receive()
                    assertTrue(wire.query(output).outputZero())
                }
                aim()
                peer.simulateLaserSafety(1)
                awaitStop()
                peer.simulateLaserSafety(0)
                wire.laserSafetyReports.first { it?.records?.single()?.state == 0 }
                aim()
                visible.set(false)
                awaitStop()
                machine.close()
            }
        } finally {
            wire.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }
}
