package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.IdleFilamentControls
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.touchscreen.jobs.DryerOwner
import dev.snapmaker.reloaded.touchscreen.jobs.DryerSimulation
import dev.snapmaker.reloaded.touchscreen.jobs.MaintenanceOwner
import dev.snapmaker.reloaded.touchscreen.jobs.MaintenanceSimulation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WorkflowSessionOwnerTest {
    private inline fun withOwnerDispatcher(crossinline block: suspend (CoroutineScope, CoroutineDispatcher) -> Unit) = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                block(scope, dispatcher)
            } finally {
                scope.coroutineContext[Job]!!.cancelAndJoin()
            }
        }
    }

    private fun trackedTransport(delegate: ByteTransport, onClose: () -> Unit): ByteTransport {
        val closed = AtomicBoolean()
        return object : ByteTransport by delegate {
            override fun close() {
                if (closed.compareAndSet(false, true)) onClose()
                delegate.close()
            }
        }
    }

    @Test fun dryerExplicitFeedbackCloseAndCancellationReleaseTransportAndResetFixture() {
        val foreground = CopyOnWriteArrayList<Boolean>()
        var simulation: DryerSimulation? = null
        var owner: DryerOwner? = null
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        withOwnerDispatcher { scope, dispatcher ->
            val sim = DryerSimulation(scope.reportScope()).also { simulation = it }
            val current = DryerOwner(scope, {
                ControllerLease.owned(scope, { opens.incrementAndGet(); trackedTransport(sim.createTransport()) { closes.incrementAndGet() } })
            }, { foreground += it }).also { owner = it }
            suspend fun settled() { withTimeout(5000) { current.state.first { !it.busy } } }
            assertEquals(0, opens.get())
            assertNull(sim.fixtureState.value)
            withContext(dispatcher) { current.connect() }; settled()
            withTimeout(5000) { current.state.first { it.canStart } }
            withContext(dispatcher) { current.setHeating(true) }; settled()
            withTimeout(5000) { current.state.first { it.requestedHeating == true } }
            assertEquals(0, current.state.value.dryer!!.readings.heating)
            withContext(dispatcher) { sim.simulateRequestedHeating(current) }; settled()
            withTimeout(5000) { current.state.first { it.dryer?.readings?.heating == 1 } }
            assertNull(current.state.value.requestedHeating)
            assertEquals(1, current.state.value.dryer!!.readings.heating)
            withContext(dispatcher) { sim.simulateNoRemainingTime(current) }; settled()
            assertEquals(1, current.state.value.dryer!!.readings.heating)
            withContext(dispatcher) { current.close() }; settled()
            assertFalse(current.hasSession.value)
            assertNull(sim.fixtureState.value)
            assertEquals(1, closes.get())
            withContext(dispatcher) { current.connect() }; settled()
            withTimeout(5000) { current.state.first { it.connected && it.dryer != null } }
            assertEquals(0, current.state.value.dryer!!.readings.heating)
            assertEquals(1800L, current.state.value.dryer!!.readings.remainingSeconds)
            assertEquals(2, opens.get())
        }
        assertFalse(owner!!.hasSession.value)
        assertNull(simulation!!.fixtureState.value)
        assertEquals(2, closes.get())
        assertEquals(listOf(true, false, true, false), foreground)
    }

    @Test fun maintenanceExplicitFixtureAndCloseAllowNewUnhomedSession() {
        val foreground = CopyOnWriteArrayList<Boolean>()
        var owner: MaintenanceOwner? = null
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        withOwnerDispatcher { scope, dispatcher ->
            val simulation = MaintenanceSimulation(scope.reportScope())
            val current = MaintenanceOwner(scope, {
                ControllerLease.owned(scope, { opens.incrementAndGet(); trackedTransport(simulation.createTransport()) { closes.incrementAndGet() } })
            }, { foreground += it }).also { owner = it }
            suspend fun settled() { withTimeout(5000) { current.state.first { !it.busy } } }
            assertFalse(current.hasSession.value)
            assertEquals(0, opens.get())
            withContext(dispatcher) {
                simulation.configureConnection(false)
                current.connect()
                current.observeSettings(offsets = true)
            }; settled()
            assertNotNull(current.state.value.offsets)
            assertTrue(current.state.value.connected)
            assertFalse(current.state.value.coordinates!!.homed)
            withContext(dispatcher) { current.home() }; settled()
            withContext(dispatcher) { current.selectNozzle(Extruder.RIGHT) }; settled()
            assertEquals(1, current.state.value.fdm!!.extruders.single { it.activeStatus == 1 }.index)
            withContext(dispatcher) { current.setTemperature(Extruder.RIGHT, 215) }; settled()
            assertFalse(IdleFilamentControls.canExtrude(current.state.value.fdm!!, Extruder.RIGHT))
            withContext(dispatcher) { simulation.simulateTargetTemperature(current) }; settled()
            assertTrue(IdleFilamentControls.canExtrude(current.state.value.fdm!!, Extruder.RIGHT))
            withContext(dispatcher) { current.load(Extruder.RIGHT) }; settled()
            assertNull(current.state.value.error)
            val exits = CopyOnWriteArrayList<Boolean>()
            withContext(dispatcher) {
                current.exitControl { exits += current.hasSession.value }
                current.exitControl { exits += current.hasSession.value }
                current.setTemperature(Extruder.LEFT, 220)
            }
            settled()
            withContext(dispatcher) { assertEquals(listOf(false), exits) }
            assertFalse(current.hasSession.value)
            assertFalse(current.state.value.connected)
            assertEquals(1, closes.get())
            withContext(dispatcher) { simulation.configureConnection(true); current.connect() }; settled()
            assertFalse(current.state.value.coordinates!!.homed)
            assertNotNull(current.state.value.accessories!!.enclosure)
            assertNotNull(current.state.value.accessories!!.purifier)
            withContext(dispatcher) { current.setPurifierStopDelay(300) }; settled()
            assertNull(current.state.value.error)
            assertEquals(300, current.state.value.accessories!!.purifierStopDelaySeconds)
            assertEquals(2, opens.get())
            assertEquals(listOf(true, false, true), foreground)
        }
        assertFalse(owner!!.hasSession.value)
        assertEquals(listOf(true, false, true, false), foreground)
        assertEquals(2, closes.get())
    }

    @Test fun rejectedLeaseNeverOpensTransportOrReleasesAnotherOwner() {
        val calls = CopyOnWriteArrayList<Boolean>()
        val opens = AtomicInteger(0)
        withOwnerDispatcher { scope, dispatcher ->
            val owner = DryerOwner(scope, { ControllerLease.owned(scope, { opens.incrementAndGet(); error("Transport must not open") }) }, { active ->
                calls += active
                check(!active) { "Print session owns the controller" }
            })
            withContext(dispatcher) { owner.connect() }
            withTimeout(5000) { owner.state.first { !it.busy } }
            assertFalse(owner.hasSession.value)
            assertEquals("Print session owns the controller", owner.state.value.error)
            withContext(dispatcher) { owner.close() }
            withTimeout(5000) { owner.state.first { !it.busy } }
        }
        assertEquals(listOf(true), calls)
        assertEquals(0, opens.get())
    }

    @Test fun failedTransportOpenReleasesLeaseAndAllowsExplicitRetry() {
        val calls = CopyOnWriteArrayList<Boolean>()
        withOwnerDispatcher { scope, dispatcher ->
            val simulation = DryerSimulation(scope.reportScope())
            val attempts = AtomicInteger(0)
            val owner = DryerOwner(scope, {
                ControllerLease.owned(scope, {
                    if (attempts.incrementAndGet() == 1) error("Transport open failed")
                    simulation.createTransport()
                })
            }, { calls += it })
            withContext(dispatcher) { owner.connect() }
            withTimeout(5000) { owner.state.first { !it.busy } }
            assertFalse(owner.hasSession.value)
            assertEquals("Transport open failed", owner.state.value.error)
            assertEquals(listOf(true, false), calls)
            withContext(dispatcher) { owner.connect() }
            withTimeout(5000) { owner.state.first { !it.busy } }
            assertTrue(owner.state.value.connected)
            assertNull(owner.state.value.error)
        }
        assertEquals(listOf(true, false, true, false), calls)
    }
}
