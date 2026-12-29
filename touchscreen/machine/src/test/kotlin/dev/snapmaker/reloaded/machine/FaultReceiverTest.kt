package dev.snapmaker.reloaded.machine

import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FaultReceiverTest {
    private fun raised(sequence: Int, code: Int = 1) =
        SacpFrame(2, 1, 0, sequence, 4, 0, byteArrayOf(0, 5, 2, code.toByte(), 1, 3))
    private fun cleared(sequence: Int) =
        SacpFrame(2, 1, 0, sequence, 4, 1, byteArrayOf(1, 0, 5, 2, 1, 0))

    @Test fun startupInventoryPreservesNewerEventsAndRejectsBrokenStockBanLists() = runBlocking {
        val receiver = FaultReceiver()
        receiver.receive(raised(1)) {}
        receiver.receive(cleared(2)) {}
        receiver.receive(raised(3).copy(payload = byteArrayOf(1, 13, 0, 7, 1, 8))) {}
        receiver.mergeInventory(byteArrayOf(0, 0xf1.toByte(), 2, 0, 5, 2, 1, 1, 3, 2, 5, 1, 3))
        assertEquals(FaultObservation(listOf(MachineFault(1, 13, 7), MachineFault(1, 515, 5)),
            listOf(8), EmergencyObservation(false)), receiver.observation)

        for (invalid in listOf(byteArrayOf(0, 1, 0, 5, 2, 1, 1, 3),
            byteArrayOf(0, 0xf1.toByte(), 1, 0, 5, 2, 1, 2, 8))) {
            val other = FaultReceiver()
            other.receive(raised(1)) {}
            val previous = other.observation
            other.mergeInventory(invalid)
            assertSame(previous, other.observation)
        }
    }

    @Test fun emergencyEpisodeSurvivesReleaseAndStalePressWithoutInventingCurrentInput() = runBlocking {
        val receiver = FaultReceiver()
        assertNull(receiver.observeEmergencyStop().emergency!!.pressed)
        receiver.receive(raised(10)) {}
        receiver.receive(cleared(11)) {}
        assertEquals(EmergencyObservation(false), receiver.observation!!.emergency)
        assertTrue(receiver.observation!!.faults.isEmpty())
        val released = receiver.observation
        receiver.receive(raised(10)) {}
        assertSame(released, receiver.observeEmergencyStop())
        receiver.receive(raised(12).copy(payload = byteArrayOf(0, 13, 0, 1, 0))) {}
        assertEquals(EmergencyObservation(false), receiver.observation!!.emergency)
    }

    @Test fun `receipt precedes publication and stale retries cannot resurrect faults or restrictions`() = runBlocking {
        val receiver = FaultReceiver()
        assertNull(receiver.observation)
        var receipts = 0
        receiver.receive(raised(65535)) { bytes ->
            assertNull(receiver.observation)
            val ack = SacpStreamDecoder().feed(bytes).single()
            assertEquals(65535, ack.sequence)
            assertEquals(1, ack.attribute)
            assertArrayEquals(byteArrayOf(0), ack.payload)
            receipts++
        }
        receiver.receive(cleared(0)) { receipts++ }
        val cleared = receiver.observation
        receiver.receive(raised(65535)) { receipts++ }
        receiver.receive(raised(65534, 2)) { receipts++ }
        receiver.receive(cleared(0)) { receipts++ }
        assertSame(cleared, receiver.observation)
        assertTrue(receiver.observation!!.faults.isEmpty())
        assertTrue(receiver.observation!!.restrictions.isEmpty())
        assertEquals(5, receipts)
    }

    @Test fun `controller telemetry progress permits new events after long gaps and full sequence reuse`() = runBlocking {
        val receiver = FaultReceiver()
        receiver.receive(raised(100)) {}
        receiver.observeSequence(20100)
        receiver.observeSequence(40100)
        receiver.receive(cleared(40101)) {}
        assertTrue(receiver.observation!!.faults.isEmpty())
        receiver.observeSequence(60100)
        receiver.observeSequence(100)
        receiver.receive(raised(100)) {}
        assertEquals(1, receiver.observation!!.faults.size)
    }

    @Test fun `malformed or conflicting latest duplicate receives no success receipt`() = runBlocking {
        val receiver = FaultReceiver()
        receiver.receive(raised(10)) {}
        val previous = receiver.observation
        var acknowledged = false
        try {
            receiver.receive(raised(10, 2)) { acknowledged = true }
            fail("Conflicting duplicate was accepted")
        } catch (_: IllegalStateException) { }
        try {
            receiver.receive(raised(11).copy(payload = byteArrayOf(0))) { acknowledged = true }
            fail("Malformed notification was accepted")
        } catch (_: ProtocolException) { }
        assertFalse(acknowledged)
        assertSame(previous, receiver.observation)
    }

    @Test fun `ambiguous half range is acknowledged without publishing even the first fault`() = runBlocking {
        val receiver = FaultReceiver()
        receiver.observeSequence(100)
        var acknowledged = false
        receiver.receive(raised((100 + 0x8000) and 0xffff)) { acknowledged = true }
        assertTrue(acknowledged)
        assertNull(receiver.observation)
        receiver.receive(raised(101)) {}
        val previous = receiver.observation
        receiver.observeSequence(30101)
        receiver.observeSequence(40101)
        receiver.receive(cleared((40101 - 0x8000) and 0xffff)) {}
        assertSame(previous, receiver.observation)
    }

    @Test fun `failed receipt cannot publish the event`() = runBlocking {
        val receiver = FaultReceiver()
        try {
            receiver.receive(raised(10)) { error("Write failed") }
            fail("Failed receipt was accepted")
        } catch (_: IllegalStateException) { }
        assertNull(receiver.observation)
    }
}
