package dev.snapmaker.reloaded.touchscreen.remote

import android.content.Context
import androidx.core.text.htmlEncode
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.settings.MachineName
import dev.snapmaker.reloaded.jobs.WorkType
import java.nio.file.Files
import androidx.compose.runtime.Immutable
import dev.snapmaker.reloaded.remote.*
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.touchscreen.jobs.StoredJob
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Immutable
data class RemoteServerState(val settings: RemoteSettings? = null, val address: InetSocketAddress? = null,
    val busy: Boolean = false, val hasClient: Boolean = false, val client: RemoteClientName? = null, val safeMode: Boolean = false,
    val orcaPort: Int? = null, val lastImported: StoredJob? = null, val error: String? = null, val clientError: String? = null)

/** Service-owned network lifetime, independent of controller ownership. */
class RemoteServerOwner(context: Context, private val scope: CoroutineScope, private val bind: InetSocketAddress,
    private val foreground: (Boolean) -> Unit, private val published: (StoredJob) -> Unit = {}) {
    private val app = context.applicationContext as ArtisanApplication
    private val settings = RemoteSettingsStore(context.filesDir.toPath().resolve("remote/settings"))
    private val trust = FileRemoteTrustStore(context.filesDir.toPath().resolve("remote/trusted-clients"))
    private val staging = context.cacheDir.toPath().resolve("remote-uploads")
    private val publisher = RemoteJobPublisher(context)
    val approvals = RemoteApprovalBroker()
    private val mutableState = MutableStateFlow(RemoteServerState())
    val state = mutableState.asStateFlow()
    private val lifecycle = Mutex()
    private val lock = Any()
    private val client = MutableStateFlow<Socket?>(null)
    private var authorization: RemoteAuthorization? = null
    private var server: Job? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { withContext(NonCancellable) { stop() } }
        }
    }

    suspend fun start(controller: (suspend () -> ControllerSession)? = null, print: RetainedRemotePrint? = null,
        laser: RemoteLaserActions? = null,
        discoveryBind: InetSocketAddress? = null,
        orcaPort: Int? = null,
        advertisement: () -> RemoteAdvertisement? = { null }): InetSocketAddress = lifecycle.withLock {
        check(scope.isActive)
        check(server == null || server!!.isCompleted) { "Remote server is already running or stopping" }
        mutableState.update { it.copy(busy = true, error = null) }
        val ready = CompletableDeferred<InetSocketAddress>()
        try {
            val configured = withContext(Dispatchers.IO) { settings.read() }
            mutableState.update { it.copy(settings = configured) }
            val access = RemoteAuthorization(trust, configured.enabled, configured.verification)
            synchronized(lock) { authorization = access }
            val running = scope.launch(start = CoroutineStart.LAZY) {
                var promoted = false
                try {
                    foreground(true); promoted = true
                    coroutineScope {
                        if (orcaPort != null && print != null) launch {
                            try {
                                runOrca(print, InetSocketAddress(bind.address, orcaPort))
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                mutableState.update { it.copy(error = "Orca HTTP: ${failure.message}") }
                            }
                        }
                        discoveryBind?.let { udp ->
                            val bound = CompletableDeferred<Unit>()
                            launch { serveRemoteDiscovery(udp, { advertisement().takeIf { state.value.address != null } },
                                onBound = { bound.complete(Unit) }) }
                            bound.await()
                        }
                        serveRemoteFileServer(bind, access, staging, approvals::approve,
                            controller = controller, print = print, controllerActions = print, laser = laser,
                            publish = { file, guard ->
                                val job = publisher.publish(file, guard)
                                notifyImported(job)
                            }, onBound = { address ->
                                mutableState.update { it.copy(address = address, busy = false) }
                                ready.complete(address)
                            }, onClientOpened = { socket -> synchronized(lock) {
                                client.value = socket
                                mutableState.update { it.copy(hasClient = true, client = null, clientError = null) }
                            } }, onClientClosed = { socket, failure -> synchronized(lock) {
                                if (client.value === socket) {
                                    mutableState.update { it.copy(hasClient = false, client = null, clientError = failure?.message) }
                                    client.value = null
                                }
                            } }, onAuthorized = { socket, name -> synchronized(lock) {
                                if (client.value === socket) mutableState.update { it.copy(client = name, safeMode = it.settings?.safeMode == true) }
                            } })
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    mutableState.update { it.copy(error = failure.message ?: "Remote server failed") }
                    ready.completeExceptionally(failure)
                } finally {
                    synchronized(lock) { authorization = null; client.value = null }
                    try { if (promoted) foreground(false) } finally {
                        mutableState.update { it.copy(address = null, orcaPort = null, hasClient = false, client = null, busy = false) }
                    }
                }
            }
            server = running
            running.invokeOnCompletion { cause -> ready.completeExceptionally(cause ?: IllegalStateException("Remote server stopped before binding")) }
            running.start()
            ready.await()
        } catch (failure: Throwable) {
            withContext(NonCancellable) { server?.cancelAndJoin() }
            server = null
            synchronized(lock) { authorization = null }
            mutableState.update { it.copy(busy = false, error = if (failure is CancellationException) it.error else failure.message) }
            throw failure
        }
    }

    private fun notifyImported(job: StoredJob) {
        mutableState.update { it.copy(lastImported = job) }
        published(job)
    }

    private suspend fun runOrca(backend: RetainedRemotePrint, address: InetSocketAddress) {
        fun enabled() = state.value.address != null && state.value.settings?.enabled == true
        serveOrca(address, staging, ::enabled, devicePage = {
            val name = MachineName.read(app).htmlEncode()
            val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName
            """<!doctype html><meta charset="utf-8"><title>$name</title><h1>$name</h1>
                <p>Snapmaker Artisan A400 · Touchscreen $version</p>"""
        }, onBound = { port -> mutableState.update { it.copy(orcaPort = port) } }) { name, path, start ->
            val caller = currentCoroutineContext()
            fun guard() {
                caller.ensureActive()
                check(enabled() && app.emergency.state.value.observation == null)
                if (start) check(state.value.client == null)
                backend.checkOrcaAccess(start)
            }
            guard()
            require(WorkType.fromFileName(name) == WorkType.FDM)
            if (start) backend.requireAvailable()
            val job = withContext(Dispatchers.IO) {
                app.jobImporter.import(name, { Files.newInputStream(path) }, ::guard)
            }
            notifyImported(job)
            if (start) {
                guard()
                backend.startImported(job, ::guard)
            }
        }
    }

    suspend fun configure(value: RemoteSettings) = lifecycle.withLock {
        check(scope.isActive)
        mutableState.update { it.copy(busy = true, error = null) }
        try {
            // Once persistence starts, cancellation must not leave the live policy behind it.
            withContext(NonCancellable + Dispatchers.IO) {
                settings.write(value)
                synchronized(lock) { authorization }?.configure(value.enabled, value.verification)
                mutableState.update { it.copy(settings = value) }
            }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(error = failure.message ?: "Remote settings failed") }
            throw failure
        } finally { mutableState.update { it.copy(busy = false) } }
    }

    suspend fun disconnectClient() = lifecycle.withLock { closeClient() }
    private suspend fun closeClient() {
        val socket = synchronized(lock) { client.value } ?: return
        withContext(Dispatchers.IO) { socket.close() }
        client.first { it !== socket }
    }

    suspend fun stop() = lifecycle.withLock {
        mutableState.update { it.copy(busy = true) }
        try { withContext(NonCancellable) { server?.cancelAndJoin() }; server = null }
        finally { mutableState.update { it.copy(busy = false) } }
    }
}
