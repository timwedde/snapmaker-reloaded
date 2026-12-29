package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ModuleReplacementSessionTest {
    private class Fixture(
        head: Int = 13,
        newHead: Int = 13,
        changeSerial: Boolean = false,
        wrongController: Boolean = false,
        rotary: Boolean = false,
    ) : BaseSessionFixture(
        scenario = if (head == 0 || head == 13) JobScenario.FDM_WITH_ACCESSORIES else JobScenario.NORMAL,
        toolheadId = head,
        coldBootAmbientCelsius = 24.0,
    ) {
        private fun replyPeer(target: ByteTransport, edit: (SacpFrame) -> Unit) = intercept(
            target = target,
            log = null,
            onIncoming = { frame -> if (frame.attribute == 1) edit(frame); listOf(frame) },
        )
        val fresh = SimulatedJobController(toolheadId = newHead, rotary = rotary, subscriptionScope = reportScope, coldBootAmbientCelsius = 23.0)
        @Volatile var reportOutput = false
        private val initial = replyPeer(peer) { frame ->
            if (reportOutput && frame.commandId == 1) when (frame.commandSet) {
                0x11 -> frame.payload[4] = 1 // CNC run state
                0x12 -> frame.payload[19] = 1 // Laser target power, current still zero
            }
        }
        private val replacement = if (changeSerial) replyPeer(fresh) { frame ->
            if (frame.commandSet == 1) {
                if (frame.commandId == 0x21 && wrongController) frame.payload[3] = 45
                if (frame.commandId == 0x20) frame.payload[7] = 42
            }
        } else fresh
        val opens = AtomicInteger(0)
        @Volatile var retained = false
        val session = ModuleReplacementSession(scope, {
            ControllerLease.owned(scope, { if (opens.incrementAndGet() == 1) initial else replacement })
        }, { retained = it })

        override suspend fun closeResources() { try { session.close() } finally { fresh.close() } }
    }

    @Test fun replacementVerifiesOfflineAndRetainsUntilFreshInventory() = runBlocking {
        for (keep in listOf(true, false)) {
            val f = Fixture(head = if (keep) 0 else 13)
            withFixture(f) {
                with(f.session) {
                    connect()!!.join()
                    assertNull(state.value.error)
                    assertNull(enter(keep))
                    confirmUnloaded()!!.join()
                    moveToPosition()!!.join()
                    assertNull(state.value.error)
                    enter(keep)!!.join()
                    assertEquals(state.value.error, ModuleReplacementPhase.REPLACE, state.value.phase)
                    assertEquals(if (keep) 0x17 else 0x1f, f.peer.replacementState().removedPowerDomains)
                    assertNull(enter(!keep))
                    assertFalse(state.value.canLeave)
                    confirmRestart()!!.join()
                    assertTrue(f.peer.replacementState().restartReceiptSeen)
                    assertTrue(f.peer.replacementState().transportClosed)
                    assertEquals(1, f.opens.get())
                    assertTrue(f.retained)
                    assertEquals(ModuleReplacementPhase.RECONNECT_REQUIRED, state.value.phase)
                    assertNull(confirmRestart())
                    reconnectAndVerify()!!.join()
                    assertEquals(state.value.error, ModuleReplacementPhase.REVIEW, state.value.phase)
                    assertEquals(2, f.opens.get())
                    assertEquals(if (keep) 13 else null, state.value.newHead?.deviceId)
                    assertEquals(if (keep) listOf(0, 16, 7) else listOf(16, 7), state.value.removed.map { it.deviceId })
                    confirmInventory()!!.join()
                    assertEquals(ModuleReplacementPhase.COMPLETE, state.value.phase)
                }
            }
            assertFalse(f.retained)
        }
    }

    @Test fun sameModelNewSerialNeedsSetupButDifferentControllerCannotComplete() = runBlocking {
        for (different in listOf(true, false)) {
            withFixture(Fixture(changeSerial = true, wrongController = different)) { f ->
                with(f.session) {
                    connect()!!.join()
                    confirmUnloaded()!!.join()
                    enter(false)!!.join()
                    confirmRestart()!!.join()
                    reconnectAndVerify()!!.join()
                    if (different) {
                        assertNotNull(state.value.error)
                        assertTrue(state.value.after.isEmpty())
                        assertEquals(ModuleReplacementPhase.RECONNECT_REQUIRED, state.value.phase)
                        assertNull(confirmInventory())
                    } else {
                        assertEquals(42L, state.value.newHead?.serialNumber)
                        assertEquals(7L, state.value.removed.single { it.deviceId == 13 }.serialNumber)
                    }
                }
            }
        }
    }

    @Test fun machiningReplacementSkipsUnloadAndRoutesRotaryChangesThroughSetup() = runBlocking {
        for ((old, next) in listOf(15 to 14, 14 to 13, 13 to 23, 1 to 1, 20 to 20)) {
            withFixture(Fixture(head = old, newHead = next, rotary = old == next)) { f ->
                with(f.session) {
                    connect()!!.join()
                    if (old == 13) confirmUnloaded()!!.join() else assertNull(confirmUnloaded())
                    assertEquals(state.value.error, ModuleReplacementPhase.READY, state.value.phase)
                    enter(true)!!.join()
                    assertEquals(state.value.error, ModuleReplacementPhase.REPLACE, state.value.phase)
                    confirmRestart()!!.join()
                    assertFalse(state.value.canLeave)
                    reconnectAndVerify()!!.join()
                    assertEquals(state.value.error, ModuleReplacementPhase.REVIEW, state.value.phase)
                    confirmInventory()!!.join()
                    assertEquals(state.value.error, ModuleReplacementPhase.COMPLETE, state.value.phase)
                    if (old == next) assertNull(state.value.newHead)
                    assertEquals(next.takeUnless { it == 13 }, state.value.guideHead?.deviceId)
                }
            }
        }
    }

    @Test fun machiningOutputAfterConnectBlocksParkingAndPowerCut() = runBlocking {
        for (head in listOf(15, 20)) {
            withFixture(Fixture(head = head)) { f ->
                with(f.session) {
                    connect()!!.join()
                    assertEquals(state.value.error, ModuleReplacementPhase.READY, state.value.phase)
                    f.reportOutput = true
                    moveToPosition()!!.join()
                    assertNotNull(state.value.error)
                    enter(false)!!.join()
                    assertNotNull(state.value.error)
                    assertEquals(ModuleReplacementPhase.READY, state.value.phase)
                    assertEquals(0, f.peer.replacementState().removedPowerDomains)
                }
            }
        }
    }

    @Test fun hotBedNozzleQueuedMotionAndControllerRestrictionsPreventPowerCut() = runBlocking {
        withFixture(Fixture()) { f ->
            with(f.session) {
                connect()!!.join()
                confirmUnloaded()!!.join()
                suspend fun rejectEntry() {
                    enter(true)!!.join()
                    assertNotNull(state.value.error)
                    assertEquals(0, f.peer.replacementState().removedPowerDomains)
                }
                f.peer.simulateBedTemperature(1, 46.0)
                rejectEntry()
                f.peer.simulateBedTemperature(1, 25.0)
                f.peer.simulateNozzleTemperature(0, 60.0)
                rejectEntry()
                f.peer.simulateNozzleTemperature(0, 25.0)
                f.peer.simulateControllerState(0, motionQueued = true)
                rejectEntry()
                f.peer.simulateControllerState(null)
                f.peer.reportFault(FaultNotification.Raised(MachineFault(0, 13, 1), listOf(1)))
                rejectEntry()
            }
        }
    }
}
