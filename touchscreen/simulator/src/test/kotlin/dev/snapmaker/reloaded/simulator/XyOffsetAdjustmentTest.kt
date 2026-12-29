package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.control.XyOffsetAdjustment
import dev.snapmaker.reloaded.control.XyOffsetPhase
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class XyOffsetAdjustmentTest {
    private class Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val peer = SimulatedController(Scenario.DUAL_EXTRUDER)
        val writes = java.util.concurrent.CopyOnWriteArrayList<SacpFrame>()
        val writeReached = CompletableDeferred<Unit>()
        @Volatile var rejectAfterWrite = false
        @Volatile var suppressWriteReply = false
        @Volatile var allowed = true
        private val transport = InterceptingTransport(
            peer = peer,
            readBufferSize = 1024,
            afterOutgoing = { frames ->
                frames.filter { it.commandSet == 0x10 && it.commandId == 7 }.forEach {
                    writes.add(it); writeReached.complete(Unit)
                }
            },
            onIncoming = { frame ->
                val isWrite = frame.commandSet == 0x10 && frame.commandId == 7
                when {
                    isWrite && suppressWriteReply -> emptyList()
                    isWrite && rejectAfterWrite -> listOf(frame.copy(payload = byteArrayOf(1)))
                    else -> listOf(frame)
                }
            },
        )
        val session = ControllerSession(scope, { transport })
        lateinit var adjustment: XyOffsetAdjustment
        suspend fun connect() {
            session.connect()
            val head = session.query(ReadOnlyCommands.modules()).single { it.deviceId == 13 }
            adjustment = XyOffsetAdjustment(session, head) { check(allowed) { "Owner no longer permits adjustment" } }
            adjustment.load()
        }
        suspend fun offsets() = session.query(ReadOnlyCommands.rightNozzleOffsets(7)).map { it.value }
        suspend fun close() { session.close(); scope.coroutineContext[Job]!!.cancelAndJoin() }
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val f = Fixture()
        try { withTimeout(5000) { f.connect(); block(f) } }
        finally { f.close() }
    }

    @Test fun selectionIsRelativeToOriginalAndAppliesOnlyChangedAxesOnce() = runBlocking {
        fixture { f ->
            f.adjustment.select(2, -1)
            f.adjustment.select(1, -2)
            assertEquals(listOf(26.08, -0.16, -1.5), f.adjustment.state.value.requested!!.map { it.value })
            f.adjustment.apply()
            assertEquals(XyOffsetPhase.ACCEPTED, f.adjustment.state.value.phase)
            assertEquals(listOf(26.08, -0.16, -1.5), f.offsets())
            assertEquals(listOf(0, 1), f.writes.map { it.payload[3].toInt() })
            assertTrue(f.writes.all { it.payload[1].toInt() == 1 })
            rejects { f.adjustment.apply() }
            assertEquals(2, f.writes.size)
        }
    }

    @Test fun staleBaselineOrOwnerInvalidationPreventsAnyWrite() = runBlocking {
        fixture { f ->
            f.adjustment.select(1, 1)
            f.peer.applyNozzleOffset(0, 26.4f)
            rejects { f.adjustment.apply() }
            assertEquals(XyOffsetPhase.UNKNOWN, f.adjustment.state.value.phase)
            assertTrue(f.writes.isEmpty())
        }
        fixture { f ->
            f.adjustment.select(1, 1)
            f.adjustment.invalidate("Observed movement restriction")
            f.allowed = true // Clearing a condition cannot revive the prepared transaction.
            rejects { f.adjustment.apply() }
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun failedModuleSaveMayChangeRamButStopsBeforeSecondAxisAndCannotReplay() = runBlocking {
        fixture { f ->
            f.adjustment.select(1, 1)
            f.rejectAfterWrite = true
            rejects { f.adjustment.apply() }
            assertEquals(XyOffsetPhase.UNKNOWN, f.adjustment.state.value.phase)
            assertEquals(listOf(26.08, 0.0, -1.5), f.offsets())
            assertNull(f.adjustment.state.value.observed)
            f.rejectAfterWrite = false
            rejects { f.adjustment.apply() }
            assertEquals(1, f.writes.size)
        }
    }

    @Test fun cancelledUnacknowledgedWriteAbortsAndCannotReplay() = runBlocking {
        fixture { f ->
            f.adjustment.select(1, 1)
            f.suppressWriteReply = true
            val pending = launch { f.adjustment.apply() }
            f.writeReached.await()
            pending.cancelAndJoin()
            assertEquals(XyOffsetPhase.UNKNOWN, f.adjustment.state.value.phase)
            assertFalse(f.session.connected)
            assertEquals(1, f.writes.size)
        }
    }

    @Test fun readbackAccountsForNativeFloatTruncationWithoutChangingRequestedTarget() = runBlocking {
        val f = Fixture()
        try {
            f.peer.applyNozzleOffset(1, -1.102f)
            withTimeout(5000) {
                f.connect(); f.adjustment.select(0, 1)
                assertEquals(-1.022, f.adjustment.state.value.requested!![1].value, 0.0)
                f.adjustment.apply()
                assertEquals(XyOffsetPhase.ACCEPTED, f.adjustment.state.value.phase)
                assertEquals(-1.021, f.adjustment.state.value.observed!![1].value, 0.0)
                f.adjustment.invalidate("Connection closed after acceptance")
                assertEquals(XyOffsetPhase.ACCEPTED, f.adjustment.state.value.phase)
            }
        } finally { f.close() }
    }

    @Test fun unchangedOffsetsNeedNoModuleWriteAndUnrelatedZIsNeverRewritten() = runBlocking {
        fixture { f ->
            f.adjustment.apply()
            assertEquals(XyOffsetPhase.ACCEPTED, f.adjustment.state.value.phase)
            assertTrue(f.writes.isEmpty())
        }
        val f = Fixture()
        try {
            // Native Z calibration can retain values outside the direct setter's range.
            f.peer.applyNozzleOffset(2, 0f)
            withTimeout(5000) {
                f.connect(); f.adjustment.select(0, 1); f.adjustment.apply()
                assertEquals(listOf(26.0, 0.08, 0.0), f.offsets())
                assertEquals(1, f.writes.single().payload[3].toInt())
            }
        } finally { f.close() }
    }
}
