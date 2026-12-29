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

class EmergencyStopSessionTest {
    private class Fixture(initialButton: Boolean? = false, freshButton: Boolean? = false,
        val freshSerial: Long = 123, freshMode: Int? = null, val freshEmergency: Boolean = false, accessories: Boolean = false, val lightResult: Int = 0) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val saved = SimulatedRecoveryRecord(StartJob("a".repeat(32), "interrupted.gcode", 0), 12, accessoriesPresent = accessories)
        var persisted: SimulatedRecoveryRecord? = saved
        val peer = SimulatedJobController(emergencyButtonPressed = initialButton, recovery = saved,
            subscriptionScope = reportScope, onRecoveryCleared = { persisted = null })
        val fresh = SimulatedJobController(emergencyButtonPressed = freshButton, recovery = persisted,
            subscriptionScope = reportScope, onRecoveryCleared = { persisted = null }).also { it.simulateControllerState(freshMode) }
        val requests = CopyOnWriteArrayList<SacpFrame>()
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
        var opens = 0
        private fun transport(controller: SimulatedJobController, log: MutableList<SacpFrame>) = InterceptingTransport(
            peer = controller,
            onOutgoing = { frame ->
                log.add(frame)
                if (controller === peer && raiseDuringQuery && session.state.value.busy &&
                    frame.attribute == 0 && frame.commandSet == 1 && frame.commandId == 0x3b) {
                    raiseDuringQuery = false
                    faultQueryInFlight = true
                    val fault = MachineFault(0, 517, 1)
                    peer.reportFault(FaultNotification.Raised(fault, listOf(0)))
                    peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                }
                if (controller === fresh && freshEmergency &&
                    frame.attribute == 0 && frame.commandSet == 1 && frame.commandId == 0x21) {
                    val fault = MachineFault(0, 517, 1)
                    fresh.reportFault(FaultNotification.Raised(fault, listOf(0)))
                    fresh.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                }
                frame
            },
            onIncoming = { frame ->
                if (frame.attribute == 1 && frame.commandSet == 1 && frame.commandId == 0x3b) {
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
                val notice = frame.attribute == 0 && frame.commandSet == 1 && frame.commandId == 4
                val ack = frame.attribute == 1 && frame.commandSet == 1 && frame.commandId == 3
                if (notice) restartNotice.complete(Unit)
                val out = if (notice && suppressNotice || ack && suppressAck) {
                    emptyList()
                } else {
                    val changed = if (controller === fresh && frame.attribute == 1 && frame.commandSet == 1 && frame.commandId == 0x21)
                        frame.copy(payload = frame.payload.copyOf().also { data ->
                            repeat(4) { data[3 + it] = (freshSerial shr (it * 8)).toByte() }
                        })
                    else if (controller === fresh && frame.attribute == 1 && frame.commandSet == 0x15 && frame.commandId == 2)
                        frame.copy(payload = byteArrayOf(lightResult.toByte()))
                    else if (invalidButtonReply && frame.attribute == 1 && frame.commandSet == 1 && frame.commandId == 0x3b)
                        frame.copy(payload = byteArrayOf(0, 2)) else frame
                    listOf(changed)
                }
                if (notice && loseOnNotice) controller.finishRestart()
                out
            },
        )
        val session: EmergencyStopSession = EmergencyStopSession(scope, transportFactory = {
            when (opens++) {
                0 -> transport(peer, requests)
                1 -> transport(fresh, freshRequests)
                else -> error("No automatic reconnect fixture")
            }
        })
        fun restartRequests() = requests.count { it.attribute == 0 && it.commandSet == 1 && it.commandId == 3 }
        suspend fun close() {
            releaseButtonReply.countDown()
            try { session.close() } finally {
                peer.close(); fresh.close()
                scope.coroutineContext[Job]!!.cancelAndJoin()
            }
        }
    }

    @Test fun pendingBackgroundObservationKeepsGuidanceStableWithoutAuthorizingAnAction() = runBlocking {
        val f = Fixture()
        try { withTimeout(10000) {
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
        } } finally { f.close() }
    }

    @Test fun pressedInputPreventsRestartAndFreshReleasePermitsExplicitRestartOutsideMode11() = runBlocking {
        val f = Fixture(initialButton = true)
        try { withTimeout(15000) {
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
            assertEquals(1, f.opens)
            rejects { f.session.restart() }
            f.session.reconnectAndVerify()
            assertEquals(EmergencyStopPhase.COMPLETE, f.session.state.value.phase)
            assertEquals(false, f.session.state.value.pressed)
            assertEquals(2, f.opens)
            assertEquals(1, f.restartRequests())
        } } finally { f.close() }
    }

    @Test fun rapidEmergencyRaiseAndClearInvalidatesReleaseAuthorizationUntilAnotherFreshQuery() = runBlocking {
        val f = Fixture()
        try { withTimeout(15000) {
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
        } } finally { f.close() }
    }

    @Test fun missingAckOrAnnouncementAndConnectionLossNeverPermitRestartReplay() = runBlocking {
        for (missingAck in listOf(false, true)) {
            val f = Fixture()
            try { withTimeout(15000) {
                f.session.connect()
                f.suppressAck = missingAck
                f.suppressNotice = !missingAck
                f.loseOnNotice = true
                rejects { f.session.restart() }
                assertEquals(EmergencyStopPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
                assertTrue(f.peer.replacementState().transportClosed)
                assertEquals(1, f.opens)
                rejects { f.session.restart() }
                assertEquals(1, f.restartRequests())
                f.session.reconnectAndVerify()
                assertEquals(EmergencyStopPhase.COMPLETE, f.session.state.value.phase)
            } } finally { f.close() }
        }
    }

    @Test fun pendingRestartCloseJoinsTheReaderAndLeavesAnUnverifiedRestart() = runBlocking {
        val f = Fixture()
        try { withTimeout(15000) {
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
            assertEquals(1, f.opens)
            assertTrue(f.peer.replacementState().transportClosed)
        } } finally { f.close() }
    }

    @Test fun explicitReconnectRequiresSameControllerReleasedButtonEmergencyModuleAndIdle() = runBlocking {
        val variants = listOf(Fixture(freshSerial = 456, accessories = true), Fixture(freshButton = true, accessories = true),
            Fixture(freshButton = null, accessories = true), Fixture(freshMode = 11, accessories = true),
            Fixture(freshEmergency = true, accessories = true))
        for (f in variants) {
            try { withTimeout(15000) {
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
                assertEquals(2, f.opens)
                assertEquals(1, f.restartRequests())
                assertFalse(f.freshRequests.any { it.attribute == 0 && (it.commandSet == 0x15 || it.commandSet == 1 && it.commandId == 3) })
            } } finally { f.close() }
        }
    }

    @Test fun restartRestoresEnclosureLightingAndDoesNotHideRejectedRestoration() = runBlocking {
        for (result in listOf(0, 13)) {
            val f = Fixture(accessories = true, lightResult = result)
            try { withTimeout(15000) {
                f.session.connect()
                assertFalse(f.requests.any { it.commandSet == 0x15 && it.commandId == 2 })
                f.session.restart()
                if (result == 0) {
                    f.session.reconnectAndVerify()
                    assertEquals(EmergencyStopPhase.COMPLETE, f.session.state.value.phase)
                    assertTrue(f.freshRequests.any { it.attribute == 0 && it.commandSet == 0x15 && it.commandId == 1 })
                } else {
                    rejects { f.session.reconnectAndVerify() }
                    assertEquals(EmergencyStopPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
                    assertNotNull(f.session.state.value.error)
                }
                val writes = f.freshRequests.filter { it.attribute == 0 && it.commandSet == 0x15 && it.commandId == 2 }
                assertEquals(1, writes.size)
                assertArrayEquals(byteArrayOf(9, 100), writes.single().payload)
                assertEquals(f.saved, f.persisted)
                assertEquals(1, f.restartRequests())
            } } finally { f.close() }
        }
    }

    @Test fun malformedButtonObservationCanBeRefreshedWithoutRestartAndWorkflowPreservesNativeRecovery() = runBlocking {
        val f = Fixture()
        try { withTimeout(15000) {
            f.session.connect()
            f.invalidButtonReply = true
            rejects { f.session.restart() }
            assertEquals(0, f.restartRequests())
            f.invalidButtonReply = false
            f.session.refresh()
            f.session.restart()
            f.session.reconnectAndVerify()
            f.session.close()
            assertEquals(f.saved, f.persisted)
            val allowed = setOf(1 to 0, 1 to 1, 1 to 3, 1 to 7, 4 to 2, 1 to 0x20, 1 to 0x21, 1 to 0x3b)
            assertTrue((f.requests + f.freshRequests).filter { it.attribute == 0 }.all { (it.commandSet to it.commandId) in allowed })
            assertEquals(1, f.restartRequests())
        } } finally { f.close() }
    }
}
