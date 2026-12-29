package dev.snapmaker.reloaded.protocol

import org.junit.Assert.*
import org.junit.Test

class FaultNotificationsTest {
    @Test fun raisedAndClearedFaultsPreservePackedOwnerAndRestrictionArrays() {
        val raised = SacpFrame(2, 1, 0, 123, 4, 0, byteArrayOf(0, 5, 2, 1, 2, 3, 9))
        val event = FaultNotifications.decode(raised) as FaultNotification.Raised
        assertEquals(MachineFault(0, 517, 1), event.fault)
        assertEquals(listOf(3, 9), event.restrictions)
        val ack = FaultNotifications.acknowledge(raised)
        assertEquals(123, ack.sequence); assertEquals(1, ack.receiverId); assertEquals(2, ack.senderId)
        assertArrayEquals(byteArrayOf(0), ack.payload)
        val current = FaultNotifications.apply(FaultNotifications.apply(emptyList(), event), event)
        assertEquals(1, current.size)
        val clear = FaultNotifications.decode(raised.copy(commandId = 1, payload = byteArrayOf(1, 0, 5, 2, 1, 0)))
        assertTrue(FaultNotifications.apply(current, clear).isEmpty())
        assertThrows(ProtocolException::class.java) { FaultNotifications.decode(raised.copy(payload = raised.payload.copyOf(6))) }
        assertFalse(FaultNotifications.matches(raised.copy(senderId = 0)))
    }
}
