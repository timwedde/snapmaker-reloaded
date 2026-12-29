package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Borrows the existing controller reader. Neither direction can block that reader or grow an unbounded queue. */
internal class RemoteControllerBridge private constructor(scope: CoroutineScope, socket: Socket,
    private val connection: RemoteTcpConnection, private val authorized: () -> Unit,
    private val actions: RemoteControllerActions?) {
    // Bound frame slots by the socket's actual OS buffer budgets, using the native maximum frame size.
    private val toController = Channel<SacpFrame>(maxOf(1, socket.receiveBufferSize / SacpCodec.MAX_FRAME_SIZE))
    private val toRemote = Channel<SacpFrame>(maxOf(1, socket.sendBufferSize / SacpCodec.MAX_FRAME_SIZE))
    private val workers = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + workers + Dispatchers.IO)
    private val active = AtomicBoolean(true)
    private val failure = AtomicReference<Throwable?>(null)
    private val closure = Mutex()
    private var access: ControllerSession.RemoteAccess? = null
    private var closed = false

    private fun guard() {
        workers.ensureActive()
        check(active.get()) { "Remote controller route is closed" }
        authorized()
        actions?.checkAccess()
    }

    fun forward(frame: SacpFrame) {
        guard()
        require(frame.receiverId == 1 && frame.senderId == 0 && frame.payload.size <= SacpCodec.MAX_FRAME_SIZE - 15)
        if (!toController.trySend(frame).isSuccess) fail(IllegalStateException("Remote controller input exceeded the socket buffer budget"))
    }

    private fun deliver(frame: SacpFrame) {
        if (!active.get()) return
        try { actions?.observe(frame) } catch (cause: Exception) { fail(cause); return }
        if (!toRemote.trySend(frame).isSuccess) fail(IllegalStateException("Remote client is not consuming controller output"))
    }

    private fun fail(cause: Throwable) {
        failure.compareAndSet(null, cause)
        stop()
    }

    private fun stop() {
        active.set(false)
        try { connection.close() }
        catch (cause: Exception) { failure.compareAndSet(null, cause) }
        finally { workers.cancel() }
    }

    private fun pump(block: suspend () -> Unit) = work.launch {
        try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (cause: Exception) { fail(cause) }
    }

    suspend fun close() = closure.withLock {
        if (closed) return@withLock
        withContext(NonCancellable) {
            try {
                try { stop() } finally {
                    try { workers.join() } finally {
                        try { actions?.disconnected() } finally { access?.close() }
                    }
                }
            } finally {
                toController.cancel(); toRemote.cancel(); closed = true
            }
        }
        failure.get()?.let { throw it }
    }

    companion object {
        suspend fun attach(scope: CoroutineScope, socket: Socket, connection: RemoteTcpConnection,
            controller: ControllerSession, authorized: () -> Unit,
            actions: RemoteControllerActions? = null): RemoteControllerBridge {
            scope.coroutineContext.ensureActive()
            authorized()
            val bridge = RemoteControllerBridge(scope, socket, connection, authorized, actions)
            try {
                bridge.access = controller.attachRemote(bridge::deliver) { reason ->
                    if (bridge.active.get()) bridge.fail(IllegalStateException(reason))
                }
                bridge.guard()
                bridge.pump { for (frame in bridge.toController) {
                    val caller = currentCoroutineContext()
                    if (actions?.allows(frame) == false) {
                        if (frame.attribute == 0) connection.forwardController(frame.copy(receiverId = 0, senderId = 1,
                            attribute = 1, payload = byteArrayOf(201.toByte())), bridge::guard)
                        continue
                    }
                    val action = actions?.prepare(frame) { caller.ensureActive(); bridge.guard() }
                    if (action?.duplicate == true) {
                        action.cachedReply?.let { connection.forwardController(it, bridge::guard) }
                    } else try {
                        bridge.access!!.forward(frame) { bridge.guard(); action?.beforeSend() }
                    } catch (cause: Throwable) { action?.failed(cause); throw cause }
                } }
                bridge.pump { for (frame in bridge.toRemote) connection.forwardController(frame, bridge::guard) }
                return bridge
            } catch (cause: Throwable) {
                try { bridge.close() } catch (cleanup: Throwable) { if (cleanup !== cause) cause.addSuppressed(cleanup) }
                throw cause
            }
        }
    }
}
