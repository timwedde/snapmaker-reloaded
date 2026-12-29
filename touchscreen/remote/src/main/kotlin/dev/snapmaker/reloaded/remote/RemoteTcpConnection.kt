package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import java.io.Closeable
import java.io.EOFException
import java.net.Socket
import java.util.BitSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Stock screen2 / Luban0 TCP framing, with an optional controller1 route.
 * No authentication, controller ownership, retries or listener. Both reader callbacks must return promptly.
 */
class RemoteTcpConnection(private val socket: Socket) : Closeable {
    private class Pending(val set: Int, val id: Int) {
        val response = CompletableDeferred<ByteArray>()
        var sent = false
    }
    private val lock = Any()
    private val writer = Mutex()
    private val pending = mutableMapOf<Int, Pending>()
    private val cancelledSequences = BitSet(65536)
    private var sequence = 0
    private var running = false
    private var closed = false

    suspend fun <T> run(onRequest: (SacpFrame) -> Unit, onControllerFrame: (SacpFrame) -> Unit = {},
        block: suspend RemoteTcpConnection.() -> T): T = coroutineScope {
        synchronized(lock) { check(!running && !closed); running = true }
        val closer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { close() }
        }
        val reader = launch(Dispatchers.IO) {
            val decoder = SacpStreamDecoder(SacpCodec.WIRE_MAX_FRAME_SIZE)
            val buffer = ByteArray(8192)
            val input = socket.getInputStream()
            try {
                while (isActive) {
                    val count = input.read(buffer)
                    if (count < 0) throw EOFException("Remote client disconnected")
                    decoder.feed(buffer, 0, count) { frame ->
                        ensureActive()
                        // A normal reader return leaves the session block waiting for a peer that is gone.
                        if (synchronized(lock) { closed }) throw EOFException("Remote connection closed")
                        if (frame.senderId != 0) return@feed
                        if (frame.receiverId == 1) { onControllerFrame(frame); return@feed }
                        if (frame.receiverId != 2) return@feed
                        when (frame.attribute) {
                            0 -> onRequest(frame)
                            1 -> synchronized(lock) {
                                pending[frame.sequence]?.takeIf { it.sent && it.set == frame.commandSet && it.id == frame.commandId }
                                    ?.response?.complete(frame.payload)
                            }
                        }
                    }
                }
            } catch (failure: Exception) { ensureActive(); throw failure }
        }
        try { block() }
        finally {
            reader.cancel()
            close()
            withContext(NonCancellable) { reader.join(); closer.cancelAndJoin() }
        }
    }

    suspend fun request(set: Int, id: Int, payload: ByteArray, beforeSend: () -> Unit = {}): ByteArray {
        val entry = Pending(set, id)
        val number = synchronized(lock) {
            check(running && !closed)
            val free = (0..65535).firstOrNull {
                val candidate = (sequence + it) and 65535
                candidate !in pending && !cancelledSequences[candidate]
            }?.let { (sequence + it) and 65535 } ?: error("Remote sequence space exhausted; reconnect")
            sequence = (free + 1) and 65535
            pending[free] = entry
            free
        }
        var received = false
        try {
            send(SacpFrame(0, 2, 0, number, set, id, payload)) {
                beforeSend()
                synchronized(lock) { check(!closed); entry.sent = true }
            }
            return entry.response.await().also { received = true }
        } finally {
            synchronized(lock) {
                pending.remove(number)
                if (entry.sent && !received) cancelledSequences.set(number)
            }
            entry.response.cancel()
        }
    }

    suspend fun reply(request: SacpFrame, payload: ByteArray, beforeSend: () -> Unit = {}) {
        require(request.receiverId == 2 && request.senderId == 0 && request.attribute == 0)
        send(request.copy(receiverId = 0, senderId = 2, attribute = 1, payload = payload), beforeSend)
    }

    /** Preserve the controller's destination, sequence and attribute; never enter screen RPC correlation.
     * The caller owns controller admission and must recheck remote authorization in beforeSend.
     */
    suspend fun forwardController(frame: SacpFrame, beforeSend: () -> Unit) {
        require(frame.receiverId == 0 && frame.senderId == 1)
        send(frame, beforeSend)
    }

    private suspend fun send(frame: SacpFrame, beforeSend: () -> Unit) {
        val bytes = SacpCodec.encode(frame, SacpCodec.WIRE_MAX_FRAME_SIZE)
        writer.withLock {
            currentCoroutineContext().ensureActive()
            synchronized(lock) { check(running && !closed) }
            beforeSend()
            val writing = AtomicBoolean(true)
            val closeJob = AtomicReference<Job?>(null)
            var ioJob: Job? = null
            var completed = false
            try {
                suspendCancellableCoroutine<Unit> { cont ->
                    cont.invokeOnCancellation {
                        if (writing.getAndSet(false)) {
                            closeJob.set(CoroutineScope(Dispatchers.Default).launch { close() })
                        }
                    }
                    if (!cont.isActive) return@suspendCancellableCoroutine
                    ioJob = CoroutineScope(Dispatchers.IO).launch {
                        try {
                            socket.getOutputStream().write(bytes)
                            writing.set(false)
                            completed = true
                            cont.resume(Unit)
                        } catch (failure: Throwable) {
                            if (writing.getAndSet(false) || failure !is CancellationException) close()
                            if (cont.isActive) cont.resumeWithException(failure)
                        }
                    }
                }
            } finally {
                if (!completed) {
                    ioJob?.cancel()
                    withContext(NonCancellable) {
                        closeJob.get()?.join()
                        ioJob?.join()
                    }
                }
            }
        }
    }

    override fun close() {
        val waiting = synchronized(lock) {
            if (closed) return
            closed = true
            pending.values.toList().also { pending.clear() }
        }
        try { socket.close() } finally { waiting.forEach { it.response.completeExceptionally(EOFException("Remote connection closed")) } }
    }
}
