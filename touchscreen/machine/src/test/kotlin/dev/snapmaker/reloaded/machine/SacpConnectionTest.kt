package dev.snapmaker.reloaded.machine

import dev.snapmaker.reloaded.protocol.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SacpConnectionTest {
    @Test fun `a reply seen before typed dispatch cannot satisfy the reserved request`() = runBlocking {
        withTimeout(5000) {
            val incoming = LinkedBlockingQueue<ByteArray>()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val sent = CompletableDeferred<SacpFrame>()
            val premature = CompletableDeferred<SacpFrame>()
            val transport = object : ByteTransport {
                override fun read(buffer: ByteArray): Int {
                    val bytes = incoming.take()
                    if (bytes.isEmpty()) return -1
                    bytes.copyInto(buffer); return bytes.size
                }
                override fun write(bytes: ByteArray) {
                    if (bytes.contentEquals(byteArrayOf(9))) { entered.countDown(); release.await() }
                    else sent.complete(SacpStreamDecoder().feed(bytes).single())
                }
                override fun close() { release.countDown(); incoming.offer(byteArrayOf()) }
            }
            val channel = SacpConnection(transport)
            val reader = launch(Dispatchers.Default) { channel.run(onFrame = { premature.complete(it) }) { awaitCancellation() } }
            val blocker = launch { channel.send(byteArrayOf(9)) }
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(2, TimeUnit.SECONDS) })
                val request = async(start = CoroutineStart.UNDISPATCHED) { channel.request(1, 0x21, byteArrayOf()) }
                val stale = SacpFrame(2, 1, 1, 0, 1, 0x21, byteArrayOf(99))
                incoming.put(SacpCodec.encode(stale))
                premature.await() // Reader has processed the matching identity while the writer is still occupied.
                release.countDown(); blocker.join()
                assertEquals(stale.sequence, sent.await().sequence)
                incoming.put(SacpCodec.encode(stale.copy(payload = byteArrayOf(7))))
                assertArrayEquals(byteArrayOf(7), request.await())
            } finally { release.countDown(); blocker.cancelAndJoin(); channel.shutdown(reader) }
        }
    }

    @Test fun `revoked or cancelled queued typed requests preserve the controller link`() = runBlocking {
        for (cancel in listOf(false, true)) withTimeout(5000) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val written = LinkedBlockingQueue<ByteArray>()
            val authorized = AtomicBoolean(true)
            val checked = AtomicBoolean()
            val closed = AtomicBoolean()
            val transport = object : ByteTransport {
                override fun read(buffer: ByteArray): Int = error("No reader needed")
                override fun write(bytes: ByteArray) {
                    check(!closed.get())
                    if (bytes.contentEquals(byteArrayOf(9))) {
                        entered.countDown()
                        check(release.await(3, TimeUnit.SECONDS))
                    }
                    written.put(bytes)
                }
                override fun close() { closed.set(true); release.countDown() }
            }
            val channel = SacpConnection(transport)
            val writing = launch { channel.send(byteArrayOf(9)) }
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
                val queued = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { channel.request(1, 0x21, byteArrayOf()) {
                        checked.set(true)
                        check(authorized.get()) { "Authorization revoked" }
                    } }
                }
                assertFalse(checked.get())
                authorized.set(false)
                if (cancel) {
                    queued.cancelAndJoin()
                    assertFalse(closed.get())
                }
                release.countDown()
                writing.join()
                if (!cancel) {
                    assertTrue(queued.await().exceptionOrNull() is IllegalStateException)
                    assertTrue(checked.get())
                } else assertFalse(checked.get())
                assertFalse(closed.get())
                assertEquals(1, written.size)
                assertArrayEquals(byteArrayOf(9), written.single())
                channel.send(byteArrayOf(8))
                assertArrayEquals(byteArrayOf(8), written.last())
            } finally { release.countDown(); writing.cancelAndJoin(); channel.close() }
        }
    }

    @Test fun `cancelling a dispatched typed request closes blocked writes and response waits`() = runBlocking {
        for (blockedWrite in listOf(true, false)) withTimeout(5000) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val closed = AtomicBoolean()
            val transport = object : ByteTransport {
                override fun read(buffer: ByteArray): Int = error("No reader needed")
                override fun write(bytes: ByteArray) {
                    entered.countDown()
                    if (blockedWrite) release.await()
                }
                override fun close() { closed.set(true); release.countDown() }
            }
            val channel = SacpConnection(transport,
                ioDispatcher = if (blockedWrite) Dispatchers.IO else Dispatchers.Unconfined)
            val request = launch(start = CoroutineStart.UNDISPATCHED) { channel.request(1, 0x21, byteArrayOf()) }
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
                request.cancelAndJoin()
                assertTrue(closed.get())
            } finally { release.countDown(); request.cancelAndJoin(); channel.close() }
        }
    }

    @Test fun `cancelling a queued write preserves the link but cancelling a blocked write closes it`() = runBlocking {
        for (queued in listOf(true, false)) withTimeout(5000) {
            val entered = CountDownLatch(1)
            val released = CountDownLatch(1)
            val closed = AtomicBoolean()
            val transport = object : ByteTransport {
                override fun read(buffer: ByteArray): Int = error("No reader needed")
                override fun write(bytes: ByteArray) {
                    entered.countDown()
                    released.await()
                }
                override fun close() { closed.set(true); released.countDown() }
            }
            val channel = SacpConnection(transport)
            val writing = launch { channel.forwardRemote(SacpFrame(1, 0, 0, 1, 1, 0x21, byteArrayOf())) {} }
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
                if (queued) {
                    val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
                        channel.forwardRemote(SacpFrame(1, 0, 0, 2, 1, 0x21, byteArrayOf())) {
                            error("Cancelled queued write reached dispatch")
                        }
                    }
                    waiting.cancelAndJoin()
                    assertFalse(closed.get())
                    released.countDown()
                    writing.join()
                    assertFalse(closed.get())
                } else {
                    writing.cancelAndJoin()
                    assertTrue(closed.get())
                }
            } finally { released.countDown(); writing.cancelAndJoin(); channel.close() }
        }
    }

    @Test fun `remote controller frames preserve identity and cannot satisfy a local request`() = runBlocking {
        val incoming = LinkedBlockingQueue<ByteArray>()
        val written = LinkedBlockingQueue<ByteArray>()
        val remote = ChannelFrames()
        val local = ChannelFrames()
        val closed = AtomicBoolean()
        val transport = object : ByteTransport {
            override fun read(buffer: ByteArray): Int {
                val bytes = incoming.take()
                if (bytes.isEmpty()) return -1
                bytes.copyInto(buffer)
                return bytes.size
            }
            override fun write(bytes: ByteArray) { written.put(bytes) }
            override fun close() { if (closed.compareAndSet(false, true)) incoming.put(byteArrayOf()) }
        }
        val channel = SacpConnection(transport)
        val owner = launch(Dispatchers.Default) {
            channel.run(onFrame = local::accept, onRemoteFrame = remote::accept) { awaitCancellation() }
        }
        val request = async { channel.request(1, 0x21, byteArrayOf()) }
        try {
            val sent = withContext(Dispatchers.IO) { written.poll(3, TimeUnit.SECONDS) }
            val app = SacpStreamDecoder().feed(checkNotNull(sent)).single()
            for (attribute in listOf(0, 1)) {
                val frame = SacpFrame(0, 1, attribute, app.sequence, app.commandSet, app.commandId,
                    byteArrayOf(0, 42))
                incoming.put(SacpCodec.encode(frame))
                val forwarded = withTimeout(3000) { remote.next() }
                assertArrayEquals(SacpCodec.encode(frame), SacpCodec.encode(forwarded))
                assertFalse(request.isCompleted)
            }
            incoming.put(SacpCodec.encode(app.copy(receiverId = 2, senderId = 1,
                attribute = 1, payload = byteArrayOf(0, 7))))
            assertArrayEquals(byteArrayOf(0, 7), withTimeout(3000) { request.await() })
            assertFalse(local.hasFrames())
            for (attribute in listOf(0, 1)) {
                val frame = SacpFrame(1, 0, attribute, 65535, 0xac, 0xa0, byteArrayOf(3, 8))
                channel.forwardRemote(frame) {}
                assertArrayEquals(SacpCodec.encode(frame), written.poll(3, TimeUnit.SECONDS))
            }
            val oversized = SacpFrame(1, 0, 0, 0, 1, 0x21, ByteArray(1010))
            var admitted = false
            val rejected = runCatching { channel.forwardRemote(oversized) { admitted = true } }
            assertTrue(rejected.exceptionOrNull() is IllegalArgumentException)
            assertFalse(admitted)
            assertTrue(written.isEmpty())
        } finally { request.cancel(); channel.shutdown(owner) }
    }

    @Test fun `remote authorization is checked after the shared writer becomes available`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val written = LinkedBlockingQueue<ByteArray>()
        val authorized = AtomicBoolean(true)
        val transport = object : ByteTransport {
            override fun read(buffer: ByteArray): Int = error("No reader needed")
            override fun write(bytes: ByteArray) {
                if (bytes.contentEquals(byteArrayOf(9))) {
                    started.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                written.put(bytes)
            }
            override fun close() { release.countDown() }
        }
        val channel = SacpConnection(transport)
        val first = launch { channel.send(byteArrayOf(9)) }
        try {
            assertTrue(withContext(Dispatchers.IO) { started.await(3, TimeUnit.SECONDS) })
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { channel.forwardRemote(SacpFrame(1, 0, 0, 7, 1, 0x21, byteArrayOf())) {
                    check(authorized.get()) { "Authorization revoked" }
                } }
            }
            authorized.set(false)
            release.countDown()
            first.join()
            assertTrue(withTimeout(3000) { queued.await() }.exceptionOrNull() is IllegalStateException)
            assertEquals(1, written.size)
            assertArrayEquals(byteArrayOf(9), written.single())
        } finally { release.countDown(); first.cancelAndJoin(); channel.close() }
    }

    private class ChannelFrames {
        private val frames = kotlinx.coroutines.channels.Channel<SacpFrame>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        fun accept(frame: SacpFrame) { check(frames.trySend(frame).isSuccess) }
        suspend fun next() = frames.receive()
        fun hasFrames() = frames.tryReceive().isSuccess
    }

    @Test fun `subscription reports cannot satisfy a colliding app request`() = runBlocking {
        for ((set, id) in listOf(0x10 to 0xa0, 0x14 to 0xa0, 0x10 to 0xa3)) {
            val incoming = LinkedBlockingQueue<ByteArray>()
            val written = CompletableDeferred<SacpFrame>()
            val observed = CompletableDeferred<SacpFrame>()
            val closed = AtomicBoolean()
            val transport = object : ByteTransport {
                override fun read(buffer: ByteArray): Int {
                    val bytes = incoming.take()
                    if (bytes.isEmpty()) return -1
                    bytes.copyInto(buffer)
                    return bytes.size
                }
                override fun write(bytes: ByteArray) { written.complete(SacpStreamDecoder().feed(bytes).single()) }
                override fun close() { if (closed.compareAndSet(false, true)) incoming.put(byteArrayOf()) }
            }
            val channel = SacpConnection(transport)
            val owner = launch(Dispatchers.Default) {
                channel.run(onFrame = { observed.complete(it) }) { awaitCancellation() }
            }
            val request = async { runCatching { channel.request(set, id, byteArrayOf()) } }
            try {
                val sent = withTimeout(3000) { written.await() }
                val report = SacpFrame(2, 1, 1, sent.sequence, set, id, byteArrayOf(0))
                incoming.put(SacpCodec.encode(report))
                assertEquals(report.sequence, withTimeout(3000) { observed.await() }.sequence)
                assertFalse(request.isCompleted)
            } finally {
                channel.shutdown(owner)
                withTimeout(3000) { request.await() }
            }
            assertTrue(closed.get())
        }
    }

    @Test fun `ordinary response and independently sequenced reports use separate routes`() = runBlocking {
        val incoming = LinkedBlockingQueue<ByteArray>()
        val observed = CopyOnWriteArrayList<Pair<Int, Int>>()
        val reservedSequence = AtomicReference<Int?>(null)
        val closed = AtomicBoolean()
        val transport = object : ByteTransport {
            override fun read(buffer: ByteArray): Int {
                val bytes = incoming.take()
                if (bytes.isEmpty()) return -1
                bytes.copyInto(buffer)
                return bytes.size
            }
            override fun write(bytes: ByteArray) {
                val request = SacpStreamDecoder().feed(bytes).single()
                assertEquals(request.sequence, reservedSequence.get())
                for ((set, id) in listOf(0x14 to 0xa0, 0x10 to 0xa3))
                    incoming.put(SacpCodec.encode(SacpFrame(2, 1, 1, request.sequence, set, id, byteArrayOf(0))))
                incoming.put(SacpCodec.encode(SacpFrame(2, 1, 1, request.sequence, request.commandSet, request.commandId, byteArrayOf(0, 7))))
            }
            override fun close() { if (closed.compareAndSet(false, true)) incoming.put(byteArrayOf()) }
        }
        val channel = SacpConnection(transport)
        val owner = launch(Dispatchers.Default) {
            channel.run(onFrame = { observed += it.commandSet to it.commandId }) { awaitCancellation() }
        }
        try {
            assertArrayEquals(byteArrayOf(0, 7), withTimeout(3000) { channel.request(1, 0, byteArrayOf()) { reservedSequence.set(it) } })
            assertEquals(listOf(0x14 to 0xa0, 0x10 to 0xa3), observed)
        } finally { channel.shutdown(owner) }
    }
}
