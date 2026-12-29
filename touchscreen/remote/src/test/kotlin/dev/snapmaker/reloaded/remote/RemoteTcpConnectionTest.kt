package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.*
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RemoteTcpConnectionTest {
    private suspend fun pair(block: suspend CoroutineScope.(Socket, Socket) -> Unit) = withContext(Dispatchers.IO) {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket(0, 1, loopback).use { listener ->
            Socket(loopback, listener.localPort).use { peer ->
                // Coroutine cancellation cannot interrupt a blocking socket read.
                peer.soTimeout = 3000
                listener.accept().use { server -> block(server, peer) }
            }
        }
    }
    private fun Socket.frames(count: Int): List<SacpFrame> {
        val decoder = SacpStreamDecoder(SacpCodec.WIRE_MAX_FRAME_SIZE)
        val frames = mutableListOf<SacpFrame>()
        val buffer = ByteArray(8192)
        while (frames.size < count) {
            val read = getInputStream().read(buffer)
            if (read < 0) throw EOFException()
            frames += decoder.feed(buffer.copyOf(read))
        }
        return frames
    }
    private fun Socket.send(frame: SacpFrame) = getOutputStream().write(SacpCodec.encode(frame, SacpCodec.WIRE_MAX_FRAME_SIZE))
    private fun answer(request: SacpFrame, payload: ByteArray) = request.copy(receiverId = 2, senderId = 0, attribute = 1, payload = payload)

    @Test fun closingBetweenFramesInOneReadEndsTheSession() = runBlocking {
        val frame = SacpCodec.encode(SacpFrame(2, 0, 0, 1, 1, 5, byteArrayOf()))
        val socket = object : Socket() {
            override fun getInputStream() = (frame + frame).inputStream()
        }
        val connection = RemoteTcpConnection(socket)
        var requests = 0
        val failure = withTimeout(3000) {
            runCatching {
                connection.run(onRequest = { requests++; connection.close() }) { awaitCancellation() }
            }.exceptionOrNull()
        }
        assertTrue(failure is EOFException)
        assertEquals(1, requests)
    }

    @Test fun controllerRoutePreservesFramesWithoutStealingScreenRepliesAndChecksDispatchAuthorization() = runBlocking {
        withTimeout(10000) { pair { socket, peer ->
            val connection = RemoteTcpConnection(socket)
            val ready = CompletableDeferred<Unit>()
            val routed = kotlinx.coroutines.channels.Channel<SacpFrame>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val finish = CompletableDeferred<Unit>()
            val running = launch {
                connection.run(onRequest = { error("Unexpected screen request") },
                    onControllerFrame = { check(routed.trySend(it).isSuccess) }) { ready.complete(Unit); finish.await() }
            }
            ready.await()
            val screenRequest = async { connection.request(1, 0, byteArrayOf(7)) }
            val sent = peer.frames(1).single()
            for (attribute in 0..1) {
                val controller = answer(sent, byteArrayOf(9)).copy(receiverId = 1, attribute = attribute)
                peer.send(controller)
                assertArrayEquals(SacpCodec.encode(controller), SacpCodec.encode(routed.receive()))
                assertFalse(screenRequest.isCompleted)
            }
            val controllerReply = SacpFrame(0, 1, 1, sent.sequence, 1, 0, byteArrayOf(33))
            assertTrue(runCatching { connection.forwardController(controllerReply) { error("Revoked") } }.isFailure)
            // A subsequent write fences the rejected dispatch; exactly its bytes must be next.
            for (attribute in 0..1) {
                val frame = controllerReply.copy(attribute = attribute, payload = byteArrayOf(attribute.toByte()))
                connection.forwardController(frame) {}
                assertArrayEquals(SacpCodec.encode(frame), SacpCodec.encode(peer.frames(1).single()))
            }
            peer.send(answer(sent, byteArrayOf(11)))
            assertArrayEquals(byteArrayOf(11), screenRequest.await())
            finish.complete(Unit); running.join(); routed.close()
        } }
    }

    @Test fun duplexRequestsCorrelateReorderedLargeRepliesAndIgnoreWrongHeaders() = runBlocking {
        withTimeout(10000) { pair { socket, peer ->
            val connection = RemoteTcpConnection(socket)
            val hello = CompletableDeferred<SacpFrame>()
            val running = async {
                connection.run({ hello.complete(it) }) {
                    reply(hello.await(), RemoteWire.helloReply(0))
                    coroutineScope { List(10) { index -> async { request(0xb0, 1, byteArrayOf(index.toByte())) } }.awaitAll() }
                }
            }
            peer.send(SacpFrame(2, 0, 0, 42, 1, 5, RemoteWire.hello(RemoteHello("desktop", "Luban", "test"))))
            val frames = peer.frames(11)
            assertEquals(1, frames.count { it.attribute == 1 && it.sequence == 42 && it.commandId == 5 })
            val requests = frames.filter { it.attribute == 0 }
            assertEquals(10, requests.map { it.sequence }.distinct().size)
            val expected = List(10) { index -> if (index == 5) ByteArray(20000) { 5 } else byteArrayOf(index.toByte()) }
            for (request in requests.reversed()) {
                peer.send(answer(request, byteArrayOf(99)).copy(commandId = 2))
                peer.send(answer(request, byteArrayOf(99)).copy(senderId = 1))
                peer.send(answer(request, byteArrayOf(99)).copy(receiverId = 1))
                val bytes = SacpCodec.encode(answer(request, expected[request.payload.single().toInt()]), SacpCodec.WIRE_MAX_FRAME_SIZE)
                for (part in bytes.asList().chunked(317)) peer.getOutputStream().write(part.toByteArray())
            }
            running.await().forEachIndexed { index, bytes -> assertArrayEquals(expected[index], bytes) }
            assertTrue(socket.isClosed)
        } }
    }

    @Test fun cancelledSentRequestDoesNotStealAnotherReplyOrCloseAnAlignedConnection() = runBlocking {
        withTimeout(10000) { pair { socket, peer ->
            val connection = RemoteTcpConnection(socket)
            val ready = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val running = launch { connection.run({}) { ready.complete(Unit); finish.await() } }
            ready.await()
            val first = async { connection.request(0xb0, 1, byteArrayOf(1)) }
            val one = peer.frames(1).single()
            val second = async { connection.request(0xb0, 1, byteArrayOf(2)) }
            val two = peer.frames(1).single() // Second write fences the completed first write.
            first.cancelAndJoin()
            assertFalse(socket.isClosed)
            peer.send(answer(one, byteArrayOf(11)))
            peer.send(answer(two, byteArrayOf(22)))
            assertArrayEquals(byteArrayOf(22), second.await())
            finish.complete(Unit); running.join()
            assertTrue(socket.isClosed)
        } }
    }

    @Test fun refusedDispatchLeavesConnectionUsableAndCloseFailsOutstandingRequests() = runBlocking {
        withTimeout(10000) { pair { socket, peer ->
            val connection = RemoteTcpConnection(socket)
            val ready = CompletableDeferred<Unit>()
            val running = async { runCatching { connection.run({}) { ready.complete(Unit); awaitCancellation() } } }
            ready.await()
            assertTrue(runCatching { connection.request(0xb0, 1, byteArrayOf(0)) { error("Authorization revoked") } }.isFailure)
            val pending = async { runCatching { connection.request(0xb0, 1, byteArrayOf(2)) } }
            assertArrayEquals(byteArrayOf(2), peer.frames(1).single().payload)
            connection.close()
            assertTrue(pending.await().isFailure)
            assertTrue(running.await().isFailure)
            assertTrue(socket.isClosed)
        } }
    }
}
