package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.*
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RemoteFileEndpointTest {
    private val md5 = "900150983cd24fb0d6963f7d28e17f72"
    private class Peer(val socket: Socket) {
        private val decoder = SacpStreamDecoder(SacpCodec.WIRE_MAX_FRAME_SIZE)
        private val frames = ArrayDeque<SacpFrame>()
        fun send(frame: SacpFrame) = socket.getOutputStream().write(SacpCodec.encode(frame, SacpCodec.WIRE_MAX_FRAME_SIZE))
        fun next(): SacpFrame {
            val bytes = ByteArray(8192)
            while (frames.isEmpty()) {
                val size = socket.getInputStream().read(bytes)
                if (size < 0) throw EOFException()
                frames.addAll(decoder.feed(bytes.copyOf(size)))
            }
            return frames.removeFirst()
        }
        fun answer(request: SacpFrame, body: ByteArray = byteArrayOf(0)) =
            send(request.copy(receiverId = 2, senderId = 0, attribute = 1, payload = body))
    }
    private suspend fun pair(block: suspend CoroutineScope.(Socket, Peer) -> Unit) = withContext(Dispatchers.IO) {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket(0, 1, loopback).use { listener -> Socket(loopback, listener.localPort).use { client ->
            client.soTimeout = 3000
            listener.accept().use { block(it, Peer(client)) }
        } }
    }
    private fun access() = RemoteAuthorization(object : RemoteTrustStore {
        override fun contains(token: String) = false
        override fun remember(token: String) = Unit
    }, verification = RemoteVerification.EVERY_CONNECTION)
    private fun request(sequence: Int, set: Int, id: Int, body: ByteArray = byteArrayOf()) = SacpFrame(2, 0, 0, sequence, set, id, body)
    private fun hello(sequence: Int = 0) = request(sequence, 1, 5, RemoteWire.hello(RemoteHello("desktop", "Luban", "test-token")))

    @Test fun printCompletionIsDelayedAndRetransmissionsCannotRepeatStartOrHideResumeFailure() = runBlocking {
        withTimeout(10000) { pair { socket, peer ->
            val directory = Files.createTempDirectory("remote-print")
            val accepted = CompletableDeferred<RemotePrintStart>()
            val completion = CompletableDeferred<Int>()
            val starts = AtomicInteger()
            val resumes = AtomicInteger()
            val actions = object : RemotePrintActions {
                override suspend fun metadata() = RemotePrintMetadata("", 0, 0)
                override suspend fun start(request: RemotePrintStart, beforeSend: () -> Unit): Int {
                    beforeSend(); starts.incrementAndGet(); accepted.complete(request)
                    return completion.await()
                }
                override suspend fun resume(beforeSend: () -> Unit): Int {
                    beforeSend(); resumes.incrementAndGet(); return 219
                }
            }
            val serving = async { serveRemoteConnection(socket, access(), directory, { true }, print = actions) { _, _ -> fail() } }
            try {
                peer.send(hello()); assertArrayEquals(RemoteWire.helloReply(0), peer.next().payload)
                val selected = RemotePrintStart(13, "é.gcode", md5)
                val start = request(1, 0xb0, 8, RemoteWire.startPrint(selected))
                peer.send(start); peer.send(start)
                assertEquals(selected, accepted.await())
                peer.send(request(2, 1, 1))
                assertEquals(2, peer.next().sequence) // No Start success before the backend confirms its result.
                assertEquals(1, starts.get())
                completion.complete(0)
                assertEquals(1, peer.next().sequence)
                peer.send(start)
                assertArrayEquals(byteArrayOf(0), peer.next().payload)
                assertEquals(1, starts.get())
                val resume = request(3, 0xb0, 0x0a)
                repeat(2) { peer.send(resume); assertArrayEquals(byteArrayOf(219.toByte()), peer.next().payload) }
                assertEquals(1, resumes.get())
                peer.send(request(4, 0xb0, 8, payload { u8(0); string("../part.gcode"); string(md5) }))
                assertArrayEquals(byteArrayOf(6), peer.next().payload)
                assertEquals(1, starts.get())
                peer.send(request(5, 1, 6)); peer.next(); serving.await()
            } finally { serving.cancelAndJoin(); directory.toFile().deleteRecursively() }
        } }
    }

    @Test fun retainedPrintPreparationCannotDispatchAfterItsRequestEnds() = runBlocking {
        for (backendCancel in listOf(false, true)) withTimeout(10000) { pair { socket, peer ->
            val directory = Files.createTempDirectory("remote-print-cancel")
            val prepared = CompletableDeferred<() -> Unit>()
            val firstGuard = CompletableDeferred<() -> Unit>()
            val calls = AtomicInteger()
            val result = CompletableDeferred<Int>()
            val actions = object : RemotePrintActions {
                override suspend fun metadata() = RemotePrintMetadata("", 0, 0)
                override suspend fun start(request: RemotePrintStart, beforeSend: () -> Unit): Int {
                    if (calls.incrementAndGet() == 1) { firstGuard.complete(beforeSend); return 0 }
                    prepared.complete(beforeSend)
                    return result.await()
                }
                override suspend fun resume(beforeSend: () -> Unit): Int = error("Unexpected resume")
            }
            val serving = async { runCatching { serveRemoteConnection(socket, access(), directory, { true }, print = actions) { _, _ -> fail() } } }
            try {
                peer.send(hello()); peer.next()
                peer.send(request(1, 0xb0, 8, RemoteWire.startPrint(RemotePrintStart(0, "part.gcode", md5))))
                peer.next()
                peer.send(request(2, 0xb0, 8, RemoteWire.startPrint(RemotePrintStart(0, "part.gcode", md5))))
                val dispatch = prepared.await()
                val retired = firstGuard.await()
                assertThrows(CancellationException::class.java) { retired() }
                dispatch()
                if (backendCancel) {
                    result.cancel()
                    assertTrue(serving.await().isFailure)
                } else serving.cancelAndJoin()
                assertThrows(CancellationException::class.java) { dispatch() }
            } finally { serving.cancelAndJoin(); result.cancel(); directory.toFile().deleteRecursively() }
        } }
    }

    @Test fun approvalAndUploadRetriesPublishOnceAndConflictingReuseClosesTheSession() = runBlocking {
        withTimeout(15000) { pair { socket, peer ->
            val directory = Files.createTempDirectory("remote-endpoint")
            val approval = CompletableDeferred<Boolean>()
            val asked = CompletableDeferred<Unit>()
            val prompts = AtomicInteger()
            val publications = AtomicInteger()
            val auth = access()
            val serving = async { runCatching { serveRemoteConnection(socket, auth, directory, {
                prompts.incrementAndGet(); asked.complete(Unit); approval.await()
            }) { file, guard ->
                guard(); assertEquals("abc", Files.readString(file.path)); publications.incrementAndGet()
            } } }
            try {
                peer.send(hello()); peer.send(hello())
                asked.await()
                peer.send(request(7, 1, 1))
                assertEquals(7, peer.next().sequence) // Heartbeat remains responsive during approval.
                assertEquals(1, prompts.get())
                approval.complete(true)
                assertArrayEquals(RemoteWire.helloReply(0), peer.next().payload)
                val descriptor = request(8, 0xb0, 0, RemoteWire.file(RemoteFile("part.gcode", 3, 2, md5)))
                peer.send(descriptor); peer.send(descriptor)
                val pulls = mutableListOf<SacpFrame>()
                while (pulls.size < 2) {
                    val frame = peer.next()
                    if (frame.attribute == 0) pulls += frame else assertArrayEquals(byteArrayOf(0), frame.payload)
                }
                for (frame in pulls.reversed()) {
                    val (_, index) = RemoteWire.decodeChunkRequest(frame.payload)
                    peer.answer(frame, RemoteWire.chunkReply(0, RemoteChunk(md5, index, (if (index == 0) "a" else "bc").toByteArray())))
                }
                var completion = peer.next()
                while (completion.attribute == 1) completion = peer.next()
                assertEquals(0xb0 to 2, completion.commandSet to completion.commandId)
                assertArrayEquals(byteArrayOf(0), completion.payload)
                peer.answer(completion)
                assertEquals(1, publications.get())
                peer.send(descriptor)
                assertArrayEquals(byteArrayOf(0), peer.next().payload)
                // A heartbeat fences the replay. A second upload would send a chunk pull.
                peer.send(request(9, 1, 1))
                assertEquals(9, peer.next().sequence)
                peer.send(descriptor.copy(payload = RemoteWire.file(RemoteFile("changed.gcode", 3, 2, md5))))
                assertTrue(serving.await().isFailure)
                assertEquals(1, publications.get())
                Files.list(directory).use { assertEquals(0L, it.count()) }
            } finally { serving.cancelAndJoin(); directory.toFile().deleteRecursively() }
        } }
    }

    @Test fun corruptUploadReportsFailureWithoutPublishingAndCleanDisconnectReleasesAdmission() = runBlocking {
        withTimeout(10000) { pair { socket, peer ->
            val directory = Files.createTempDirectory("remote-corrupt")
            val auth = access()
            val serving = async { serveRemoteConnection(socket, auth, directory, { true }) { _, _ -> fail("Corrupt publication") } }
            try {
                peer.send(hello()); assertEquals(0, peer.next().payload.first().toInt())
                peer.send(request(1, 0xb0, 0x0b))
                assertArrayEquals(byteArrayOf(0), peer.next().payload)
                peer.send(request(2, 0xb0, 0, RemoteWire.file(RemoteFile("part.gcode", 3, 1, md5))))
                assertArrayEquals(byteArrayOf(0), peer.next().payload)
                val pull = peer.next()
                peer.answer(pull, RemoteWire.chunkReply(0, RemoteChunk(md5, 0, "bad".toByteArray())))
                val completion = peer.next()
                assertEquals(0xb0 to 2, completion.commandSet to completion.commandId)
                assertArrayEquals(byteArrayOf(1), completion.payload)
                peer.answer(completion)
                peer.send(request(3, 1, 6))
                assertArrayEquals(byteArrayOf(0), peer.next().payload)
                serving.await()
                Files.list(directory).use { assertEquals(0L, it.count()) }
                val next = Any()
                assertTrue(auth.begin(next, hello().payload) is RemoteAdmission.ApprovalRequired)
                auth.disconnected(next)
            } finally { serving.cancelAndJoin(); directory.toFile().deleteRecursively() }
        } }
    }

    @Test fun unauthenticatedUploadAndCancelledApprovalCannotPublish() = runBlocking {
        for (duringApproval in listOf(false, true)) withTimeout(10000) { pair { socket, peer ->
            val directory = Files.createTempDirectory("remote-denied")
            val asked = CompletableDeferred<Unit>()
            val serving = async { runCatching { serveRemoteConnection(socket, access(), directory, {
                asked.complete(Unit); awaitCancellation()
            }) { _, _ -> fail("Unauthorized publication") } } }
            try {
                if (duringApproval) { peer.send(hello()); asked.await(); serving.cancelAndJoin() }
                else {
                    peer.send(request(0, 0xb0, 0, RemoteWire.file(RemoteFile("part.gcode", 3, 2, md5))))
                    assertTrue(serving.await().isFailure)
                }
                assertTrue(socket.isClosed)
                Files.list(directory).use { assertEquals(0L, it.count()) }
            } finally { serving.cancelAndJoin(); directory.toFile().deleteRecursively() }
        } }
    }

    private class Camera : RemoteLaserActions {
        val prompts = AtomicInteger(0)
        val captures = AtomicInteger(0)
        @Volatile lateinit var retainedGuard: () -> Unit
        val image = ByteArray(61443) { it.toByte() }
        @Volatile var geometry: LaserGeometry? = null
        @Volatile var position = LaserVector(265.0, 205.0, 330.0)
        override suspend fun confirm(client: RemoteClientName, change: LaserChange): Boolean = prompts.incrementAndGet() > 1
        override suspend fun capture(change: LaserChange.Capture, guard: () -> Unit): ByteArray {
            guard()
            assertEquals(LaserChange.Capture(LaserVector(12.345, 45.0, 170.0), 3000, 10), change)
            retainedGuard = guard
            captures.incrementAndGet()
            return image
        }
        override suspend fun measure(change: LaserChange.Measure, guard: () -> Unit): Double {
            guard()
            assertEquals(LaserPoint(12.345, 45.0), change.position)
            return 7.156
        }
        override suspend fun geometry(head: Int) = checkNotNull(geometry).also { assertEquals(14, head) }
        override suspend fun calibrate(change: LaserChange.Calibrate, guard: () -> Unit) { guard(); geometry = change.geometry }
        override suspend fun vector(head: Int) = position
        override suspend fun setVector(change: LaserChange.SetVector, guard: () -> Unit) { guard(); position = change.position }
        override suspend fun calibrationPhoto(head: Int) = image
    }

    @Test fun cameraApprovalReplayAndReverseTransferStayBoundToTheAuthenticatedSocket() = runBlocking {
        withTimeout(10000) { pair { socket, peer ->
            val camera = Camera()
            val directory = Files.createTempDirectory("remote-camera")
            val serving = async { serveRemoteConnection(socket, access(), directory, { true }, laser = camera) { _, _ -> fail() } }
            try {
                peer.send(hello()); peer.next()
                var sequence = 0
                fun call(id: Int, bytes: ByteArray) {
                    peer.send(request(++sequence, 0xb0, id, bytes))
                }
                fun expect(vararg result: Byte) = assertArrayEquals(result, peer.next().payload)
                val move = payload { u8(7); i32(12345); i32(45000); i32(170000); u16(3000); u8(10) }
                call(4, move + 0); expect(6)
                call(4, move); expect(200.toByte())
                assertEquals(0, camera.captures.get())
                call(4, move); expect(0)
                peer.send(request(sequence, 0xb0, 4, move)); expect(0)
                assertEquals(1, camera.captures.get())
                assertThrows(CancellationException::class.java) { camera.retainedGuard() }
                assertEquals(2, camera.prompts.get())
                call(5, byteArrayOf(7))
                val offer = peer.next()
                val file = RemoteWire.decodeFile(offer.payload)
                assertEquals("7.jpg", file.fileName)
                assertEquals(2, file.packages)
                peer.answer(offer)
                call(1, RemoteWire.requestChunk(md5, 0)); expect(6)
                val chunks = (0..1).map { index ->
                    call(1, RemoteWire.requestChunk(file.md5, index))
                    checkNotNull(RemoteWire.decodeChunkReply(peer.next().payload).chunk).bytes
                }
                assertArrayEquals(camera.image, chunks[0] + chunks[1])
                call(2, payload { u8(0); string("other.jpg"); string(file.md5) }); expect(6)
                call(2, payload { u8(0); string(file.fileName); string(file.md5) }); expect(0)
                assertArrayEquals(payload { u8(0); string(file.fileName); string(file.md5) }, peer.next().payload)
                call(6, byteArrayOf(1))
                val calibration = peer.next()
                val descriptor = RemoteWire.decodeFile(calibration.payload)
                assertEquals("10WLaserCalibration.jpg", descriptor.fileName)
                peer.answer(calibration)
                call(2, payload { u8(1); string(descriptor.fileName); string(descriptor.md5) })
                expect(0)
                expect(201.toByte())
                call(9, payload { i32(12345); i32(45000); u16(123) })
                assertArrayEquals(payload { u8(0); i32(7156) }, peer.next().payload)
                val geometry = payload { repeat(2) { u8(4); repeat(4) { i32(1000 * it); i32(5000 * it) } } }
                call(7, byteArrayOf(1) + geometry); expect(0)
                call(3, byteArrayOf(1)); assertArrayEquals(byteArrayOf(0) + geometry, peer.next().payload)
                val vector = payload { i32(265500); i32(205000); i32(170000) }
                call(0x90, byteArrayOf(4, 14) + vector); expect(0)
                call(0x91, byteArrayOf(4, 14)); assertArrayEquals(byteArrayOf(0) + vector, peer.next().payload)
                peer.send(request(++sequence, 1, 6)); peer.next(); serving.await()
            } finally { serving.cancelAndJoin(); directory.toFile().deleteRecursively() }
        } }
    }

    @Test fun cameraRequestsBeforeAdmissionCannotPromptOrMove() = runBlocking {
        withTimeout(5000) { pair { socket, peer ->
            val camera = Camera()
            val directory = Files.createTempDirectory("remote-camera-auth")
            val serving = async { runCatching {
                serveRemoteConnection(socket, access(), directory, { true }, laser = camera) { _, _ -> fail() }
            } }
            try {
                peer.send(request(1, 0xb0, 9, ByteArray(10)))
                assertTrue(serving.await().isFailure)
                assertEquals(0, camera.prompts.get())
            } finally { serving.cancelAndJoin(); directory.toFile().deleteRecursively() }
        } }
    }
}
