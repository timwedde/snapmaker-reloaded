package dev.snapmaker.reloaded.touchscreen

import android.content.Context
import android.util.Log
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.control.TelemetryReport
import dev.snapmaker.reloaded.controller.EnclosureCommands
import dev.snapmaker.reloaded.machine.*
import dev.snapmaker.reloaded.protocol.*
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val LATENCY_TAG = "ArtisanLatency"
private val FDM_HEAD_IDS = setOf(0, 13)
private val ENCLOSURE_IDS = setOf(5, 16)
private val LASER_SAFETY_IDS = setOf(14, 19, 20, 23)
private val CNC_HEAD_IDS = setOf(1, 15)
private val LASER_HEAD_IDS = setOf(2, 14, 19, 20, 23)
private val FIRE_SENSITIVITY_IDS = setOf(19, 20)

private class RefreshStats {
    var count = 0
    var lastMs: Long? = null
}

/** Service-owned physical connection. Workflows borrow it and never reconnect it. */
class MachineConnection(private val context: Context, private val scope: CoroutineScope,
    private val transport: () -> ByteTransport, private val foreground: (Boolean) -> Unit,
    private val closeWorkflows: suspend () -> Unit, private val reserved: () -> Boolean = { false }) {
    private val mutableState = MutableStateFlow(DashboardState())
    val state = mutableState.asStateFlow()
    private val mutableTrace = MutableStateFlow(TraceState())
    val trace = mutableTrace.asStateFlow()
    private val gate = Mutex()
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var wire: ControllerSession? = null
    private var polling: Job? = null
    private var startupLightPending = true
    @Volatile private var machineInformationVisible = false
    fun showMachineInformation(visible: Boolean) { machineInformationVisible = visible; refresh() }
    @Volatile private var closing = false
    @Volatile private var lastRefreshStarted = Long.MAX_VALUE
    @Volatile private var inventoryChangedAt = Long.MAX_VALUE
    private var admission: java.io.Closeable? = null
    private fun release() { admission?.close(); admission = null; foreground(false) }
    val connected get() = wire?.connected == true && state.value.connection == ConnectionState.CONNECTED

    fun borrow(): ControllerLease {
        check(connected && !closing) { "Machine connection is unavailable" }
        return ControllerLease.borrowed(checkNotNull(wire))
    }

    fun connect() { scope.launch { connectAndAwait() } }
    suspend fun connectAndAwait() = gate.withLock {
        if (connected || reserved()) return@withLock
        polling?.join()
        lastRefreshStarted = Long.MAX_VALUE
        inventoryChangedAt = Long.MAX_VALUE
        mutableState.value = DashboardState(connection = ConnectionState.CONNECTING)
        try {
            foreground(true)
            admission = (context.applicationContext as ArtisanApplication).controllerAccess.acquire()
            val connection = ControllerSession(scope, {
                    if (!trace.value.enabled) transport() else {
                        val directory = context.filesDir.toPath().resolve("traces")
                        Files.createDirectories(directory)
                        val file = directory.resolve("sacp-${UUID.randomUUID()}.trace")
                        mutableTrace.value = trace.value.copy(file = file, message = null)
                        TracedTransport.open(file, TraceSource.MACHINE, transport)
                    }
            }, onRequestTiming = if (Log.isLoggable(LATENCY_TAG, Log.DEBUG))
                ({ timing -> Log.d(LATENCY_TAG, "REQUEST," + timing.csv()) }) else null,
                onLost = { reason ->
                refreshes.trySend(Unit)
                if (!closing) mutableState.value = DashboardState(connection = ConnectionState.ERROR, error = reason)
            })
            wire = connection
            connection.connect()
            connection.subscribeControllerState()
            refreshSnapshot(connection)
            polling = scope.launch {
                try { withContext(Dispatchers.Default) { coroutineScope {
                    launch { observeTelemetry(connection) }
                    while (isActive && connection.connected && !closing) {
                        withTimeoutOrNull(MachineSession.TELEMETRY_INTERVAL_MS) { refreshes.receive() }
                        if (!closing && connection.connected) refreshSnapshot(connection)
                    }
                    coroutineContext.cancelChildren()
                } } } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    mutableState.value = DashboardState(connection = ConnectionState.ERROR, error = failure.message)
                } finally {
                    if (!closing) withContext(NonCancellable) {
                        try { connection.close() }
                        catch (failure: Exception) {
                            if (scope.isActive) mutableState.value = DashboardState(connection = ConnectionState.ERROR, error = failure.message)
                        } finally { release() }
                    }
                }
            }
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                try { wire?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                finally { release() }
            }
            currentCoroutineContext().ensureActive()
            mutableState.value = DashboardState(connection = ConnectionState.ERROR, error = failure.message)
        }
    }

    private suspend fun observeTelemetry(connection: ControllerSession) {
        merge(connection.fdmReports, connection.bedReports, connection.fanReports,
            connection.enclosureReports, connection.laserSafetyReports, connection.controllerReports, connection.faults).collect {
            synchronized(connection) {
                if (wire === connection && connection.connected && !closing) mutableState.update {
                    it.copy(snapshot = it.snapshot?.withTelemetry(connection, maxOf(lastRefreshStarted, inventoryChangedAt))
                        ?.reuseEqualSections(it.snapshot), faults = connection.faults.value,
                        controllerState = connection.controllerReports.value?.records?.singleOrNull())
                }
            }
        }
    }

    fun disconnect() { scope.launch { disconnectAndAwait() } }
    suspend fun disconnectAndAwait() = gate.withLock {
        closing = true
        var failure: Exception? = null
        try {
            withContext(NonCancellable) {
                try { closeWorkflows() }
                finally {
                    refreshes.trySend(Unit)
                    try { polling?.join() } finally { wire?.close() }
                }
            }
        } catch (error: Exception) { failure = error }
        finally {
            wire = null; polling = null; closing = false
            release()
            mutableState.value = DashboardState(error = failure?.message)
        }
    }

    fun refresh() { if (connected) refreshes.trySend(Unit) }
    fun record(enabled: Boolean) { if (!connected) mutableTrace.value = trace.value.copy(enabled = enabled) }
    fun traceMessage(message: String) { mutableTrace.value = trace.value.copy(message = message) }

    private suspend fun <T> query(connection: ControllerSession, command: ReadOnlyRequest<T>, stats: RefreshStats): T {
        val start = System.nanoTime()
        val result = connection.query(command)
        stats.count++
        stats.lastMs = (System.nanoTime() - start) / 1_000_000
        if (Log.isLoggable(LATENCY_TAG, Log.DEBUG))
            Log.d(LATENCY_TAG, "QUERY,${command.commandSet},${command.commandId},$start,${System.nanoTime()}")
        return result
    }

    private suspend fun refreshSnapshot(connection: ControllerSession) {
        val start = System.nanoTime()
        val stats = RefreshStats()
        val previousState = state.value
        if (!previousState.refreshing) mutableState.update { it.copy(refreshing = true) }
        val previous = previousState.snapshot
        val product = previous?.product ?: query(connection, ReadOnlyCommands.productInfo(), stats)
        val modules = query(connection, ReadOnlyCommands.modules(), stats)
        if (modules != previous?.modules) inventoryChangedAt = System.nanoTime()
        val since = maxOf(lastRefreshStarted, inventoryChangedAt)
        if (product.model == 3 && modules.count { it.deviceId == 517 && it.status == 2 } == 1) {
            val emergency = (context.applicationContext as ArtisanApplication).emergency
            val before = emergency.state.value
            val pressed = query(connection, ReadOnlyCommands.emergencyStopPressed(), stats)
            if (emergency.state.value == before && (pressed || before.observation != null))
                emergency.observe(EmergencyObservation(pressed))
        }
        val coordinates = query(connection, ReadOnlyCommands.coordinates(), stats)
        val normal = modules.filter { it.status == 2 }
        if (normal.any { it.deviceId in FDM_HEAD_IDS }) {
            connection.subscribeFdmTelemetry()
            connection.subscribeFanTelemetry()
        }
        if (normal.any { it.deviceId == 515 }) connection.subscribeBedTelemetry()
        val enclosures = normal.filter { it.deviceId in ENCLOSURE_IDS }
        if (enclosures.isNotEmpty()) {
            if (startupLightPending && product.model == 3) {
                startupLightPending = false
                for (module in enclosures) {
                    val result = connection.immediateCommand(EnclosureCommands.light(module.key, 100))
                    if (result != 0) Log.w("MachineConnection", "Enclosure rejected startup lighting ($result)")
                }
            }
            connection.subscribeEnclosureTelemetry()
        }
        val inspect = machineInformationVisible
        if (normal.any { it.deviceId in LASER_SAFETY_IDS }) connection.subscribeLaserSafetyTelemetry()
        val reported = previous?.withTelemetry(connection, since)
        val snapshot = DashboardSnapshot(product, modules, coordinates,
            normal.filter { it.deviceId in FDM_HEAD_IDS }.map { module ->
                if (connection.fdmReports.value.fresh(since)?.any { it.key == module.key } == true &&
                    connection.fanReports.value.fresh(since)?.any { it.key == module.key } == true)
                    reported?.fdm?.singleOrNull { it.key == module.key } ?: query(connection, ReadOnlyCommands.fdmStatus(module.key), stats)
                else query(connection, ReadOnlyCommands.fdmStatus(module.key), stats)
            },
            normal.filter { it.deviceId == 515 }.map { module ->
                connection.bedReports.value.fresh(since)?.singleOrNull { it.key == module.key }
                    ?: query(connection, ReadOnlyCommands.bedStatus(module.key), stats)
            },
            normal.filter { it.deviceId in CNC_HEAD_IDS }.map { query(connection, ReadOnlyCommands.cncStatus(it.key), stats) },
            enclosures.map { module ->
                connection.enclosureReports.value.fresh(since)?.singleOrNull { it.key == module.key }
                    ?: query(connection, ReadOnlyCommands.enclosureStatus(module.key), stats)
            },
            normal.filter { it.deviceId == 7 }.map { query(connection, ReadOnlyCommands.purifierStatus(it.key), stats) },
            normal.filter { it.deviceId in LASER_HEAD_IDS }.associate { it.key to query(connection, ReadOnlyCommands.laserSafetyLock(it.key), stats) },
            linear = if (inspect) normal.filter { it.deviceId == 516 }.map { query(connection, MachineInformationCommands.linearStatus(it.key), stats) } else emptyList(),
            lasers = normal.filter { it.deviceId in LASER_HEAD_IDS }.map { query(connection, MachineInformationCommands.laserStatus(it.key), stats) },
            laserSafety = connection.laserSafetyReports.value.fresh(since).orEmpty(),
            fireSensitivity = if (inspect) normal.filter { it.deviceId in FIRE_SENSITIVITY_IDS }.associate { it.key to query(connection, MachineInformationCommands.fireSensitivity(it.key), stats) } else emptyMap(),
            dryers = if (inspect) normal.filter { it.deviceId == 17 }.map { query(connection, ReadOnlyCommands.dryerStatus(it.key), stats) } else emptyList())
        synchronized(connection) {
            if (wire === connection && connection.connected && !closing) {
                lastRefreshStarted = start
                mutableState.update { it.copy(connection = ConnectionState.CONNECTED, snapshot = snapshot.withTelemetry(connection, maxOf(start, inventoryChangedAt)).reuseEqualSections(it.snapshot),
                    refreshing = false, error = null, faults = connection.faults.value,
                    controllerState = connection.controllerReports.value?.records?.singleOrNull(),
                    diagnostics = it.diagnostics.copy(
                        completedQueries = it.diagnostics.completedQueries + stats.count,
                        lastQueryDurationMs = stats.lastMs ?: it.diagnostics.lastQueryDurationMs,
                        lastRefreshDurationMs = (System.nanoTime() - start) / 1_000_000)) }
            }
        }
    }
}

/** Missing reports trigger an ordinary fresh query on the next sweep, rather than retaining stale values. */
private fun <T> TelemetryReport<T>?.fresh(since: Long): List<T>? =
    this?.takeIf { it.receivedAtNanos >= since }?.records

private fun DashboardSnapshot.withTelemetry(connection: ControllerSession, since: Long): DashboardSnapshot = copy(
    fdm = fdm.map { status -> status.copy(
        extruders = connection.fdmReports.value.fresh(since)?.singleOrNull { it.key == status.key }?.extruders ?: status.extruders,
        fans = connection.fanReports.value.fresh(since)?.singleOrNull { it.key == status.key }?.fans ?: status.fans) },
    beds = beds.map { status -> connection.bedReports.value.fresh(since)?.singleOrNull { it.key == status.key } ?: status },
    // The query enable field is stale in native firmware. Use only fresh subscription feedback.
    filamentDetectionEnabled = connection.fdmReports.value.fresh(since).orEmpty().mapNotNull { report ->
        val values = report.extruders.map { it.filamentDetectionStatus }
        if (modules.any { it.key == report.key && it.status == 2 && it.deviceId in FDM_HEAD_IDS } &&
            values.isNotEmpty() && values.all { it in 0..1 } && values.distinct().size == 1)
            report.key to (values.first() == 0) else null
    }.toMap(),
    laserSafety = connection.laserSafetyReports.value.fresh(since)?.filter { value -> modules.any { it.key == value.key && it.status == 2 } } ?: laserSafety,
    enclosures = enclosures.map { status -> connection.enclosureReports.value.fresh(since)?.singleOrNull { it.key == status.key } ?: status },
)
