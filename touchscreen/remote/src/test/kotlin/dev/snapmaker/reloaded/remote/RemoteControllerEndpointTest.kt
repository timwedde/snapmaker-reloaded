package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteControllerEndpointTest {
    private class RecordingTransport : ByteTransport {
        val reports = TestScope()
        private val simulator = SimulatedJobController(subscriptionScope = reports)
        private val decoder = SacpStreamDecoder()
        val sent = CopyOnWriteArrayList<SacpFrame>()
        override fun write(bytes: ByteArray) {
            sent.addAll(decoder.feed(bytes))
            simulator.write(bytes)
        }
        override fun read(buffer: ByteArray) = simulator.read(buffer)
        override fun close() { simulator.close(); reports.cancel() }
    }

    private class Peer(val socket: Socket) {
        private val decoder = SacpStreamDecoder(SacpCodec.WIRE_MAX_FRAME_SIZE)
        private val frames = ArrayDeque<SacpFrame>()
        fun send(frame: SacpFrame) = socket.getOutputStream().write(SacpCodec.encode(frame, SacpCodec.WIRE_MAX_FRAME_SIZE))
        fun next(): SacpFrame {
            val buffer = ByteArray(8192)
            while (frames.isEmpty()) {
                val count = socket.getInputStream().read(buffer)
                if (count < 0) throw EOFException()
                frames.addAll(decoder.feed(buffer.copyOf(count)))
            }
            return frames.removeFirst()
        }
    }

    private suspend fun fixture(block: suspend CoroutineScope.(Socket, Peer, ControllerSession, RecordingTransport) -> Unit) =
        withTimeout(10000) { withContext(Dispatchers.IO) {
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val transport = RecordingTransport()
            val controller = ControllerSession(owner, { transport })
            try {
                controller.connect()
                transport.sent.clear() // Exclude startup peer-2 cleanup from remote admission assertions.
                val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                ServerSocket(0, 1, loopback).use { listener ->
                    Socket(loopback, listener.localPort).use { client ->
                        client.soTimeout = 3000
                        listener.accept().use { block(it, Peer(client), controller, transport) }
                    }
                }
            } finally {
                try { controller.close() } finally { owner.coroutineContext[Job]!!.cancelAndJoin() }
            }
        } }

    private fun authorization() = RemoteAuthorization(object : RemoteTrustStore {
        override fun contains(token: String) = false
        override fun remember(token: String) = Unit
    }, verification = RemoteVerification.EVERY_CONNECTION)

    private fun hello() = SacpFrame(2, 0, 0, 0, 1, 5,
        RemoteWire.hello(RemoteHello("desktop", "Luban", "test-token")))

    private fun productQuery(): SacpFrame {
        val command = ReadOnlyCommands.productInfo()
        return SacpFrame(1, 0, 0, 0, command.commandSet, command.commandId, command.payload)
    }

    @Test fun approvedConnectionForwardsControllerTrafficAndDisconnectOnlyReleasesBorrowedRoute() = runBlocking {
        fixture { socket, peer, controller, transport ->
            val directory = Files.createTempDirectory("remote-controller")
            val serving = async {
                serveRemoteConnection(socket, authorization(), directory, { true }, { controller }) { _, _ ->
                    fail("No file publication expected")
                }
            }
            try {
                peer.send(hello())
                val accepted = peer.next()
                assertEquals(0, accepted.receiverId)
                assertEquals(2, accepted.senderId)
                assertArrayEquals(RemoteWire.helloReply(0), accepted.payload)

                val query = productQuery() // Deliberately reuse the screen hello sequence on the controller route.
                peer.send(query)
                val reply = peer.next()
                assertEquals(0, reply.receiverId)
                assertEquals(1, reply.senderId)
                assertEquals(1, reply.attribute)
                assertEquals(query.sequence, reply.sequence)
                assertEquals(query.commandSet to query.commandId, reply.commandSet to reply.commandId)
                assertArrayEquals(SacpCodec.encode(query), SacpCodec.encode(transport.sent.single { it.senderId == 0 }))
                val product = ReadOnlyCommands.productInfo().decodeResponse(reply.payload)
                assertEquals(product, controller.query(ReadOnlyCommands.productInfo()))

                val subscription = SacpFrame(1, 0, 0, 73, 1, 0, payload { u8(1); u8(0xa0); u16(1000) })
                peer.send(subscription)
                val subscribed = peer.next()
                assertEquals(73, subscribed.sequence)
                assertEquals(0, subscribed.receiverId)
                assertEquals(1, subscribed.senderId)
                assertEquals(1 to 0, subscribed.commandSet to subscribed.commandId)
                assertArrayEquals(byteArrayOf(0), subscribed.payload)
                // Advance only the simulated subscription, after the peer acknowledged it.
                transport.reports.advanceTimeBy(1000)
                transport.reports.runCurrent()
                val telemetry = peer.next()
                assertEquals(0, telemetry.receiverId)
                assertEquals(1, telemetry.senderId)
                assertEquals(1 to 0xa0, telemetry.commandSet to telemetry.commandId)

                peer.send(SacpFrame(2, 0, 0, 74, 1, 6, byteArrayOf()))
                var disconnected = peer.next()
                while (disconnected.senderId == 1) disconnected = peer.next()
                assertEquals(74, disconnected.sequence)
                assertArrayEquals(byteArrayOf(0), disconnected.payload)
                serving.await()
                assertTrue(socket.isClosed)
                assertThrows(EOFException::class.java) { while (true) peer.next() }
                val cleanup = transport.sent.single { it.commandSet == 1 && it.commandId == 7 }
                assertEquals(1, cleanup.receiverId)
                assertEquals(2, cleanup.senderId)
                assertEquals(0, cleanup.attribute)
                assertArrayEquals(byteArrayOf(0), cleanup.payload)
                assertTrue(controller.connected)
                assertEquals(product, controller.query(ReadOnlyCommands.productInfo()))
            } finally {
                serving.cancelAndJoin()
                directory.toFile().deleteRecursively()
            }
        }
    }

    @Test fun unavailableControllerRejectsHelloWithoutAffectingTheExistingOwner() = runBlocking {
        fixture { socket, peer, _, transport ->
            val directory = Files.createTempDirectory("remote-controller-busy")
            val serving = async {
                serveRemoteConnection(socket, authorization(), directory, { true }, {
                    error("Controller is already in use")
                }) { _, _ -> fail("No file publication expected") }
            }
            try {
                peer.send(hello())
                assertArrayEquals(RemoteWire.helloReply(200), peer.next().payload)
                serving.await()
                assertTrue(transport.sent.isEmpty())
                assertThrows(EOFException::class.java) { peer.next() }
            } finally {
                serving.cancelAndJoin()
                directory.toFile().deleteRecursively()
            }
        }
    }

    @Test fun rawControllerCommandBeforeHelloOrWhileApprovalPendingCannotAttachOrWriteUart() = runBlocking {
        for (pendingApproval in listOf(false, true)) fixture { socket, peer, controller, transport ->
            val directory = Files.createTempDirectory("remote-controller-denied")
            val asked = CompletableDeferred<Unit>()
            val serving = async { runCatching {
                serveRemoteConnection(socket, authorization(), directory, {
                    asked.complete(Unit)
                    awaitCancellation()
                }, { fail("Pending or unauthenticated client acquired the controller"); controller }) { _, _ -> fail("No file publication expected") }
            } }
            try {
                if (pendingApproval) { peer.send(hello()); asked.await() }
                peer.send(productQuery())
                assertTrue(serving.await().isFailure)
                assertTrue(socket.isClosed)
                assertThrows(EOFException::class.java) { peer.next() }
                // An attachment would write unsubscribePeer0 even without any forwarded commands.
                assertTrue(transport.sent.isEmpty())
                assertTrue(controller.connected)
                assertEquals(3, controller.query(ReadOnlyCommands.productInfo()).model)
            } finally {
                serving.cancelAndJoin()
                directory.toFile().deleteRecursively()
            }
        }
    }
}
