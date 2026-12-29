package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.EmergencyStopPhase
import dev.snapmaker.reloaded.control.EmergencyStopSession
import dev.snapmaker.reloaded.job.StartJob
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class EmergencyStopSessionTest {
    private class Fixture(
        initialButton: Boolean? = false,
        freshButton: Boolean? = false,
        val freshSerial: Long = 123,
        freshMode: Int? = null,
        val freshEmergency: Boolean = false,
        accessories: Boolean = false,
        val lightResult: Int = 0,
        val saved: SimulatedRecoveryRecord = SimulatedRecoveryRecord(
            StartJob("a".repeat(32), "interrupted.gcode", 0), 12, accessoriesPresent = accessories,
        ),
        val persisted: AtomicReference<SimulatedRecoveryRecord?> = AtomicReference(saved),
    ) : BaseSessionFixture(
        emergencyButtonPressed = initialButton,
        recovery = saved,
        onRecoveryCleared = { persisted.set(null) },
    ) {
        val fresh = SimulatedJobController(
            emergencyButtonPressed = freshButton, recovery = persisted.get(),
            subscriptionScope = reportScope, onRecoveryCleared = { persisted.set(null) },
        ).also { it.simulateControllerState(freshMode) }
        val freshRequests = CopyOnWriteArrayList<SacpFrame>()
        val restartNotice = CompletableDeferred<Unit>()
        @Volatile var suppressNotice = false
        @Volatile var suppressAck = false
        @Volatile var loseOnNotice = false
        @Volatile var raiseDuringQuery = false
        @Volatile private var faultQueryInFlight = false
        @Volatile var invalidButtonReply = false
        @Volatile var holdNextButtonReply = false
        val buttonReplyHeld = CompletableDeferred<Unit>()
        val releaseButtonReply = CountDownLatch(1)
        val opens = AtomicInteger(0)

        private fun transport(controller: SimulatedJobController, log: MutableList<SacpFrame>) = intercept(
            target = controller,
            log = log,
            onOutgoing = { frame ->
                if (controller === peer && raiseDuringQuery && session.state.value.busy &&
                    frame.attribute == 0 && frame.isCommand(1, 0x3b)) {
                    raiseDuringQuery = false
                    faultQueryInFlight = true
                    peer.pulseFault(MachineFault(0, 517, 1), listOf(0))
                }
                if (controller === fresh && freshEmergency && frame.attribute == 0 && frame.isCommand(1, 0x21)) {
                    fresh.pulseFault(MachineFault(0, 517, 1), listOf(0))
                }
                frame
            },
            onIncoming = { frame ->
                if (frame.attribute == 1 && frame.isCommand(1, 0x3b)) {
                    if (faultQueryInFlight) {
                        // Deliver the invalidated reply, then hold the next fresh observation until asserted.
                        faultQueryInFlight = false
                        holdNextButtonReply = true
                    } else if (holdNextButtonReply) {
                        holdNextButtonReply = false
                        buttonReplyHeld.complete(Unit)
                        check(releaseButtonReply.await(5, TimeUnit.SECONDS))
                    }
                }
                val notice = frame.attribute == 0 && frame.isCommand(1, 4)
                val ack = frame.attribute == 1 && frame.isCommand(1, 3)
                if (notice) restartNotice.complete(Unit)
                val out = if (notice && suppressNotice || ack && suppressAck) emptyList() else {
                    val changed = when {
                        controller === fresh && frame.attribute == 1 && frame.isCommand(1, 0x21) ->
                            frame.withMachineSerial(freshSerial)
                        controller === fresh && frame.attribute == 1 && frame.isCommand(0x15, 2) ->
                            frame.withResult(lightResult)
                        invalidButtonReply && frame.attribute == 1 && frame.isCommand(1, 0x3b) ->
                            frame.copy(payload = byteArrayOf(0, 2))
                        else -> frame
                    }
                    listOf(changed)
                }
                if (notice && loseOnNotice) controller.finishRestart()
                out
            },
        )
        val session: EmergencyStopSession = EmergencyStopSession(scope, transportFactory = {
            when (opens.getAndIncrement()) {
                0 -> transport(peer, requests)
                1 -> transport(fresh, freshRequests)
                else -> error("No automatic reconnect fixture")
            }
        })
        fun restartRequests() = count(1, 3)
        override suspend fun closeResources() {
            releaseButtonReply.countDown()
            try { session.close() } finally { fresh.close() }
        }
    }

    @Test fun pendingBackgroundObservationKeepsGuidanceStableWithoutAuthorizingAnAction() = runBlocking {
        withFixture(Fixture(), timeoutMs = 10000) { f ->
            f.session.connect()
            f.holdNextButtonReply = true
            f.peer.reportControllerState()
            f.buttonReplyHeld.await()
            assertEquals(false, f.session.state.value.pressed)
            assertFalse(f.session.state.value.busy)
            assertEquals(0, f.restartRequests())
            f.releaseButtonReply.countDown()
            f.session.refresh()
            assertEquals(false, f.session.state.value.pressed)
            assertEquals(0, f.restartRequests())
        }
    }

    @Test fun pressedInputPreventsRestartAndFreshReleasePermitsExplicitRestartOutsideMode11() = runBlocking {
        withFixture(Fixture(initialButton = true)) { f ->
            f.peer.simulateControllerState(11)
            f.session.connect()
            assertEquals(true, f.session.state.value.pressed)
            rejects { f.session.restart() }
            assertEquals(0, f.restartRequests())
            assertEquals(EmergencyStopPhase.OBSERVING, f.session.state.value.phase)
            assertTrue(f.session.state.value.connected)
            f.peer.simulateEmergencyButton(false)
            f.peer.simulateControllerState(0)
            f.session.state.first { it.pressed == false && it.controller?.mode == ControllerMode.IDLE }
            assertEquals(false, f.session.state.value.pressed)
            assertEquals(ControllerMode.IDLE, f.session.state.value.controller!!.mode)
            assertEquals(0, f.restartRequests())
            f.session.restart()
            assertEquals(EmergencyStopPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
            assertFalse(f.session.state.value.connected)
            assertNull(f.session.state.value.pressed)
            assertTrue(f.peer.replacementState().transportClosed)
            assertEquals(1, f.opens.get())
            rejects { f.session.restart() }
            f.session.reconnectAndVerify()
            assertEquals(EmergencyStopPhase.COMPLETE, f.session.state.value.phase)
            assertEquals(false, f.session.state.value.pressed)
            assertEquals(2, f.opens.get())
            assertEquals(1, f.restartRequests())
        }
    }

    @Test fun rapidEmergencyRaiseAndClearInvalidatesReleaseAuthorizationUntilAnotherFreshQuery() = runBlocking {
        withFixture(Fixture()) { f ->
            f.session.connect()
            f.raiseDuringQuery = true
            rejects { f.session.restart() }
            f.peer.reportControllerState()
            f.buttonReplyHeld.await()
            assertEquals(0, f.restartRequests())
            assertNull(f.session.state.value.pressed)
            assertEquals(EmergencyStopPhase.OBSERVING, f.session.state.value.phase)
            f.releaseButtonReply.countDown()
            f.session.refresh()
            assertEquals(false, f.session.state.value.pressed)
            assertEquals(0, f.restartRequests())
            f.session.restart()
            assertEquals(1, f.restartRequests())
        }
    }

    @Test fun missingAckOrAnnouncementAndConnectionLossNeverPermitRestartReplay() = runBlocking {
        for (missingAck in listOf(false, true)) {
            withFixture(Fixture()) { f ->
                f.session.connect()
                f.suppressAck = missingAck
                f.suppressNotice = !missingAck
                f.loseOnNotice = true
                rejects { f.session.restart() }
                assertEquals(EmergencyStopPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
                assertTrue(f.peer.replacementState().transportClosed)
                assertEquals(1, f.opens.get())
                rejects { f.session.restart() }
                assertEquals(1, f.restartRequests())
                f.session.reconnectAndVerify()
                assertEquals(EmergencyStopPhase.COMPLETE, f.session.state.value.phase)
            }
        }
    }

    @Test fun pendingRestartCloseJoinsTheReaderAndLeavesAnUnverifiedRestart() = runBlocking {
        withFixture(Fixture()) { f ->
            f.session.connect()
            f.suppressNotice = true
            val restarting = launch { f.session.restart() }
            f.restartNotice.await()
            assertEquals(EmergencyStopPhase.RESTARTING, f.session.state.value.phase)
            assertTrue(f.session.state.value.busy)
            f.session.close()
            restarting.join()
            assertTrue(restarting.isCancelled)
            assertFalse(f.session.state.value.connected)
            assertEquals(EmergencyStopPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
            assertEquals(1, f.restartRequests())
            assertEquals(1, f.opens.get())
            assertTrue(f.peer.replacementState().transportClosed)
        }
    }

    @Test fun explicitReconnectRequiresSameControllerReleasedButtonEmergencyModuleAndIdle() = runBlocking {
        val variants = listOf(
            { Fixture(freshSerial = 456, accessories = true) },
            { Fixture(freshButton = true, accessories = true) },
            { Fixture(freshButton = null, accessories = true) },
            { Fixture(freshMode = 11, accessories = true) },
            { Fixture(freshEmergency = true, accessories = true) },
        )
        for (create in variants) {
            withFixture(create()) { f ->
                f.session.connect()
                f.session.restart()
                rejects { f.session.reconnectAndVerify() }
                assertTrue(f.session.state.value.phase in setOf(EmergencyStopPhase.RECONNECT_REQUIRED, EmergencyStopPhase.UNKNOWN))
                if (f.freshEmergency) {
                    assertEquals(EmergencyStopPhase.UNKNOWN, f.session.state.value.phase)
                    rejects { f.session.reconnectAndVerify() }
                }
                assertFalse(f.session.state.value.connected)
                assertNull(f.session.state.value.pressed)
                assertEquals(2, f.opens.get())
                assertEquals(1, f.restartRequests())
                assertFalse(f.freshRequests.any { it.commandSet == 0x15 || it.isCommand(1, 3) })
            }
        }
    }

    @Test fun restartRestoresEnclosureLightingAndDoesNotHideRejectedRestoration() = runBlocking {
        for (result in listOf(0, 13)) {
            withFixture(Fixture(accessories = true, lightResult = result)) { f ->
                f.session.connect()
                assertEquals(0, f.count(0x15, 2))
                f.session.restart()
                if (result == 0) {
                    f.session.reconnectAndVerify()
                    assertEquals(EmergencyStopPhase.COMPLETE, f.session.state.value.phase)
                    assertTrue(f.freshRequests.any { it.isCommand(0x15, 1) })
                } else {
                    rejects { f.session.reconnectAndVerify() }
                    assertEquals(EmergencyStopPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
                    assertNotNull(f.session.state.value.error)
                }
                val writes = f.freshRequests.filter { it.isCommand(0x15, 2) }
                assertEquals(1, writes.size)
                assertArrayEquals(byteArrayOf(9, 100), writes.single().payload)
                assertEquals(f.saved, f.persisted.get())
                assertEquals(1, f.restartRequests())
            }
        }
    }

    @Test fun malformedButtonObservationCanBeRefreshedWithoutRestartAndWorkflowPreservesNativeRecovery() = runBlocking {
        withFixture(Fixture()) { f ->
            f.session.connect()
            f.invalidButtonReply = true
            rejects { f.session.restart() }
            assertEquals(0, f.restartRequests())
            f.invalidButtonReply = false
            f.session.refresh()
            f.session.restart()
            f.session.reconnectAndVerify()
            f.session.close()
            assertEquals(f.saved, f.persisted.get())
            val allowed = setOf(1 to 0, 1 to 1, 1 to 3, 1 to 7, 4 to 2, 1 to 0x20, 1 to 0x21, 1 to 0x3b)
            assertTrue((f.requests + f.freshRequests).all { (it.commandSet to it.commandId) in allowed })
            assertEquals(1, f.restartRequests())
        }
    }
}
