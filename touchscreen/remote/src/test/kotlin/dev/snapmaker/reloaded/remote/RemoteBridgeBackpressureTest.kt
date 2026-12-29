package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class RemoteBridgeBackpressureTest {
    private class BlockedSocket : Socket() {
        val writing = CountDownLatch(1)
        private val released = CountDownLatch(1)
        override fun getSendBufferSize() = SacpCodec.MAX_FRAME_SIZE
        override fun getReceiveBufferSize() = SacpCodec.MAX_FRAME_SIZE
        override fun getInputStream() = object : InputStream() {
            override fun read(): Int { released.await(); return -1 }
        }
        override fun getOutputStream() = object : OutputStream() {
            override fun write(value: Int) = error("Unexpected single-byte write")
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                writing.countDown(); released.await(); throw SocketException("Closed during write")
            }
        }
        override fun close() { super.close(); released.countDown() }
    }

    @Test fun slowRemoteDoesNotBlockFaultReceiptAndOverflowJoinsCleanupWithoutLosingTheController() = runBlocking {
        withTimeout(10000) {
            val incoming = LinkedBlockingQueue<ByteArray>()
            val writes = CopyOnWriteArrayList<SacpFrame>()
            val transport = object : ByteTransport {
                override fun read(buffer: ByteArray): Int {
                    val bytes = incoming.take()
                    if (bytes.isEmpty()) return -1
                    bytes.copyInto(buffer); return bytes.size
                }
                override fun write(bytes: ByteArray) {
                    val frame = SacpStreamDecoder().feed(bytes).single()
                    writes += frame
                    if (frame.attribute == 0) incoming.put(SacpCodec.encode(frame.copy(
                        receiverId = frame.senderId, senderId = 1, attribute = 1, payload = byteArrayOf(0))))
                }
                override fun close() { incoming.offer(byteArrayOf()) }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val controller = ControllerSession(scope, { transport })
            val socket = BlockedSocket()
            val tcp = RemoteTcpConnection(socket)
            val ready = CompletableDeferred<Unit>()
            val network = scope.async { runCatching { tcp.run({}) { ready.complete(Unit); awaitCancellation() } } }
            var bridge: RemoteControllerBridge? = null
            try {
                controller.connect(); ready.await()
                bridge = RemoteControllerBridge.attach(scope, socket, tcp, controller, authorized = {})
                val report = SacpFrame(0, 1, 1, 20, 1, 0xa0, byteArrayOf(0, 0, 0))
                incoming.put(SacpCodec.encode(report))
                assertTrue(withContext(Dispatchers.IO) { socket.writing.await(2, TimeUnit.SECONDS) })
                // The TCP writer is blocked; the sole UART reader must still ACK and observe an emergency.
                val fault = SacpFrame(2, 1, 0, 21, 4, 0, payload { u8(1); u16(517); u8(1); u8(0) })
                incoming.put(SacpCodec.encode(fault))
                assertEquals(true, controller.faults.first { it?.emergency != null }!!.emergency!!.pressed)
                assertTrue(writes.any { it.attribute == 1 && it.commandSet == 4 && it.sequence == fault.sequence })
                assertArrayEquals(byteArrayOf(0), controller.request(1, 0x21, byteArrayOf()))
                // One queued native frame fits this socket's measured budget; the next revokes the client.
                incoming.put(SacpCodec.encode(report.copy(sequence = 22)))
                incoming.put(SacpCodec.encode(report.copy(sequence = 23)))
                assertTrue(network.await().isFailure)
                assertTrue(runCatching { bridge.close() }.exceptionOrNull() is IllegalStateException)
                assertTrue(controller.connected)
                assertTrue(writes.any { it.senderId == 2 && it.commandSet == 1 && it.commandId == 7 && it.payload.contentEquals(byteArrayOf(0)) })
                assertArrayEquals(byteArrayOf(0), controller.request(1, 0x21, byteArrayOf()))
            } finally {
                socket.close()
                bridge?.let { runCatching { it.close() } }
                controller.close(); scope.coroutineContext[Job]!!.cancelAndJoin()
            }
        }
    }
}
