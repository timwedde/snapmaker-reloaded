package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.SacpFrame
import org.junit.Assert.*
import org.junit.Test

class RemoteRequestLedgerTest {
    private fun frame(sequence: Int, command: Int = 0, value: Int = 1) = SacpFrame(2, 0, 0, sequence, 0xb0, command, byteArrayOf(value.toByte()))

    @Test fun replyPublicationQueuesRetriesAndTheNextCallWithoutStartingAnotherWorker() {
        val ledger = RemoteRequestLedger(setOf(0xb0 to 0))
        val first = ledger.accept(frame(10))!!
        ledger.complete(first, byteArrayOf(0))
        repeat(3) { assertNull(ledger.accept(frame(10))) }
        assertSame(first, ledger.next(first))
        assertArrayEquals(byteArrayOf(0), ledger.reply(first))
        assertNull(ledger.accept(frame(11)))
        assertNull(ledger.accept(frame(11)))
        assertTrue(runCatching { ledger.accept(frame(12)) }.isFailure)
        ledger.complete(first, byteArrayOf(0)) // Finishing an already published reply after the next call was queued.
        val next = ledger.next(first)!!
        assertEquals(11, next.frame.sequence)
        assertNull(ledger.reply(next))
        ledger.complete(next, byteArrayOf(6))
        assertNull(ledger.next(next))
        assertNull(ledger.accept(frame(10)))
    }

    @Test fun retriesCannotRepeatPendingWorkChangePayloadOrRewriteTheReply() {
        val ledger = RemoteRequestLedger(setOf(0xb0 to 0))
        val request = frame(10)
        val first = ledger.accept(request)!!
        request.payload[0] = 9 // Retained identity is independent of the reader's array.
        assertNull(ledger.accept(frame(10)))
        assertTrue(runCatching { ledger.accept(frame(10, value = 2)) }.isFailure)
        assertTrue(runCatching { ledger.accept(frame(11)) }.isFailure)
        ledger.complete(first, byteArrayOf(0)); ledger.next(first)
        val duplicate = ledger.accept(frame(10))!!
        assertSame(first, duplicate)
        assertArrayEquals(byteArrayOf(0), ledger.reply(duplicate))
        assertTrue(runCatching { ledger.complete(first, byteArrayOf(1)) }.isFailure)
        ledger.next(duplicate)
        val next = ledger.accept(frame(12))!!
        assertNotSame(first, next)
        assertNull(ledger.accept(frame(10)))
    }

    @Test fun observedWrapAllowsNewRequestsWithoutResurrectingAnOldCommand() {
        val ledger = RemoteRequestLedger(setOf(0xb0 to 0, 0xb0 to 1))
        val first = ledger.accept(frame(100))!!
        ledger.complete(first, byteArrayOf(0)); ledger.next(first)
        for (sequence in listOf(20100, 40100, 60100, 100)) {
            val call = ledger.accept(frame(sequence, command = 1))!!
            ledger.complete(call, byteArrayOf(0)); ledger.next(call)
        }
        assertNotSame(first, ledger.accept(frame(100)))
        assertTrue(runCatching { ledger.accept(frame((100 + 32768) and 65535, command = 1)) }.isFailure)
    }
}
