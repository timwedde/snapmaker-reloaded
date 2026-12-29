package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.SacpConnection
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.machine.FaultReceiver
import dev.snapmaker.reloaded.machine.InventoryFormat
import dev.snapmaker.reloaded.machine.EmergencyObserver
import dev.snapmaker.reloaded.machine.EmergencyObservation
import dev.snapmaker.reloaded.protocol.*
import java.util.BitSet
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class TelemetryReport<T>(val sequence: Int, val records: List<T>, val receivedAtNanos: Long = System.nanoTime())

/** One controller connection, with completion and subscription ownership for its lifetime.
 * Owners synchronize action guards on this session's monitor so reservations remain atomic.
 */
class ControllerSession(
    private val scope: CoroutineScope,
    private val transportFactory: () -> ByteTransport,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onConnected: () -> Unit = {},
    private val onLost: (String) -> Unit = {},
    private val onFrame: suspend (SacpFrame) -> Unit = {},
    private val retireSequences: (previous: Int, sequence: Int) -> Unit = { _, _ -> },
    private val onFaults: (FaultObservation) -> Unit = {},
    private val onControllerState: (ControllerStateReport) -> Unit = {},
    private val onRequestTiming: ((dev.snapmaker.reloaded.machine.RequestTiming) -> Unit)? = null,
) {
    /** One active workflow on this connection. The connection owner retains its own callbacks. */
    class Events(
        val onLost: (String) -> Unit = {},
        val onFrame: suspend (SacpFrame) -> Unit = {},
        val retireSequences: (Int, Int) -> Unit = { _, _ -> },
        val onFaults: (FaultObservation) -> Unit = {},
        val onControllerState: (ControllerStateReport) -> Unit = {},
    )

    private val lock = this
    private val frameRouting = Mutex()
    private var stage: Events? = null
    private var remote: RemoteAccess? = null

    /** One peer0 route on this connection. Callbacks must return promptly, without suspending.
     * The owner cancels and joins its forwarding workers before calling [RemoteAccess.close].
     * Losing admission calls onLost once so the owner can stop those workers and close TCP.
     */
    suspend fun attachRemote(onFrame: (SacpFrame) -> Unit, onLost: (String) -> Unit): RemoteAccess =
        synchronized(lock) {
            check(connected && !closed) { "Connect before attaching a remote client" }
            check(remote == null) { "Another remote client owns the controller" }
            RemoteAccess(checkNotNull(link), onFrame, onLost).also { remote = it }
        }

    inner class RemoteAccess internal constructor(
        private val channel: SacpConnection,
        private val onFrame: (SacpFrame) -> Unit,
        private val onLost: (String) -> Unit,
    ) {
        private val forwards = Mutex()
        private val cleanup = Mutex()
        private var active = true
        private var cleaned = false
        private var cleanupFailure: Throwable? = null

        /** Admission and the owner's authorization are rechecked at the shared UART writer. */
        suspend fun forward(frame: SacpFrame, beforeSend: () -> Unit) = forwards.withLock {
            // The raw Luban route also reaches older controllers that allow disabling laser protection.
            if (frame.attribute == 0 && frame.commandSet == 0x15 && frame.commandId == 3) {
                require(frame.payload.size == 3 && (frame.payload[1].toInt() != AccessoryWorkType.LASER.wireValue ||
                    frame.payload[2].toInt() == 1)) { "Invalid enclosure door detection request" }
            }
            synchronized(lock) { requireActive() }
            channel.forwardRemote(frame) {
                synchronized(lock) {
                    requireActive()
                    beforeSend()
                }
            }
        }

        private fun requireActive() {
            check(active && remote === this && connected && !closed && link === channel) {
                "Remote controller attachment is no longer active"
            }
        }

        internal fun receive(frame: SacpFrame) {
            if (active) onFrame(frame)
        }

        internal fun invalidate(message: String) {
            if (!active) return
            active = false
            onLost(message)
        }

        /** Revokes admission, joins forwards, then checks acceptance of native peer0 timer cleanup.
         * Cancel and join the owner's forwarding workers before calling this method.
         * Cleanup failure invalidates the whole controller; the route cannot be reused.
         */
        suspend fun close(): Unit = withContext(NonCancellable) {
            synchronized(lock) { invalidate("Remote controller attachment closed") }
            cleanup.withLock {
                cleanupFailure?.let { throw it }
                if (cleaned) return@withLock
                try {
                    forwards.withLock {
                        synchronized(lock) {
                            check(connected && link === channel && remote === this@RemoteAccess) {
                                "Controller disconnected before remote subscription cleanup"
                            }
                        }
                        val command = SystemCommands.unsubscribePeer(0)
                        val result = channel.request(command.commandSet, command.commandId, command.payload)
                        check(result.contentEquals(byteArrayOf(0))) {
                            "Controller did not confirm remote subscription cleanup"
                        }
                    }
                    synchronized(lock) {
                        check(connected && link === channel) { "Controller lost during remote subscription cleanup" }
                        if (remote === this@RemoteAccess) remote = null
                        cleaned = true
                    }
                } catch (failure: Throwable) {
                    cleanupFailure = failure
                    abort()
                    throw failure
                }
            }
        }
    }

    suspend fun attach(events: Events) = frameRouting.withLock {
        synchronized(lock) {
            check(connected && !closed) { "Connect before attaching a workflow" }
            check(stage == null) { "Another workflow owns the controller" }
            check(completionSlots.values.none { it.pending != null }) { "Controller operation is pending" }
            stage = events
        }
    }

    /** Waits for in-flight frame handling before releasing the workflow, without closing the link. */
    suspend fun detach(events: Events) = frameRouting.withLock {
        synchronized(lock) {
            check(stage == null || stage === events) { "A different workflow owns the controller" }
            check(completionSlots.values.none { it.pending != null }) { "Controller operation is pending" }
            stage = null
        }
    }

    private suspend fun forwardFrame(frame: SacpFrame) = frameRouting.withLock {
        val cached = synchronized(lock) {
            requestHistories[frame.commandSet]?.replies?.get(frame.commandId)
                ?.takeIf { frame.attribute == 0 && it.request.sequence == frame.sequence }
        }
        if (cached != null) {
            check(cached.request.payload.contentEquals(frame.payload)) { "Controller reused a sequence with different payload" }
            send(cached.bytes)
            return@withLock
        }
        onFrame(frame)
        synchronized(lock) { stage }?.onFrame?.invoke(frame)
    }
    private val lifecycle = Mutex()
    private val closure = Mutex()
    private var connection: Job? = null
    @Volatile private var link: SacpConnection? = null
    private var closed = false
    private val connectionState = MutableStateFlow(false)
    val connectionStatus: StateFlow<Boolean> = connectionState.asStateFlow()
    val connected: Boolean get() = connectionState.value
    val started: Boolean get() = synchronized(lock) { connection != null }
    private val mutableFdmReports = MutableStateFlow<TelemetryReport<FdmExtruderReport>?>(null)
    val fdmReports: StateFlow<TelemetryReport<FdmExtruderReport>?> = mutableFdmReports.asStateFlow()
    private val mutableBedReports = MutableStateFlow<TelemetryReport<BedStatus>?>(null)
    val bedReports: StateFlow<TelemetryReport<BedStatus>?> = mutableBedReports.asStateFlow()
    private val mutableEnclosureReports = MutableStateFlow<TelemetryReport<EnclosureStatus>?>(null)
    val enclosureReports = mutableEnclosureReports.asStateFlow()
    private val mutableLaserSafetyReports = MutableStateFlow<TelemetryReport<LaserSafetyStatus>?>(null)
    val laserSafetyReports = mutableLaserSafetyReports.asStateFlow()
    private val mutableDryerReports = MutableStateFlow<TelemetryReport<DryerReadings>?>(null)
    val dryerReports: StateFlow<TelemetryReport<DryerReadings>?> = mutableDryerReports.asStateFlow()
    private val mutableFanReports = MutableStateFlow<TelemetryReport<FdmFanReport>?>(null)
    val fanReports: StateFlow<TelemetryReport<FdmFanReport>?> = mutableFanReports.asStateFlow()
    private val mutableControllerReports = MutableStateFlow<TelemetryReport<ControllerStateReport>?>(null)
    val controllerReports: StateFlow<TelemetryReport<ControllerStateReport>?> = mutableControllerReports.asStateFlow()
    private val controllerStateSignal = MutableStateFlow<Any>(DISCONNECTED)
    private val mutableLaserCameraReports = MutableStateFlow<TelemetryReport<LaserCameraAddress>?>(null)
    val laserCameraReports = mutableLaserCameraReports.asStateFlow()
    private val faultReceiver = FaultReceiver()
    val hasVersionedInventory get() = faultReceiver.inventoryFormat == InventoryFormat.VERSIONED

    /** Stock can omit faults after a hole. Its empty response is only a veto check,
     * used alongside live reports, hardware readbacks and the controller's command guards. */
    suspend fun requireNoReportedFaults() {
        val clear = when (faultReceiver.inventoryFormat) {
            InventoryFormat.VERSIONED -> query(FaultNotifications.inventory()).let {
                it.faults.isEmpty() && it.restrictions.isEmpty()
            }
            InventoryFormat.STOCK -> request(4, 2, byteArrayOf()).contentEquals(byteArrayOf(0, 0, 0))
            InventoryFormat.UNKNOWN -> false
        }
        check(clear && faults.value?.let {
            it.emergency == null && it.faults.isEmpty() && it.restrictions.isEmpty()
        } != false) { "Check controller faults and safety restrictions before continuing" }
    }

    private val mutableFaults = MutableStateFlow<FaultObservation?>(null)
    val faults: StateFlow<FaultObservation?> = mutableFaults.asStateFlow()
    private class PendingCompletion {
        val result = CompletableDeferred<ByteArray>()
        var sent = false
    }
    private class CompletionSlot(val completion: ControllerCompletion<*>) {
        var pending: PendingCompletion? = null
        val notifications = BitSet(65536)
        var lastResponse: CachedResponse? = null
    }
    private val completionSlots = mutableMapOf<Int, CompletionSlot>()
    private val restartCompletion = checkNotNull(SystemCommands.restart().completion)

    init {
        registerCompletion(checkNotNull(CalibrationCommands.liveZOffset(0, Extruder.LEFT, FixedPoint(0)).completion))
        registerCompletion(checkNotNull(FdmCommands.extrude(0, ExtrusionOrder.EXTRUDE_THEN_RETRACT,
            ExtrusionStep(100, 240), ExtrusionStep(0, 0)).completion))
    }

    private fun frameKey(set: Int, id: Int): Int = (set shl 8) or id

    fun registerCompletion(completion: ControllerCompletion<*>) = synchronized(lock) {
        check(!closed) { "Cannot register completions on a closed controller" }
        val key = frameKey(completion.commandSet, completion.commandId)
        if (key !in completionSlots) completionSlots[key] = CompletionSlot(completion)
    }

    private fun slot(completion: ControllerCompletion<*>): CompletionSlot =
        checkNotNull(completionSlots[frameKey(completion.commandSet, completion.commandId)]) { "Completion is not registered" }

    fun hasPendingCompletion(completion: ControllerCompletion<*>): Boolean = synchronized(lock) {
        slot(completion).pending != null
    }

    suspend fun <T> withCompletionReservation(completion: ControllerCompletion<*>, guard: () -> Unit,
        block: suspend () -> T): T {
        val slot = slot(completion)
        val pending = reserve(slot, guard)
        try { return block() }
        finally { synchronized(lock) { if (slot.pending === pending) slot.pending = null } }
    }

    private fun reserve(slot: CompletionSlot, guard: () -> Unit): PendingCompletion = synchronized(lock) {
        guard()
        check(connected && !closed)
        check(slot.pending == null) { "An adjustment completion is already pending" }
        PendingCompletion().also { slot.pending = it }
    }
    private val sensorOperations = Mutex()
    private val subscriptions = mutableMapOf<Int, CompletableDeferred<Int>>()
    private val reportSequences = mutableMapOf<Int, Int>()
    private companion object {
        private const val JOB_PROGRESS_NODE = (0xac shl 8) or 0xa0
        private const val CONTROLLER_NODE = (1 shl 8) or 0xa0
        private const val FDM_NODE = (0x10 shl 8) or 0xa0
        private const val BED_NODE = (0x14 shl 8) or 0xa0
        private const val FAN_NODE = (0x10 shl 8) or 0xa3
        private const val ENCLOSURE_NODE = (0x15 shl 8) or 0xa0
        private const val LASER_SAFETY_NODE = (0x12 shl 8) or 0xa0
        private const val DRYER_NODE = (0x18 shl 8) or 0xa0
        private val CONNECTED_IDLE = Any()
        private val DISCONNECTED = Any()
    }
    private data class SensorReportWaiter(val moduleKey: Int, val result: CompletableDeferred<Boolean> = CompletableDeferred())
    private var sensorReport: SensorReportWaiter? = null
    private var latestControllerSequence: Int? = null
    private val requestHistories = mutableMapOf<Int, ControllerRequestHistory>()
    fun requestHistory(commandSet: Int): ControllerRequestHistory = synchronized(lock) {
        requestHistories.getOrPut(commandSet) { ControllerRequestHistory() }
    }
    private data class CachedResponse(val request: SacpFrame, val bytes: ByteArray)
    suspend fun connect() = lifecycle.withLock {
        check(!closed && connection == null) { "Session cannot reconnect" }
        scope.coroutineContext.ensureActive()
        var opened: ByteTransport? = null
        try {
            // Keep ownership before dispatching back: cancellation can discard a withContext result.
            withContext(ioDispatcher + NonCancellable) { opened = transportFactory() }
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
        } catch (failure: Throwable) {
            withContext(ioDispatcher + NonCancellable) {
                try { opened?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
        val channel = SacpConnection(checkNotNull(opened), ioDispatcher, onRequestTiming)
        link = channel
        synchronized(lock) {
            connectionState.value = true
            controllerStateSignal.value = CONNECTED_IDLE
            onConnected()
        }
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                channel.run(onFrame = ::dispatch, onRemoteFrame = { frame ->
                    synchronized(lock) {
                        // sacp_hmi channel.seq is shared by both destination peers on this UART.
                        // Native requests advance it; ordinary ACKs echo the host's independent clock.
                        if (frame.senderId == 1 && frame.attribute == 0) observeControllerSequence(frame.sequence)
                        remote?.receive(frame)
                    }
                }) { awaitCancellation() }
            } catch (failure: Exception) {
                lost(failure.message ?: "Controller connection failed")
                if (failure is CancellationException) throw failure
            }
        }
        job.invokeOnCompletion { cause ->
            channel.close()
            lost(cause?.message ?: "Connection closed")
        }
        connection = job
        job.start()
        // This exclusive screen connection may inherit timers from a previous APK process.
        val reset = SystemCommands.unsubscribePeer(2)
        check(decodeResult(channel.request(reset.commandSet, reset.commandId, reset.payload)) == 0) {
            "Controller rejected screen subscription cleanup"
        }
        faultReceiver.queryInventory(channel, ::publishFaults)
    }

    suspend fun <T> completedCommand(command: ControllerCommand<T>,
        guard: () -> Unit, beforeSend: () -> Unit = {}, onImmediate: (Int) -> Unit = {},
        preflight: suspend () -> Unit = {}): ControllerReply<T> {
        val completion = checkNotNull(command.completion)
        val slot = slot(completion)
        val pending = reserve(slot, guard)
        try {
            preflight()
            val immediate = command.decodeImmediateResult(request(command.commandSet, command.commandId, command.payload) {
                synchronized(lock) {
                    guard()
                    pending.sent = true
                    beforeSend()
                }
            })
            onImmediate(immediate)
            return if (immediate != 0) ControllerReply(immediate, null) else completion.decode(pending.result.await())
        } catch (failure: Throwable) {
            // A queued cancellation has sent nothing. Once sent, never guess or retry the outcome.
            if (synchronized(lock) { pending.sent }) withContext(NonCancellable) { abort() }
            throw failure
        } finally {
            synchronized(lock) { if (slot.pending === pending) slot.pending = null }
        }
    }

    /** Uses actual shared runout enablement from 10:a0; the ordinary status query is stale. */
    suspend fun readFilamentDetection(moduleKey: Int): Boolean = sensorOperations.withLock {
        val waiter = sensorWaiter(moduleKey)
        try {
            subscribeFdmTelemetry()
            waiter.result.await()
        } finally { synchronized(lock) { if (sensorReport === waiter) sensorReport = null } }
    }

    suspend fun setFilamentDetection(moduleKey: Int, enabled: Boolean, guard: () -> Unit): Int = sensorOperations.withLock {
        val command = FdmCommands.filamentDetection(moduleKey, Extruder.LEFT, enabled)
        var sent = false
        var waiter: SensorReportWaiter? = null
        try {
            subscribeFdmTelemetry()
            val result = command.decodeImmediateResult(request(command.commandSet, command.commandId, command.payload) {
                guard()
                sent = true
            })
            if (result != 0) return@withLock result
            // Reports preceding the successful ACK cannot verify this write.
            val readback = sensorWaiter(moduleKey)
            waiter = readback
            check(readback.result.await() == enabled) { "Controller filament detection readback mismatch" }
            result
        } catch (failure: Throwable) {
            if (sent) withContext(NonCancellable) { abort() }
            throw failure
        } finally { synchronized(lock) { if (sensorReport === waiter) sensorReport = null } }
    }

    private fun sensorWaiter(moduleKey: Int): SensorReportWaiter = synchronized(lock) {
        require(moduleKey in 0..255)
        check(connected && !closed)
        SensorReportWaiter(moduleKey).also { sensorReport = it }
    }

    suspend fun subscribeFdmTelemetry() = subscribe(FDM_NODE, 500)

    suspend fun subscribeBedTelemetry() = subscribe(BED_NODE, 500)
    suspend fun subscribeFanTelemetry() = subscribe(FAN_NODE, 1000)
    suspend fun subscribeLaserSafetyTelemetry() = subscribe(LASER_SAFETY_NODE, 1000)
    suspend fun subscribeEnclosureTelemetry() = subscribe(ENCLOSURE_NODE, 1000)

    /** Keyless reports require unique dryer inventory at the workflow layer. Stock cadence is1500ms. */
    suspend fun subscribeDryerTelemetry() = subscribe(DRYER_NODE, 1500)

    /** Await a newer controller observation, including loss before any first report. No execution deadline. */
    suspend fun nextControllerState(): ControllerStateReport {
        val previous = controllerReports.value?.sequence
        val result = controllerStateSignal.first { value ->
            value === DISCONNECTED || (value is TelemetryReport<*> &&
                (previous == null || isNewerSequence(value.sequence, previous)))
        }
        check(result !== DISCONNECTED) { "Controller disconnected while waiting for state" }
        @Suppress("UNCHECKED_CAST")
        return (result as TelemetryReport<ControllerStateReport>).records.single()
    }

    /** Shared controller state subscription; owned until the physical connection closes. */
    suspend fun subscribeControllerState() = subscribe(CONTROLLER_NODE, 500)

    /** NewPrintController.watchPrintingLineNo requests the consumed-line cursor every two seconds. */
    suspend fun subscribeJobProgress() = subscribe(JOB_PROGRESS_NODE, 2000)

    /** Requires no currently eligible recovery after verifying the installed head.
     * AC07 can invalidate a mismatched native record; exact208 is not flash-erasure proof.
     */
    suspend fun requireNoRecovery() {
        check(request(0xac, 7, byteArrayOf()).contentEquals(byteArrayOf(208.toByte()))) {
            "Resolve saved print recovery before using machine controls"
        }
    }

    /** Own the three native print telemetry nodes for this connection. */
    suspend fun subscribePrintTelemetry() {
        // Partial successes remain owned and observed until close. A rejected optional
        // registration must not disconnect an active job or discard its working link.
        subscribeFdmTelemetry()
        subscribeBedTelemetry()
        subscribeFanTelemetry()
    }

    private suspend fun subscribe(node: Int, interval: Int) {
        var owner = false
        val pending = synchronized(lock) {
            check(connected && !closed)
            subscriptions.getOrPut(node) { owner = true; CompletableDeferred() }
        }
        if (owner) {
            try {
                val set = node ushr 8
                val id = node and 0xff
                val result = decodeResult(request(1, 0, payload { u8(set); u8(id); u16(interval) }))
                check(result == 0) { "Controller rejected subscription $set:$id ($result)" }
                pending.complete(result)
            } catch (failure: Throwable) {
                pending.completeExceptionally(failure)
                synchronized(lock) { if (subscriptions[node] === pending) subscriptions.remove(node) }
                throw failure
            }
        }
        // Concurrent callers share the acknowledgement, including its failure.
        pending.await()
    }

    /** Abrupt disconnect cannot prove removal of the native subscription timer. */
    suspend fun abort() = lifecycle.withLock {
        withContext(NonCancellable) {
            lost("Transport explicitly aborted")
            link?.shutdown(connection)
            link = null
        }
    }
    suspend fun close(): Unit = closure.withLock {
        val attempts: List<CompletableDeferred<Int>>
        val route: RemoteAccess?
        val channel = synchronized(lock) {
            if (closed) return@withLock
            closed = true
            route = remote
            route?.invalidate("Controller session closed")
            attempts = subscriptions.values.toList()
            link.takeIf { connected }
        }
        var failure: Throwable? = null
        withContext(NonCancellable) {
            try {
                try { route?.close() } catch (error: Throwable) { failure = error }
                // Settle registration before clearing this peer's timers on the shared channel.
                for (pending in attempts) {
                    try {
                        pending.await()
                    } catch (error: Throwable) {
                        if (channel != null) {
                            if (failure == null) failure = error else failure.addSuppressed(error)
                        }
                    }
                }
                if (channel != null && connected) {
                    try {
                        // Native individual removal can skip pointer advancement on a different node.
                        val command = SystemCommands.unsubscribePeer(2)
                        val result = decodeResult(channel.request(command.commandSet, command.commandId, command.payload))
                        check(result == 0) { "Controller rejected screen subscription cleanup ($result)" }
                        synchronized(lock) { subscriptions.clear() }
                    } catch (error: Throwable) {
                        if (failure == null) failure = error else failure.addSuppressed(error)
                    }
                }
            } finally { abort() }
        }
        failure?.let { throw it }
    }

    /** Records a validated mode11 or job issue8 without claiming a current GPIO position. */
    fun observeEmergencyStop() = synchronized(lock) {
        if (!connected) return@synchronized
        val observation = faultReceiver.observeEmergencyStop()
        scope.coroutineContext[EmergencyObserver]?.onEmergency?.invoke(EmergencyObservation())
        if (mutableFaults.value !== observation) {
            mutableFaults.value = observation
            onFaults(observation)
            stage?.onFaults?.invoke(observation)
        }
    }

    /** Normal audited queries share correlation while controller pulls continue independently. */
    suspend fun <T> query(command: ReadOnlyRequest<T>): T = command.decodeResponse(request(command.commandSet, command.commandId, command.payload))

    suspend fun <T> query(command: ControllerQuery<T>): T = command.decodeResponse(request(command.commandSet, command.commandId, command.payload))

    suspend fun immediateCommand(command: ControllerCommand<Unit>, beforeSend: (Int) -> Unit = {}): Int =
        command.decodeImmediateResult(request(command.commandSet, command.commandId, command.payload, beforeSend))

    suspend fun request(set: Int, id: Int, payload: ByteArray, beforeSend: (Int) -> Unit = {}): ByteArray {
        val channel = synchronized(lock) { check(connected && !closed); checkNotNull(link) }
        // Connection failure is observed by its owner; cancelling a queued query
        // has not touched the stream and must not invalidate an active job.
        return channel.request(set, id, payload, beforeSend = beforeSend)
    }

    suspend fun send(bytes: ByteArray) = checkNotNull(link).send(bytes)

    private fun decodeResult(bytes: ByteArray): Int = readPayload(bytes) { it.u8() }

    private inline fun <T> dispatchReport(
        frame: SacpFrame,
        node: Int,
        target: MutableStateFlow<TelemetryReport<T>?>,
        decode: (ByteArray) -> List<T>,
        crossinline filter: (List<T>) -> List<T> = { it },
    ) {
        if (!acceptReportSequence(node, frame.sequence)) return
        val reports = decode(frame.payload)
        observeControllerSequence(frame.sequence)
        synchronized(lock) {
            if (connected) target.value = TelemetryReport(frame.sequence, filter(reports))
        }
    }

    private inline fun <T> checkUniqueIndices(items: List<T>, countRange: IntRange, index: (T) -> Int, valid: (T) -> Boolean): Boolean {
        if (items.size !in countRange) return false
        var seen = 0
        for (i in items.indices) {
            val item = items[i]
            val idx = index(item)
            val bit = 1 shl idx
            if (idx !in items.indices || (seen and bit) != 0 || !valid(item)) return false
            seen = seen or bit
        }
        return true
    }

    private fun validFdmExtrudersReport(extruders: List<ExtruderInfo>): Int {
        var detection = -1
        val ok = checkUniqueIndices(extruders, 1..2, { it.index }) { e ->
            if (detection == -1) detection = e.filamentDetectionStatus
            e.filamentStatus in 0..1 && e.activeStatus in 0..2 &&
                e.filamentDetectionStatus in 0..1 && e.filamentDetectionStatus == detection
        }
        return if (ok) detection else -1
    }

    private fun publishFaults(observation: FaultObservation) = synchronized(lock) {
        val previous = mutableFaults.value
        if (connected && observation !== previous) {
            mutableFaults.value = observation
            // Owners can latch restrictions before the reader accepts a rapid clear.
            if (observation.emergency !== previous?.emergency)
                observation.emergency?.let { scope.coroutineContext[EmergencyObserver]?.onEmergency?.invoke(it) }
            onFaults(observation)
            stage?.onFaults?.invoke(observation)
        }
    }

    private suspend fun dispatch(frame: SacpFrame) {
        // A400 subscription_timer_cb emits independently sequenced ACK frames.
        // These are reports, not controller requests or responses to an app request.
        when {
            ControllerStateReports.matches(frame) -> {
                if (!acceptReportSequence(CONTROLLER_NODE, frame.sequence)) return
                val report = ControllerStateReports.decode(frame.payload)
                observeControllerSequence(frame.sequence)
                synchronized(lock) {
                    if (connected) {
                        val packet = TelemetryReport(frame.sequence, listOf(report))
                        if (report.mode == ControllerMode.EMERGENCY_STOP) observeEmergencyStop()
                        // Safety owners observe every fresh transition synchronously; StateFlow may conflate it.
                        onControllerState(report)
                        stage?.onControllerState?.invoke(report)
                        // nextControllerState() can resume immediately on a different thread.
                        // Publish only after the workflow has applied its guards for this packet.
                        mutableControllerReports.value = packet
                        controllerStateSignal.value = packet
                    }
                }
                return
            }
            FdmReports.matches(frame) -> {
                if (!acceptReportSequence(FDM_NODE, frame.sequence)) return
                val reports = FdmReports.decode(frame.payload)
                observeControllerSequence(frame.sequence)
                synchronized(lock) {
                    if (!connected) return@synchronized
                    val waiter = sensorReport
                    var allValid = true
                    var waiterMatches = 0
                    var waiterDetection = -1
                    for (i in reports.indices) {
                        val report = reports[i]
                        val detection = validFdmExtrudersReport(report.extruders)
                        if (detection < 0) allValid = false
                        if (waiter != null && report.key == waiter.moduleKey) {
                            waiterMatches++
                            waiterDetection = detection
                        }
                    }
                    mutableFdmReports.value = TelemetryReport(frame.sequence, if (allValid) reports else emptyList())
                    if (waiter != null && waiterMatches == 1) {
                        if (waiterDetection < 0) waiter.result.completeExceptionally(ProtocolException("Invalid shared filament detection report"))
                        else waiter.result.complete(waiterDetection == 0)
                    }
                }
                return
            }
            BedReports.matches(frame) -> { dispatchReport(frame, BED_NODE, mutableBedReports, BedReports::decode) { r ->
                if (r.all { it.workMode in 0..1 && checkUniqueIndices(it.zones, 2..2, { z -> z.index }) { z -> z.targetTemperature in 0..110 } }) r else emptyList()
            }; return }
            EnclosureReports.matches(frame) -> { dispatchReport(frame, ENCLOSURE_NODE, mutableEnclosureReports, EnclosureReports::decode); return }
            LaserSafetyReports.matches(frame) -> { dispatchReport(frame, LASER_SAFETY_NODE, mutableLaserSafetyReports, LaserSafetyReports::decode); return }
            DryerReports.matches(frame) -> { dispatchReport(frame, DRYER_NODE, mutableDryerReports, DryerReports::decode); return }
            FanReports.matches(frame) -> { dispatchReport(frame, FAN_NODE, mutableFanReports, FanReports::decode) { r ->
                if (r.all { checkUniqueIndices(it.fans, 2..3, { f -> f.index }) { f -> f.type == if (f.index == it.fans.lastIndex) 2 else f.index } }) r else emptyList()
            }; return }
        }
        if (frame.attribute == 1 && frame.commandSet == 0xa0 && frame.commandId == 0xa1) {
            // Native probing reuses the initiating app request sequence for every point.
            // Validate and forward every report; do not ACK it or advance the controller clock.
            CalibrationCommands.decodeBedProbeProgress(frame.payload)
            forwardFrame(frame)
            return
        }
        if (frame.attribute == 1 && frame.commandSet == (JOB_PROGRESS_NODE ushr 8) && frame.commandId == (JOB_PROGRESS_NODE and 0xff)) {
            if (!acceptReportSequence(JOB_PROGRESS_NODE, frame.sequence)) return
            observeControllerSequence(frame.sequence)
            forwardFrame(frame)
            return
        }
        if (frame.attribute != 0) return
        val previousSequence = latestControllerSequence
        observeControllerSequence(frame.sequence)
        // Camera-equipped heads follow 12:01 with an independent, synchronous 12:06
        // request. ACK retries too, without giving an old address a fresh timestamp.
        if (frame.receiverId == 2 && frame.senderId == 1 && frame.commandSet == 0x12 && frame.commandId == 6) {
            val camera = LaserCameraAddress.decode(frame.payload)
            val reply = frame.copy(receiverId = 1, senderId = 2, attribute = 1, payload = byteArrayOf(0))
            checkNotNull(link).send(SacpCodec.encode(reply))
            synchronized(lock) {
                if (connected && latestControllerSequence == frame.sequence &&
                    previousSequence != frame.sequence) {
                    mutableLaserCameraReports.value = TelemetryReport(frame.sequence, listOf(camera))
                }
            }
            return
        }
        if (FaultNotifications.matches(frame)) {
            val previous = faultReceiver.observation
            val observation = faultReceiver.receive(frame) { checkNotNull(link).send(it) }
            if (observation != null && observation !== previous) publishFaults(observation)
            return
        }
        val slot = synchronized(lock) { completionSlots[frameKey(frame.commandSet, frame.commandId)] }
        if (frame.commandSet == 1 && frame.commandId == 4 && synchronized(lock) {
            slot?.pending?.sent != true && slot?.lastResponse?.request?.sequence != frame.sequence
        }) {
            restartCompletion.decode(frame.payload)
            // This announces an imminent reset, not successful reboot. The UART may
            // remain open; invalidate state before acknowledging or accepting more work.
            val message = "Controller announced restart; reconnect and inspect machine state"
            lost(message)
            checkNotNull(link).send(SacpCodec.encode(restartCompletion.acknowledge(frame)))
            throw ProtocolException(message)
        }
        if (slot != null) {
            val previous = slot.lastResponse
            if (previous?.request?.sequence == frame.sequence) {
                check(previous.request.payload.contentEquals(frame.payload)) { "Controller reused a sequence with different payload" }
                checkNotNull(link).send(previous.bytes)
                return
            }
            slot.completion.decode(frame.payload)
            val encoded = SacpCodec.encode(slot.completion.acknowledge(frame))
            checkNotNull(link).send(encoded)
            slot.lastResponse = CachedResponse(frame, encoded)
            synchronized(lock) {
                if (!slot.notifications[frame.sequence]) {
                    slot.notifications.set(frame.sequence)
                    if (connected) slot.pending?.takeIf { it.sent }?.result?.complete(frame.payload)
                }
            }
            return
        }
        forwardFrame(frame)
    }

    private fun acceptReportSequence(node: Int, sequence: Int): Boolean {
        val previous = reportSequences[node]
        if (previous != null && !isNewerSequence(sequence, previous)) return false
        reportSequences[node] = sequence
        return true
    }

    /** Controller requests and subscription reports share channel.seq (uint16).
     * Forward serial-number ordering advances through wrap; stale retries do not.
     * The half-range is intrinsic to serial-number arithmetic, not a timing/cache policy.
     */
    private fun observeControllerSequence(sequence: Int) = synchronized(lock) {
        faultReceiver.observeSequence(sequence)
        val previous = latestControllerSequence
        if (previous == null) latestControllerSequence = sequence
        else if (isNewerSequence(sequence, previous)) {
            val distance = (sequence - previous) and 0xffff
            // Retire only slots reached in the new cycle. Retries just behind
            // the watermark still need their old ACK and duplicate guard.
            requestHistories.values.forEach { it.retire(previous, sequence) }
            retireSequences(previous, sequence)
            stage?.retireSequences?.invoke(previous, sequence)
            completionSlots.values.forEach {
                it.notifications.clearSequenceRange(previous, sequence)
                if (it.lastResponse?.let { cached -> ((cached.request.sequence - previous) and 0xffff) in 1..distance } == true) it.lastResponse = null
            }
            latestControllerSequence = sequence
        }
    }

    private fun lost(message: String) = synchronized(lock) {
        connectionState.value = false
        controllerStateSignal.value = DISCONNECTED
        remote?.invalidate(message)
        mutableControllerReports.value = null; mutableFdmReports.value = null
        mutableBedReports.value = null; mutableFanReports.value = null
        mutableDryerReports.value = null; mutableEnclosureReports.value = null
        mutableLaserCameraReports.value = null; mutableLaserSafetyReports.value = null
        mutableFaults.value = null
        completionSlots.values.forEach { it.pending?.result?.completeExceptionally(IllegalStateException(message)) }
        sensorReport?.result?.completeExceptionally(IllegalStateException(message))
        subscriptions.values.forEach { it.completeExceptionally(IllegalStateException(message)) }
        onLost(message)
        stage?.onLost?.invoke(message)
    }
}
