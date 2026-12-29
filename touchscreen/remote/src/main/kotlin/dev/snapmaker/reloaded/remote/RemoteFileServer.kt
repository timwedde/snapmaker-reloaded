package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.control.ControllerSession
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import kotlinx.coroutines.*

/** Explicit single-client Luban server borrowing an optional retained controller/print owner.
 * Binding alone does not enable discovery; controller forwarding attaches only after approval.
 * A candidate owns the slot from accept through endpoint cleanup, including approval time.
 * Lifecycle callbacks must return promptly; opened/closed run under the client-slot lock.
 */
suspend fun serveRemoteFileServer(bind: InetSocketAddress, authorization: RemoteAuthorization, stagingRoot: Path,
    approve: suspend (RemoteClientName) -> Boolean,
    publish: (VerifiedRemoteFile, checkActive: () -> Unit) -> Unit,
    onBound: (InetSocketAddress) -> Unit = {}, onClientOpened: (Socket) -> Unit = {},
    onClientClosed: (Socket, Exception?) -> Unit = { _, _ -> },
    onAuthorized: (Socket, RemoteClientName) -> Unit = { _, _ -> },
    controller: (suspend () -> ControllerSession)? = null, print: RemotePrintActions? = null,
    controllerActions: RemoteControllerActions? = null, laser: RemoteLaserActions? = null) = withContext(Dispatchers.IO) {
    require(bind.address is Inet4Address) { "Remote server requires a resolved IPv4 bind address" }
    ServerSocket().use { listener ->
        coroutineScope {
            class Client(val socket: Socket) { var job: Job? = null }
            val lock = Any()
            var current: Client? = null
            fun closeSockets() {
                val client = synchronized(lock) { current?.socket }
                try { listener.close() } finally { client?.close() }
            }
            val closer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { closeSockets() }
            }
            try {
                try { listener.bind(bind) }
                catch (failure: java.net.BindException) {
                    throw java.net.BindException("TCP remote control port ${bind.port}: ${failure.message}").apply { initCause(failure) }
                }
                onBound(listener.localSocketAddress as InetSocketAddress)
                while (true) {
                    ensureActive()
                    val socket = listener.accept()
                    try {
                        ensureActive()
                        val client = synchronized(lock) {
                            if (current != null) null else Client(socket).also { current = it; onClientOpened(socket) }
                        }
                        if (client == null) { socket.close(); continue }
                        val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                            var error: Exception? = null
                            try {
                                socket.keepAlive = true
                                serveRemoteConnection(socket, authorization, stagingRoot, approve,
                                    controller = controller, print = print, controllerActions = controllerActions, laser = laser,
                                    onAuthorized = { onAuthorized(socket, it) }, publish = publish)
                            } catch (failure: Exception) {
                                ensureActive()
                                error = failure
                            } finally {
                                try { socket.close() } finally {
                                    synchronized(lock) {
                                        if (current === client) current = null
                                        onClientClosed(socket, error)
                                    }
                                }
                            }
                        }
                        synchronized(lock) { client.job = job }
                        job.start()
                    } catch (failure: Throwable) { socket.close(); throw failure }
                }
            } catch (failure: Exception) {
                ensureActive()
                throw failure
            } finally {
                try { closeSockets() } finally {
                    withContext(NonCancellable) {
                        synchronized(lock) { current?.job }?.cancelAndJoin()
                        closer.cancelAndJoin()
                    }
                }
            }
        }
    }
}
