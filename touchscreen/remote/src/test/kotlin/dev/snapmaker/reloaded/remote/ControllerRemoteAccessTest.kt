package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import dev.snapmaker.reloaded.protocol.payload
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ControllerRemoteAccessTest {
    private class RecordingTransport(private val cleanupReply: ByteArray? = null) : ByteTransport {
        val reports = TestScope()
        val peer = SimulatedJobController(subscriptionScope = reports)
        val sent = CopyOnWriteArrayList<SacpFrame>()
        private val requests = SacpStreamDecoder()
        private val responses = SacpStreamDecoder()
        private var pending = byteArrayOf()
        private var offset = 0

        override fun write(bytes: ByteArray) {
            sent.addAll(requests.feed(bytes))
            peer.write(bytes)
        }

        override fun read(buffer: ByteArray): Int {
            while (offset == pending.size) {
                val bytes = ByteArray(1024)
                val count = peer.read(bytes)
                if (count < 0) return count
                pending = responses.feed(bytes.copyOf(count)).flatMap { frame ->
                    val result = if (cleanupReply != null && frame.commandSet == 1 && frame.commandId == 7 &&
                        frame.receiverId == 2 && frame.attribute == 1 &&
                        sent.any { it.sequence == frame.sequence && it.commandSet == 1 && it.commandId == 7 && it.payload.contentEquals(byteArrayOf(0)) }) frame.copy(payload = cleanupReply) else frame
                    SacpCodec.encode(result).asList()
                }.toByteArray()
                offset = 0
            }
            val count = minOf(buffer.size, pending.size - offset)
            pending.copyInto(buffer, startIndex = offset, endIndex = offset + count)
            offset += count
            return count
        }

        override fun close() { peer.close(); reports.cancel() }
    }

    private suspend fun fixture(cleanupReply: ByteArray? = null,
        block: suspend (ControllerSession, RecordingTransport) -> Unit) = withTimeout(10000) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = RecordingTransport(cleanupReply)
        val session = ControllerSession(scope, { transport })
        try {
            session.connect()
            transport.sent.clear() // Startup peer-2 cleanup is covered by ControllerSession tests.
            block(session, transport)
        } finally {
            runCatching { session.close() }
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    private fun query(sequence: Int): SacpFrame {
        val command = ReadOnlyCommands.coordinates()
        return SacpFrame(1, 0, 0, sequence, command.commandSet, command.commandId, command.payload)
    }

    @Test fun attachmentIsExclusiveAndStaleHandleCannotForwardOrCloseItsReplacement() = runBlocking {
        fixture { session, transport ->
            val losses = CopyOnWriteArrayList<String>()
            val old = session.attachRemote({}, { losses.add(it) })
            assertTrue(runCatching { session.attachRemote({}, {}) }.isFailure)
            old.close()
            assertEquals(1, losses.size)
            val received = CompletableDeferred<SacpFrame>()
            val replacement = session.attachRemote({ received.complete(it) }, {})
            old.close()
            var staleGuardCalled = false
            assertTrue(runCatching { old.forward(query(41)) { staleGuardCalled = true } }.isFailure)
            assertFalse(staleGuardCalled)
            val request = query(42)
            replacement.forward(request) {}
            assertEquals(42, received.await().sequence)
            assertEquals(1, transport.sent.count { it.senderId == 0 })
            assertEquals(1, transport.sent.count { it.commandSet == 1 && it.commandId == 7 })
            replacement.close()
            assertTrue(session.connected)
        }
    }

    @Test fun forwardingPreservesIdentityAndPeerCleanupKeepsLocalQueriesAndTelemetryUsable() = runBlocking {
        fixture { session, transport ->
            session.subscribeControllerState()
            val queryReply = CompletableDeferred<SacpFrame>()
            val subscriptionReply = CompletableDeferred<SacpFrame>()
            val route = session.attachRemote({ frame ->
                if (frame.commandSet == 1 && frame.commandId == 0x30) queryReply.complete(frame)
                if (frame.commandSet == 1 && frame.commandId == 0) subscriptionReply.complete(frame)
            }, {})
            val request = query(0) // Same sequence as the first local subscription request.
            assertTrue(runCatching { route.forward(request) { error("Authorization revoked") } }.isFailure)
            assertTrue(transport.sent.none { it.senderId == 0 })
            var guarded = false
            route.forward(request) { guarded = true }
            assertTrue(guarded)
            assertArrayEquals(SacpCodec.encode(request), SacpCodec.encode(transport.sent.last { it.senderId == 0 }))
            val reply = queryReply.await()
            assertEquals(0, reply.receiverId)
            assertEquals(1, reply.senderId)
            assertEquals(request.sequence, reply.sequence)
            assertEquals(1, reply.attribute)
            val command = ReadOnlyCommands.coordinates()
            assertEquals(session.query(command), command.decodeResponse(reply.payload))
            route.forward(SacpFrame(1, 0, 0, 73, 1, 0,
                payload { u8(1); u8(0xa0); u16(1000) })) {}
            assertArrayEquals(byteArrayOf(0), subscriptionReply.await().payload)
            route.close()
            val cleanup = transport.sent.single { it.commandSet == 1 && it.commandId == 7 }
            assertEquals(1, cleanup.receiverId)
            assertEquals(2, cleanup.senderId)
            assertEquals(0, cleanup.attribute)
            assertArrayEquals(byteArrayOf(0), cleanup.payload)
            assertTrue(session.connected)
            assertEquals(command.decodeResponse(reply.payload), session.query(command))
            // Peer 2 must still deliver its 500 ms reports after peer 0 unsubscribes.
            coroutineScope {
                val next = async(start = CoroutineStart.UNDISPATCHED) { session.nextControllerState() }
                transport.reports.advanceTimeBy(500)
                transport.reports.runCurrent()
                assertNotNull(next.await())
            }
        }
    }

    @Test fun rejectedOrMalformedCleanupAbortsControllerAndPreventsAnotherAttachment() = runBlocking {
        for (reply in listOf(byteArrayOf(1), byteArrayOf(0, 0))) fixture(reply) { session, transport ->
            val losses = CopyOnWriteArrayList<String>()
            val route = session.attachRemote({}, { losses.add(it) })
            assertTrue(runCatching { route.close() }.isFailure)
            assertFalse(session.connected)
            assertEquals(-1, transport.peer.read(ByteArray(1)))
            assertEquals(1, losses.size)
            assertTrue(runCatching { session.attachRemote({}, {}) }.isFailure)
            assertTrue(runCatching { session.query(ReadOnlyCommands.coordinates()) }.isFailure)
            assertTrue(runCatching { route.close() }.isFailure)
            assertEquals(1, transport.sent.count { it.commandSet == 1 && it.commandId == 7 })
        }
    }

    @Test fun controllerClosureRevokesRemoteAndCleansItsTimersBeforeLocalSubscriptions() = runBlocking {
        fixture { session, transport ->
            session.subscribeControllerState()
            val revoked = CompletableDeferred<String>()
            session.attachRemote({}, { revoked.complete(it) })
            session.close()
            assertTrue(revoked.isCompleted)
            assertFalse(session.connected)
            assertEquals(listOf(0, 2), transport.sent.filter {
                it.commandSet == 1 && it.commandId == 7
            }.map { it.payload.single().toInt() })
        }
    }
}
