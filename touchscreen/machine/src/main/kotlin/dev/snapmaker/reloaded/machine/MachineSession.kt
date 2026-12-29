package dev.snapmaker.reloaded.machine

import dev.snapmaker.reloaded.protocol.*
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Blocking byte stream. close() must unblock read/write and be safe to call repeatedly. */
interface ByteTransport : Closeable {
    fun read(buffer: ByteArray): Int
    fun write(bytes: ByteArray)
}

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

data class DashboardSnapshot(
    val product: ProductInfo,
    val modules: List<ModuleInfo>,
    val coordinates: CoordinateInfo,
    val fdm: List<FdmStatus>,
    val beds: List<BedStatus>,
    val cnc: List<CncStatus> = emptyList(),
    val enclosures: List<EnclosureStatus> = emptyList(),
    val purifiers: List<PurifierStatus> = emptyList(),
    val laserLocks: Map<Int, LaserSafetyLock> = emptyMap(),
    val linear: List<LinearStatus> = emptyList(),
    val lasers: List<LaserStatus> = emptyList(),
    val laserSafety: List<LaserSafetyStatus> = emptyList(),
    val fireSensitivity: Map<Int, Int> = emptyMap(),
    val dryers: List<DryerStatus> = emptyList(),
    val filamentDetectionEnabled: Map<Int, Boolean> = emptyMap(),
) {
    fun reuseEqualSections(previous: DashboardSnapshot?): DashboardSnapshot {
        if (previous == null) return this
        if (this == previous) return previous
        fun <T> retain(value: T, old: T): T = if (value == old) old else value
        return copy(
            product = retain(product, previous.product),
            modules = retain(modules, previous.modules),
            coordinates = retain(coordinates, previous.coordinates),
            fdm = retain(fdm, previous.fdm),
            beds = retain(beds, previous.beds),
            cnc = retain(cnc, previous.cnc),
            enclosures = retain(enclosures, previous.enclosures),
            purifiers = retain(purifiers, previous.purifiers),
            laserLocks = retain(laserLocks, previous.laserLocks),
            linear = retain(linear, previous.linear),
            lasers = retain(lasers, previous.lasers),
            laserSafety = retain(laserSafety, previous.laserSafety),
            fireSensitivity = retain(fireSensitivity, previous.fireSensitivity),
            dryers = retain(dryers, previous.dryers),
            filamentDetectionEnabled = retain(filamentDetectionEnabled, previous.filamentDetectionEnabled),
        )
    }
}


/** Monotonic elapsed measurements from this connection, without retained history. */
data class SessionDiagnostics(
    val lastRefreshDurationMs: Long? = null,
    val completedQueries: Long = 0,
    val lastQueryDurationMs: Long? = null,
)

data class DashboardState(
    val connection: ConnectionState = ConnectionState.DISCONNECTED,
    val snapshot: DashboardSnapshot? = null,
    val error: String? = null,
    val refreshing: Boolean = false,
    val diagnostics: SessionDiagnostics = SessionDiagnostics(),
    val faults: FaultObservation? = null,
    val controllerState: ControllerStateReport? = null,
)

/** One explicit connection, one reader and sequential read-only requests; never reconnects itself. */
class MachineSession(
    private val scope: CoroutineScope,
    private val transportFactory: () -> ByteTransport,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val requestTimeoutMs: Long = REQUEST_TIMEOUT_MS,
) {
    private val mutableState = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = mutableState.asStateFlow()
    private val lifecycle = Mutex()
    private val stateLock = Any()
    private var acceptingUpdates = false
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    private var connectionJob: Job? = null
    @Volatile private var connection: SacpConnection? = null
    private var closed = false

    suspend fun connect() = lifecycle.withLock {
        check(!closed) { "Session is closed" }
        scope.coroutineContext.ensureActive()
        if (connectionJob?.isActive == true && state.value.connection != ConnectionState.ERROR) return@withLock
        connectionJob?.join()
        while (refreshes.tryReceive().isSuccess) { /* discard old refreshes */ }
        synchronized(stateLock) {
            acceptingUpdates = true
            mutableState.value = DashboardState(ConnectionState.CONNECTING)
        }
        // Register cancellation cleanup before dispatching: the owner can be cancelled
        // before runConnection ever starts.
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) { runConnection() }
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) clearState()
        }
        connectionJob = job
        job.start()
    }

    suspend fun disconnect() = lifecycle.withLock { stopConnection() }

    fun refresh() {
        synchronized(stateLock) {
            if (mutableState.value.connection == ConnectionState.CONNECTED && !mutableState.value.refreshing) {
                mutableState.value = mutableState.value.copy(refreshing = true)
                refreshes.trySend(Unit)
            }
        }
    }

    suspend fun close(): Unit = lifecycle.withLock {
        closed = true
        stopConnection()
        refreshes.close()
    }

    private fun clearState() = synchronized(stateLock) {
        acceptingUpdates = false
        mutableState.value = DashboardState()
    }

    private fun publish(value: DashboardState) = synchronized(stateLock) {
        if (acceptingUpdates) mutableState.value = value
    }

    private suspend fun stopConnection() {
        clearState()
        withContext(NonCancellable) {
            connection?.shutdown(connectionJob) ?: connectionJob?.cancelAndJoin()
            connectionJob = null
        }
    }

    private suspend fun runConnection() {
        var opened: SacpConnection? = null
        try {
            val link = SacpConnection(transportFactory(), ioDispatcher, requestTimeoutMs = requestTimeoutMs)
            opened = link
            connection = link
            currentCoroutineContext().ensureActive()
            var statusSequence: Int? = null
            val faultReceiver = FaultReceiver()
            var emergencyRevision = 0L
            var emergencySeen = false
            fun publishFaults(observation: FaultObservation) = synchronized(stateLock) {
                if (acceptingUpdates) {
                    if (observation.emergency !== mutableState.value.faults?.emergency) observation.emergency?.let {
                        emergencyRevision++
                        emergencySeen = true
                        scope.coroutineContext[EmergencyObserver]?.onEmergency?.invoke(it)
                    }
                    mutableState.value = mutableState.value.copy(faults = observation)
                }
            }
            link.run(onFrame = { frame ->
                if (frame.attribute == 0 || isSubscriptionReport(frame)) {
                    faultReceiver.observeSequence(frame.sequence)
                }
                if (ControllerStateReports.matches(frame)) {
                    val previous = statusSequence
                    if (previous == null || ((frame.sequence - previous) and 0xffff) in 1..0x7fff) {
                        val report = ControllerStateReports.decode(frame.payload)
                        statusSequence = frame.sequence
                        synchronized(stateLock) {
                            if (acceptingUpdates) {
                                if (report.mode == ControllerMode.EMERGENCY_STOP) {
                                    if (mutableState.value.controllerState?.mode != ControllerMode.EMERGENCY_STOP) emergencyRevision++
                                    emergencySeen = true
                                    scope.coroutineContext[EmergencyObserver]?.onEmergency?.invoke(EmergencyObservation())
                                }
                                mutableState.value = mutableState.value.copy(controllerState = report,
                                    faults = if (report.mode == ControllerMode.EMERGENCY_STOP) faultReceiver.observeEmergencyStop() else mutableState.value.faults)
                            }
                        }
                    }
                }
                if (FaultNotifications.matches(frame)) {
                    faultReceiver.receive(frame, link::send)?.let(::publishFaults)
                }
            }) {
                var diagnostics = SessionDiagnostics()
                suspend fun <T> request(command: ReadOnlyRequest<T>): T {
                    val startedAt = System.nanoTime()
                    val result = command.decodeResponse(link.request(command.commandSet, command.commandId, command.payload))
                    diagnostics = diagnostics.copy(
                        completedQueries = diagnostics.completedQueries + 1,
                        lastQueryDurationMs = elapsedMs(startedAt),
                    )
                    return result
                }
                var refreshStartedAt = System.nanoTime()
                val product = request(ReadOnlyCommands.productInfo())
                if (product.model == 3) faultReceiver.queryInventory(link, ::publishFaults)
                while (currentCoroutineContext().isActive) {
                    synchronized(stateLock) {
                        // A manual tap racing the periodic wakeup belongs to this refresh.
                        while (refreshes.tryReceive().isSuccess) { /* coalesce pending taps */ }
                        if (acceptingUpdates) mutableState.value = mutableState.value.copy(refreshing = true)
                    }
                    val modules = request(ReadOnlyCommands.modules())
                    if (product.model == 3 && modules.count { it.deviceId == 517 && it.status == 2 } == 1) {
                        val revision = synchronized(stateLock) { emergencyRevision }
                        val pressed = request(ReadOnlyCommands.emergencyStopPressed())
                        synchronized(stateLock) {
                            // A newer event wins over a GPIO sample taken during the query.
                            if (acceptingUpdates && revision == emergencyRevision && (pressed || emergencySeen)) {
                                emergencySeen = true
                                scope.coroutineContext[EmergencyObserver]?.onEmergency?.invoke(EmergencyObservation(pressed))
                            }
                        }
                    }
                    val coordinates = request(ReadOnlyCommands.coordinates())
                    // A400 module IDs and NORMAL=2: snapmaker/src/module/base.h.
                    val normal = modules.filter { it.status == 2 }
                    val fdm = normal.filter { it.deviceId == 0 || it.deviceId == 13 }
                        .map { request(ReadOnlyCommands.fdmStatus(it.key)) }
                    val beds = normal.filter { it.deviceId == 515 }
                        .map { request(ReadOnlyCommands.bedStatus(it.key)) }
                    val cnc = normal.filter { it.deviceId == 1 || it.deviceId == 15 }
                        .map { request(ReadOnlyCommands.cncStatus(it.key)) }
                    val enclosures = normal.filter { it.deviceId == 5 || it.deviceId == 16 }
                        .map { request(ReadOnlyCommands.enclosureStatus(it.key)) }
                    val purifiers = normal.filter { it.deviceId == 7 }
                        .map { request(ReadOnlyCommands.purifierStatus(it.key)) }
                    val laserLocks = normal.filter { val id = it.deviceId; id == 2 || id == 14 || id == 19 || id == 20 || id == 23 }
                        .associate { it.key to request(ReadOnlyCommands.laserSafetyLock(it.key)) }
                    diagnostics = diagnostics.copy(lastRefreshDurationMs = elapsedMs(refreshStartedAt))
                    val snapshot = DashboardSnapshot(product, modules, coordinates, fdm, beds, cnc, enclosures, purifiers, laserLocks)
                    synchronized(stateLock) {
                        if (acceptingUpdates) mutableState.value = mutableState.value.copy(connection = ConnectionState.CONNECTED,
                            snapshot = snapshot.reuseEqualSections(mutableState.value.snapshot), diagnostics = diagnostics,
                            refreshing = false, error = null)
                    }
                    withTimeoutOrNull(TELEMETRY_INTERVAL_MS) { refreshes.receive() }
                    refreshStartedAt = System.nanoTime()
                }
            }
        } catch (error: CancellationException) {
            clearState()
            throw error
        } catch (error: Exception) {
            if (!currentCoroutineContext().isActive) clearState()
            else publish(DashboardState(ConnectionState.ERROR,
                error = if (opened?.requestExpired == true) "Controller request timed out after $requestTimeoutMs ms"
                    else error.message ?: error.javaClass.simpleName))
        } finally {
            opened?.shutdown(null)
            connection = null
        }
    }

    private fun elapsedMs(startedAt: Long) = (System.nanoTime() - startedAt) / 1_000_000


    companion object {
        // Stock ScreenAsClient.REQUEST_TIMEOUT (request retry spacing); one attempt here.
        const val REQUEST_TIMEOUT_MS = SacpConnection.REQUEST_TIMEOUT_MS
        // Stock MachineController.subscribeCoordinate(): SubscribeStructure(1, 162, 1000).
        // Poll after each complete snapshot; no subscription or heartbeat writes.
        const val TELEMETRY_INTERVAL_MS = 1000L
    }
}
