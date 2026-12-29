package dev.snapmaker.reloaded.machine

import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import dev.snapmaker.reloaded.protocol.isSubscriptionReport
import java.io.EOFException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One stream, one reader and one outstanding app request. Owners handle unsolicited frames. */
class SacpConnection(
    private val transport: ByteTransport,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onRequestTiming: ((RequestTiming) -> Unit)? = null,
    private val requestTimeoutMs: Long = REQUEST_TIMEOUT_MS,
) {
    private data class PendingReply(val sequence: Int, val set: Int, val id: Int, val timing: RequestTiming?,
        val onReply: ((ByteArray) -> Unit)?,
        val response: CompletableDeferred<ByteArray> = CompletableDeferred(), val dispatched: AtomicBoolean = AtomicBoolean())
    private val pending = AtomicReference<PendingReply?>(null)
    private val requests = Mutex()
    private val writes = Mutex()
    private var sequence = 0
    @Volatile var requestExpired = false
        private set

    suspend fun run(onFrame: suspend (SacpFrame) -> Unit,
        onRemoteFrame: (SacpFrame) -> Unit = {}, block: suspend () -> Unit) = coroutineScope {
        val reader = launch(ioDispatcher, start = CoroutineStart.LAZY) {
            val decoder = SacpStreamDecoder()
            val buffer = ByteArray(1024)
            try {
                while (isActive) {
                    val count = transport.read(buffer)
                    if (count < 0) throw EOFException("Controller disconnected")
                    if (count == 0) { yield(); continue }
                    val readEnd = if (onRequestTiming != null) System.nanoTime() else 0L
                    val frames = decoder.feed(buffer, 0, count)
                    val decodeEnd = if (onRequestTiming != null) System.nanoTime() else 0L
                    for (frame in frames) {
                        // Stock ScreenProxy preserves Luban's separate controller client identity.
                        // Enqueue promptly: the sole UART reader also serves local requests.
                        if (frame.receiverId == 0 && frame.senderId == 1) {
                            onRemoteFrame(frame)
                            continue
                        }
                        if (frame.receiverId != 2 || frame.senderId != 1) continue
                        val report = isSubscriptionReport(frame)
                        val reply = pending.get()?.takeIf { it.dispatched.get() && frame.attribute == 1 && !report &&
                            it.sequence == frame.sequence && it.set == frame.commandSet && it.id == frame.commandId }
                        if (reply != null) {
                            reply.timing?.let {
                                it.readEnd = readEnd; it.decodeStart = readEnd; it.decodeEnd = decodeEnd
                                it.responseBytes = frame.payload.size + 15
                                it.matched = System.nanoTime()
                            }
                            // Apply ordered snapshots before processing subsequent notifications.
                            if (!reply.response.isCompleted) reply.onReply?.invoke(frame.payload)
                            reply.response.complete(frame.payload)
                        } else onFrame(frame)
                    }
                }
            } catch (failure: Exception) {
                ensureActive()
                throw failure
            }
        }
        // A close can wake a blocked read with EOF immediately. Mark the reader cancelled
        // before closing, even if parent cancellation has not yet reached every child.
        // Keep this on an independent dispatcher in case all I/O workers are blocked.
        val closer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally {
                reader.cancel()
                close()
            }
        }
        reader.start()
        try { block() } finally {
            closer.cancel()
            shutdown(reader)
        }
    }

    suspend fun request(set: Int, id: Int, payload: ByteArray, onReply: ((ByteArray) -> Unit)? = null,
        beforeSend: (Int) -> Unit = {}): ByteArray {
        val timing = onRequestTiming?.let { RequestTiming(set, id) }
        try { return requests.withLock {
            timing?.locked = System.nanoTime()
            coroutineScope {
                val reply = PendingReply(sequence, set, id, timing, onReply)
                sequence = (sequence + 1) and 0xffff
                pending.set(reply)
                requestExpired = false
                val finished = AtomicBoolean(false)
                val completed = CompletableDeferred<Unit>()
                // Stock immediate-response window only; close also interrupts a native write.
                val deadline = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        if (withTimeoutOrNull(requestTimeoutMs) { completed.await() } == null) {
                            withContext(Dispatchers.Default) {
                                requestExpired = true
                                close(EOFException("Immediate controller response timed out (stock $requestTimeoutMs ms window)"))
                            }
                        }
                    } finally {
                        if (reply.dispatched.get() && !finished.get())
                            withContext(NonCancellable + Dispatchers.Default) { close() }
                    }
                }
                try {
                    val bytes = SacpCodec.encode(SacpFrame(1, 2, 0, reply.sequence, set, id, payload))
                    timing?.requestBytes = bytes.size
                    timing?.encoded = System.nanoTime()
                    writeInline(bytes, beforeSend = { beforeSend(reply.sequence) },
                        onDispatch = { reply.dispatched.set(true) }, timing = timing)
                    timing?.awaitStart = System.nanoTime()
                    reply.response.await().also { timing?.resumed = System.nanoTime(); finished.set(true) }
                } catch (failure: EOFException) {
                    // Cancellation closes the transport. Its EOF can reach the waiter
                    // before the cancellation signal does.
                    currentCoroutineContext().ensureActive()
                    throw failure
                } finally {
                    timing?.cleanupStart = System.nanoTime()
                    withContext(NonCancellable) {
                        if (finished.get()) completed.complete(Unit) else deadline.cancel()
                        deadline.join()
                    }
                    timing?.cleanupEnd = System.nanoTime()
                    pending.compareAndSet(reply, null)
                }
            }
        } } finally {
            if (timing != null && timing.resumed != 0L) {
                timing.end = System.nanoTime()
                onRequestTiming.invoke(timing)
            }
        }
    }

    /** The caller owns authorization and the shared controller lease. Recheck admission at write. */
    suspend fun forwardRemote(frame: SacpFrame, beforeSend: () -> Unit) {
        require(frame.receiverId == 1 && frame.senderId == 0)
        writeAbortable(SacpCodec.encode(frame), beforeSend)
    }

    suspend fun send(bytes: ByteArray) = writeAbortable(bytes, beforeSend = {})

    private suspend fun writeInline(bytes: ByteArray, beforeSend: () -> Unit, onDispatch: () -> Unit = {},
        timing: RequestTiming? = null) {
        writes.withLock {
            timing?.writeLocked = System.nanoTime()
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                beforeSend()
                onDispatch()
                timing?.writeStart = System.nanoTime()
                transport.write(bytes)
                timing?.writeEnd = System.nanoTime()
            }
            timing?.writeResumed = System.nanoTime()
        }
    }

    private suspend fun writeAbortable(bytes: ByteArray, beforeSend: () -> Unit) = coroutineScope {
        val state = AtomicReference(WriteState.QUEUED)
        val completed = CompletableDeferred<Unit>()
        val closer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try { completed.await() } finally {
                if (state.getAndSet(WriteState.FINISHED) == WriteState.WRITING)
                    withContext(NonCancellable + Dispatchers.Default) { close() }
            }
        }
        try {
            writes.withLock {
                withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    beforeSend()
                    check(state.compareAndSet(WriteState.QUEUED, WriteState.WRITING)) { "Write cancelled before dispatch" }
                    transport.write(bytes)
                    state.set(WriteState.FINISHED)
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (state.get() == WriteState.FINISHED) completed.complete(Unit) else closer.cancel()
                closer.join()
            }
        }
    }

    private enum class WriteState { QUEUED, WRITING, FINISHED }

    fun close(failure: Throwable = EOFException("Connection closed")) {
        pending.get()?.response?.completeExceptionally(failure)
        try { transport.close() } catch (_: Throwable) {}
    }

    suspend fun shutdown(owner: Job?) = withContext(NonCancellable) {
        owner?.cancel()
        withContext(Dispatchers.IO) { close() }
        owner?.join()
        Unit
    }

    companion object {
        const val REQUEST_TIMEOUT_MS = 2000L
    }
}
