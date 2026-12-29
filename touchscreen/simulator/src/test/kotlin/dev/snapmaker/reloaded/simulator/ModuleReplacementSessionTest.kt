package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ModuleReplacementSessionTest {
    private class Fixture(head: Int = 13, newHead: Int = 13, changeSerial: Boolean = false, wrongController: Boolean = false, rotary: Boolean = false) {
        private fun replyPeer(peer: ByteTransport, edit: (SacpFrame) -> Unit) = InterceptingTransport(peer,
            onIncoming = { frame -> if (frame.attribute == 1) edit(frame); listOf(frame) })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = SimulationReportClock(scope)
        val old = SimulatedJobController(if (head in setOf(0, 13)) JobScenario.FDM_WITH_ACCESSORIES else JobScenario.NORMAL,
            toolheadId = head,
            subscriptionScope = clock.scope, coldBootAmbientCelsius = 24.0)
        val fresh = SimulatedJobController(toolheadId = newHead, rotary = rotary, subscriptionScope = clock.scope, coldBootAmbientCelsius = 23.0)
        @Volatile var reportOutput = false
        private val initial = replyPeer(old) { frame ->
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
        var opens = 0
        var retained = false
        val session = ModuleReplacementSession(scope, {
            ControllerLease.owned(scope, { if (++opens == 1) initial else replacement })
        }, { retained = it })

        suspend fun close() {
            session.close()
            old.close()
            fresh.close()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun replacementVerifiesOfflineAndRetainsUntilFreshInventory() = runBlocking {
        for (keep in listOf(true, false)) {
            val f = Fixture(head = if (keep) 0 else 13)
            try {
                withTimeout(15000) {
                    with(f.session) {
                        connect()!!.join()
                        assertNull(state.value.error)
                        assertNull(enter(keep))
                        confirmUnloaded()!!.join()
                        moveToPosition()!!.join()
                        assertNull(state.value.error)
                        enter(keep)!!.join()
                        assertEquals(state.value.error, ModuleReplacementPhase.REPLACE, state.value.phase)
                        assertEquals(if (keep) 0x17 else 0x1f, f.old.replacementState().removedPowerDomains)
                        assertNull(enter(!keep))
                        assertFalse(state.value.canLeave)
                        confirmRestart()!!.join()
                        assertTrue(f.old.replacementState().restartReceiptSeen)
                        assertTrue(f.old.replacementState().transportClosed)
                        assertEquals(1, f.opens)
                        assertTrue(f.retained)
                        assertEquals(ModuleReplacementPhase.RECONNECT_REQUIRED, state.value.phase)
                        assertNull(confirmRestart())
                        reconnectAndVerify()!!.join()
                        assertEquals(state.value.error, ModuleReplacementPhase.REVIEW, state.value.phase)
                        assertEquals(2, f.opens)
                        assertEquals(if (keep) 13 else null, state.value.newHead?.deviceId)
                        assertEquals(if (keep) listOf(0, 16, 7) else listOf(16, 7), state.value.removed.map { it.deviceId })
                        confirmInventory()!!.join()
                        assertEquals(ModuleReplacementPhase.COMPLETE, state.value.phase)
                    }
                }
            } finally { f.close() }
            assertFalse(f.retained)
        }
    }

    @Test fun sameModelNewSerialNeedsSetupButDifferentControllerCannotComplete() = runBlocking {
        for (different in listOf(true, false)) {
            val f = Fixture(changeSerial = true, wrongController = different)
            try {
                withTimeout(15000) {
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
            } finally { f.close() }
        }
    }

    @Test fun machiningReplacementSkipsUnloadAndRoutesRotaryChangesThroughSetup() = runBlocking {
        for ((old, next) in listOf(15 to 14, 14 to 13, 13 to 23, 1 to 1, 20 to 20)) {
            val f = Fixture(head = old, newHead = next, rotary = old == next)
            try {
                withTimeout(15000) {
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
                        assertEquals(next, state.value.guideHead?.deviceId)
                    }
                }
            } finally { f.close() }
        }
    }

    @Test fun machiningOutputAfterConnectBlocksParkingAndPowerCut() = runBlocking {
        for (head in listOf(15, 20)) {
            val f = Fixture(head = head)
            try {
                withTimeout(15000) {
                    with(f.session) {
                        connect()!!.join()
                        assertEquals(state.value.error, ModuleReplacementPhase.READY, state.value.phase)
                        f.reportOutput = true
                        moveToPosition()!!.join()
                        assertNotNull(state.value.error)
                        enter(false)!!.join()
                        assertNotNull(state.value.error)
                        assertEquals(ModuleReplacementPhase.READY, state.value.phase)
                        assertEquals(0, f.old.replacementState().removedPowerDomains)
                    }
                }
            } finally { f.close() }
        }
    }

    @Test fun hotBedNozzleQueuedMotionAndControllerRestrictionsPreventPowerCut() = runBlocking {
        val f = Fixture()
        try {
            withTimeout(15000) {
                with(f.session) {
                    connect()!!.join()
                    confirmUnloaded()!!.join()
                    suspend fun rejectEntry() {
                        enter(true)!!.join()
                        assertNotNull(state.value.error)
                        assertEquals(0, f.old.replacementState().removedPowerDomains)
                    }
                    f.old.simulateBedTemperature(1, 46.0)
                    rejectEntry()
                    f.old.simulateBedTemperature(1, 25.0)
                    f.old.simulateNozzleTemperature(0, 60.0)
                    rejectEntry()
                    f.old.simulateNozzleTemperature(0, 25.0)
                    f.old.simulateControllerState(0, motionQueued = true)
                    rejectEntry()
                    f.old.simulateControllerState(null)
                    f.old.reportFault(FaultNotification.Raised(MachineFault(0, 13, 1), listOf(1)))
                    rejectEntry()
                }
            }
        } finally { f.close() }
    }
}
