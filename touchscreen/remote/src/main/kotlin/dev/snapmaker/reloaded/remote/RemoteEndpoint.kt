package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.SacpFrame

import dev.snapmaker.reloaded.control.ControllerSession
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

/** Stock screen endpoint on an accepted socket, with an optional borrowed controller. No acceptor or HTTP.
 * Approval is cancellable; publication runs on I/O and owns its destination transaction.
 */
suspend fun serveRemoteConnection(socket: Socket, authorization: RemoteAuthorization, stagingRoot: Path,
    approve: suspend (RemoteClientName) -> Boolean,
    controller: (suspend () -> ControllerSession)? = null,
    print: RemotePrintActions? = null,
    controllerActions: RemoteControllerActions? = null,
    laser: RemoteLaserActions? = null,
    onAuthorized: (RemoteClientName) -> Unit = {},
    publish: (VerifiedRemoteFile, checkActive: () -> Unit) -> Unit) {
    val connection = RemoteTcpConnection(socket)
    try {
        coroutineScope {
            val handlers = Job(coroutineContext[Job])
            val work = CoroutineScope(coroutineContext + handlers + Dispatchers.IO)
            val finished = CompletableDeferred<Unit>()
            val camera = laser?.let { RemoteLaserSession(it, connection) }
            val ledger = RemoteRequestLedger(buildSet {
                addAll(setOf(1 to 5, 1 to 1, 1 to 6, 0xb0 to 0, 0xb0 to 0x0b))
                if (camera != null) addAll(RemoteLaserSession.commands)
                if (print != null) { add(0xb0 to 8); add(0xb0 to 0x0a); add(0xac to 0x1a) }
            })
            val upload = RemoteUploadSession(authorization, connection)
            val transfer = AtomicReference<Job?>()
            val bridge = AtomicReference<RemoteControllerBridge?>()
            fun authorized() = check(authorization.isAuthorized(connection)) { "Remote connection is not authorized" }
            suspend fun respond(call: RemoteRequestLedger.Call, bytes: ByteArray) {
                ledger.complete(call, bytes)
                connection.reply(call.frame, bytes) {
                    val set = call.frame.commandSet
                    val id = call.frame.commandId
                    if (bytes.firstOrNull() == 0.toByte() && !(set == 1 && (id == 1 || id == 6))) authorized()
                }
            }
            suspend fun dispatch(call: RemoteRequestLedger.Call) {
                val cached = ledger.reply(call)
                if (cached != null) respond(call, cached)
                else when (call.frame.commandSet to call.frame.commandId) {
                    1 to 5 -> {
                        val admission = authorization.begin(connection, call.frame.payload)
                        var reply = when (admission) {
                            RemoteAdmission.Busy -> { finished.complete(Unit); return }
                            is RemoteAdmission.Reply -> admission
                            is RemoteAdmission.ApprovalRequired -> authorization.decide(admission.approval, approve(admission.approval.name))
                        }
                        if (reply.result == 0 && controller != null) {
                            try {
                                bridge.set(RemoteControllerBridge.attach(work, socket, connection, controller(), ::authorized,
                                    actions = controllerActions))
                            } catch (failure: Exception) {
                                currentCoroutineContext().ensureActive()
                                authorization.disconnected(connection)
                                reply = RemoteAdmission.Reply(200)
                            }
                        }
                        respond(call, reply.payload())
                        if (reply.result == 0) onAuthorized(checkNotNull(authorization.clientName(connection)))
                        if (reply.result != 0) finished.complete(Unit)
                    }
                    1 to 1 -> respond(call, byteArrayOf(0))
                    1 to 6 -> { respond(call, byteArrayOf(0)); finished.complete(Unit) }
                    in RemoteLaserSession.commands -> {
                        authorized()
                        val lifetime = currentCoroutineContext()
                        val guard = {
                            lifetime.ensureActive()
                            check(!socket.isClosed)
                            authorized()
                            controllerActions?.checkAccess()
                            Unit
                        }
                        checkNotNull(camera).handle(call.frame.commandId, call.frame.payload,
                            checkNotNull(authorization.clientName(connection)), guard) { respond(call, it) }
                    }
                    0xb0 to 0x0b -> { authorized(); respond(call, byteArrayOf(0)) }
                    0xac to 0x1a -> {
                        authorized()
                        if (!RemoteWire.validPrintMetadataRequest(call.frame.payload)) {
                            respond(call, byteArrayOf(6)); return
                        }
                        respond(call, RemoteWire.printMetadata(checkNotNull(print).metadata()))
                    }
                    0xb0 to 8, 0xb0 to 0x0a -> {
                        authorized()
                        val action = checkNotNull(print)
                        val lifetime = currentCoroutineContext()
                        val guard = { lifetime.ensureActive(); authorized() }
                        val result = if (call.frame.commandId == 8) {
                            val request = try { RemoteWire.decodeStartPrint(call.frame.payload) }
                            catch (_: IllegalArgumentException) { respond(call, byteArrayOf(6)); return }
                            action.start(request, guard)
                        } else action.resume(guard) // Stock ignores the resume request body.
                        require(result in 0..255)
                        respond(call, byteArrayOf(result.toByte()))
                    }
                    0xb0 to 0 -> {
                        authorized()
                        val descriptor = try { RemoteWire.decodeFile(call.frame.payload) }
                        catch (_: IllegalArgumentException) { respond(call, byteArrayOf(6)); return }
                        lateinit var task: Job
                        task = work.launch(start = CoroutineStart.LAZY) {
                            val success = try {
                                authorized()
                                Files.createDirectories(stagingRoot)
                                upload.receive(descriptor, stagingRoot.resolve(UUID.randomUUID().toString()), { index, guard ->
                                    RemoteWire.decodeChunkReply(connection.request(0xb0, 1,
                                        RemoteWire.requestChunk(descriptor.md5, index), guard))
                                }, publish)
                                true
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { false }
                            finally { transfer.compareAndSet(task, null) }
                            // Stock clears its transfer before sending the completion request.
                            authorized()
                            val receipt = connection.request(0xb0, 2, RemoteWire.transmissionResult(success), ::authorized)
                            check(receipt.contentEquals(byteArrayOf(0))) { "Remote client rejected transfer completion" }
                        }
                        if (!transfer.compareAndSet(null, task)) {
                            task.cancel()
                            respond(call, byteArrayOf(1))
                        } else {
                            try { respond(call, byteArrayOf(0)); task.start() }
                            catch (failure: Throwable) { transfer.compareAndSet(task, null); task.cancel(); throw failure }
                        }
                    }
                }
            }
            try {
                connection.run(onControllerFrame = { frame ->
                    authorized()
                    checkNotNull(bridge.get()) { "Controller forwarding is not attached" }.forward(frame)
                }, onRequest = { frame ->
                    val call = ledger.accept(frame)
                    if (call != null) work.launch {
                        try {
                            var activeCall: RemoteRequestLedger.Call = call
                            do {
                                coroutineScope { dispatch(activeCall) }
                                activeCall = ledger.next(activeCall) ?: break
                            } while (true)
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            throw IllegalStateException("Remote command ended without a result", cancelled)
                        }
                    }
                }) { finished.await() }
            } finally {
                try { connection.close() }
                finally { withContext(NonCancellable) {
                    try { handlers.cancelAndJoin() } finally { bridge.get()?.close() }
                } }
            }
        }
    } finally { try { connection.close() } finally { authorization.disconnected(connection) } }
}

/** Screen-owned Start, Resume and Luban file metadata, supplied by a retained print owner.
 * Return the final native result, never an immediate acceptance ACK. Throw if the outcome is unknown.
 * Recheck beforeSend at actual dispatch after preparation. Once dispatched, the print lifetime must
 * outlive this caller's cancellation/TCP disconnect; durable job/recovery state belongs to that owner.
 */
interface RemotePrintActions {
    suspend fun start(request: RemotePrintStart, beforeSend: () -> Unit): Int
    suspend fun resume(beforeSend: () -> Unit): Int
    /** Snapshot of the retained file owner. Empty filename/counts represent no selected print. */
    suspend fun metadata(): RemotePrintMetadata
}

/** Tracks controller-addressed job controls without changing their native peer identities. */
interface RemoteControllerActions {
    fun checkAccess()
    fun allows(frame: SacpFrame): Boolean
    suspend fun prepare(frame: SacpFrame, beforeSend: () -> Unit): RemoteForwardAction?
    fun observe(frame: SacpFrame)
    fun disconnected()
}

interface RemoteForwardAction {
    val duplicate: Boolean
    val cachedReply: SacpFrame?
    fun beforeSend()
    suspend fun failed(cause: Throwable)
}
