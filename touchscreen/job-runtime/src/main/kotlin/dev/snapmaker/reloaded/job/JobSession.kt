package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.jobs.GcodeBatch
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.JobMetadataReader
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.EmergencyObservation
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.control.ControllerRequestHistory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val ACTIVE_STREAM_PHASES = setOf(JobPhase.STARTING, JobPhase.RECOVERING, JobPhase.WORKING, JobPhase.PAUSING, JobPhase.PAUSED, JobPhase.RESUMING, JobPhase.STOPPING)
private val STOPPABLE_PHASES = setOf(JobPhase.STARTING, JobPhase.RECOVERING, JobPhase.WORKING, JobPhase.PAUSING, JobPhase.PAUSED, JobPhase.RESUMING, JobPhase.FAILED)
private val ADJUSTABLE_PHASES = setOf(JobPhase.WORKING, JobPhase.PAUSED)
private val NON_CURSOR_PHASES = setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.STARTING, JobPhase.RECOVERING)
private val NON_RUNNING_ISSUE_PHASES = setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.UNKNOWN, JobPhase.COMPLETED, JobPhase.STOPPED)
private val TERMINAL_OR_IDLE_PHASES = setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED, JobPhase.UNKNOWN)
private val WORKFLOW_SELECT_PHASES = setOf(JobPhase.EMPTY, JobPhase.COMPLETED, JobPhase.STOPPED)
private val PRINT_SELECT_PHASES = setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED)
private val START_REJECTED_CODES = setOf(6, 9, 204, 214)
private val STOP_REJECTED_CODES = setOf(9, 11, 206)
private val STOP_RETRYABLE_PHASES = setOf(JobPhase.WORKING, JobPhase.PAUSED, JobPhase.FAILED)
private val REMOTE_FORWARD_ACTIONS = setOf(JobAction.PAUSE, JobAction.RESUME, JobAction.STOP)
private val REFILL_RESTRICTIONS = setOf(0, 1, 2, 8, 10)
private val EMPTY_PHASE = setOf(JobPhase.EMPTY)
private val READY_PHASE = setOf(JobPhase.READY)
private val WORKING_PHASE = setOf(JobPhase.WORKING)
private val PAUSED_PHASE = setOf(JobPhase.PAUSED)
private val EMPTY_OR_READY_PHASES = setOf(JobPhase.EMPTY, JobPhase.READY)
private val READY_OR_PAUSED_PHASES = setOf(JobPhase.READY, JobPhase.PAUSED)
private val PAUSED_OR_RESUMING_PHASES = setOf(JobPhase.PAUSED, JobPhase.RESUMING)
private val COMPLETED_OR_STOPPED_PHASES = setOf(JobPhase.COMPLETED, JobPhase.STOPPED)
private val TRANSITIONAL_PHASES = setOf(JobPhase.STARTING, JobPhase.RECOVERING, JobPhase.PAUSING, JobPhase.RESUMING)
private val UNREVIEWED_MACHINING_ACTIONS = setOf(JobAction.PAUSE, JobAction.STOP)
private val FILE_VALIDATION_ACTIONS = setOf(JobAction.START, JobAction.RECOVER)

// emergency_handler.cpp calls can_start_work before heat or motion. A later
// 0x18 failure may already have moved the machine, even with the same code.
internal fun retryableRecoveryAck(action: JobAction, result: Int, completion: Int?, stopObserved: Boolean) =
    action == JobAction.RECOVER && completion == null && !stopObserved && (result == 222 || result == 227)

internal data class ActionCompletionOutcome(val phase: JobPhase, val clearPauseIssue: Boolean, val startRunout: Boolean, val error: String?)

internal fun classifyActionCompletion(
    action: JobAction, previous: JobPhase, workType: WorkType?, result: Int, stopObserved: Boolean,
): ActionCompletionOutcome {
    // client_node.cpp::req_resume_job ACKs first; req_resume/can_resume_work reject before entering RESUMING.
    val resumeRejected = action == JobAction.RESUME && previous == JobPhase.PAUSED && (result == 9 || result in 216..222 || result == 227)
    val startFromReady = action == JobAction.START && previous == JobPhase.READY
    val startRejected = startFromReady && (result in START_REJECTED_CODES || result in 216..222 || result == 227)
    val pauseRejected = action == JobAction.PAUSE && result == 9
    val stopRejected = action == JobAction.STOP && result in STOP_REJECTED_CODES
    val phase = when {
        startRejected -> JobPhase.READY
        startFromReady && result == 13 -> JobPhase.UNKNOWN
        resumeRejected -> JobPhase.PAUSED
        pauseRejected -> JobPhase.WORKING
        stopRejected && (stopObserved || result == 11) -> JobPhase.STOPPING
        stopRejected && result == 9 -> if (previous in STOP_RETRYABLE_PHASES) previous else JobPhase.UNKNOWN
        result != 0 -> JobPhase.FAILED
        else -> when (action) {
            JobAction.START, JobAction.RESUME, JobAction.RECOVER -> JobPhase.WORKING
            JobAction.PAUSE -> JobPhase.PAUSED
            JobAction.STOP -> JobPhase.STOPPED
        }
    }
    val error = when {
        result == 0 -> null
        startRejected -> "Controller rejected START ($result)"
        resumeRejected -> "Controller rejected RESUME ($result)"
        pauseRejected || stopRejected -> "Controller rejected ${action.name} ($result)"
        else -> "Controller completion failed ($result)"
    }
    return ActionCompletionOutcome(phase, action == JobAction.RESUME && result == 0, workType == WorkType.FDM && startRejected && result == 222, error)
}

enum class JobPhase { EMPTY, READY, STARTING, RECOVERING, WORKING, PAUSING, PAUSED, RESUMING, STOPPING, STOPPED, COMPLETED, FAILED, UNKNOWN }
data class JobState(
    val connected: Boolean = false,
    val phase: JobPhase = JobPhase.EMPTY,
    val identity: JobIdentity? = null,
    val servedThroughLine: Long? = null,
    val consumedLines: Long? = null,
    val issueCode: Int? = null,
    val resultCode: Int? = null,
    val error: String? = null,
    val emergencyStopReported: Boolean = false,
    val emergencyStopObservation: EmergencyObservation? = null,
    // Start reports runout in its completion. Recovery can refuse before accepting the request.
    val startRunout: Boolean = false,
    val recoveryRefused: Boolean = false,
) {
    val idleRunout get() = startRunout || recoveryRefused && resultCode == 222
    val canRefill get() = identity?.workType == WorkType.FDM && connected && !emergencyStopReported && (phase == JobPhase.PAUSED || phase == JobPhase.READY && idleRunout)
}

/** One peer0 action admission; duplicate requests must replay only their cached native ACK. */
class RemoteJobForward internal constructor(
    val duplicate: Boolean,
    val cachedReply: SacpFrame?,
    val receipt: JobActionReceipt,
    private val guard: () -> Unit,
    private val failure: suspend (Throwable) -> Unit,
) {
    fun dispatchGuard() = guard()
    suspend fun failed(cause: Throwable) = failure(cause)
}

/** Local job protocol owner. Inactive artifact handoff retains the connection and duplicate history. */
class JobSession internal constructor(
    private val controller: ControllerSession,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val beforeAction: suspend (JobAction, JobIdentity) -> Unit = { _, _ -> },
    private val guardAction: (JobAction) -> Unit,
    private val guardAdjustment: () -> Unit = {},
    private val onAdjustmentSent: () -> Unit = {},
) {
    companion object {
        fun create(
            scope: CoroutineScope,
            transportFactory: () -> ByteTransport,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            beforeAction: suspend (JobAction, JobIdentity) -> Unit = { _, _ -> },
        ): JobSession = create(ControllerLease.owned(scope, transportFactory, ioDispatcher), ioDispatcher, beforeAction)

        fun create(lease: ControllerLease, ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            beforeAction: suspend (JobAction, JobIdentity) -> Unit = { _, _ -> }): JobSession {
            val job = JobSession(lease.controller, ioDispatcher, beforeAction, guardAction = {})
            job.lease = lease
            lease.callbacks(onConnected = { job.connected() }, onLost = { job.lost(it) },
                onFaults = { job.observeEmergency(it.emergency) }, onFrame = { job.dispatch(it) })
            return job
        }
    }
    private var lease: ControllerLease? = null

    private val mutableState = MutableStateFlow(JobState())
    val state: StateFlow<JobState> = mutableState.asStateFlow()
    /** Borrow the existing reader for remote routes; this job session still owns connection teardown. */
    val controllerSession: ControllerSession get() = controller
    private val lock: Any get() = controller
    val fdmReports = controller.fdmReports
    val bedReports = controller.bedReports
    val fanReports = controller.fanReports
    private val lifecycle = Mutex()
    private val batchLock = Any()
    private var batchReaderArtifact: JobArtifact? = null
    private var batchReader: JobArtifact.BatchReader? = null
    private var artifact: JobArtifact? = null
    private var recoverySelection = false
    private var review: MachiningReview? = null
    private var startedSetup: MachiningReview? = null
    private var machiningAdmission: (MachiningReview) -> Unit = {}
    private var closed = false
    private data class Operation(val action: JobAction, val previous: JobPhase, val remote: Boolean = false, var accepted: Boolean = false,
        var completion: Int? = null, var stopObserved: Boolean = false, var sent: Boolean = false,
        val receipt: JobActionReceipt = JobActionReceipt(action))
    private var operation: Operation? = null
    private var pendingOperations = 0
    private data class RemoteOperation(val request: SacpFrame, val pending: Operation, var reply: SacpFrame? = null)
    private val remoteRequests = mutableMapOf<Pair<Int, Int>, RemoteOperation>()
    private var remoteRequestSequence: Int? = null
    private val filament = checkNotNull(FdmCommands.extrude(0, ExtrusionOrder.EXTRUDE_THEN_RETRACT,
        ExtrusionStep(100, 240), ExtrusionStep(0, 0)).completion)
    private val history = controller.requestHistory(JobWire.COMMAND_SET)
    private val notifications get() = history.notifications
    private val lastResponses get() = history.replies

    suspend fun select(artifact: JobArtifact) = selectArtifact(artifact, null)

    /** Coordinator-only selection after connection or a terminal job. Native readiness belongs to the coordinator. */
    internal suspend fun selectWorkflowArtifact(artifact: JobArtifact) = selectArtifact(artifact, WORKFLOW_SELECT_PHASES)

    /** The retained owner supplies fresh idle/recovery admission before replacing its inactive workspace. */
    suspend fun selectForPrint(artifact: JobArtifact) = selectArtifact(artifact, PRINT_SELECT_PHASES)

    /** First artifact after explicit recovery discovery; recover() rechecks the native file identity. */
    suspend fun selectRecoveryArtifact(artifact: JobArtifact) = selectArtifact(artifact, EMPTY_PHASE, recovery = true)

    private suspend fun selectArtifact(artifact: JobArtifact, phases: Set<JobPhase>?, recovery: Boolean = false) = lifecycle.withLock {
        fun requireSelectable() {
            if (phases == null) {
                check(!state.value.connected && this.artifact == null && !closed) {
                    "Initial selection requires an unopened session; use retained print selection after connecting"
                }
            } else {
                check(!closed && state.value.connected && controller.connected &&
                    state.value.phase in phases && (state.value.phase != JobPhase.EMPTY || this.artifact == null) &&
                    operation == null && pendingOperations == 0) {
                    "Workflow artifact selection requires a connected empty or terminal job without pending operations"
                }
            }
        }
        synchronized(lock) { requireSelectable() }
        withContext(ioDispatcher) { artifact.validateIdentity() }
        synchronized(lock) {
            requireSelectable()
            recoverySelection = recovery
            review = null; startedSetup = null; this.artifact = artifact
            mutableState.value = if (phases == null) JobState(phase = JobPhase.READY, identity = artifact.identity)
            else JobState(connected = true, phase = JobPhase.READY, identity = artifact.identity,
                emergencyStopReported = state.value.emergencyStopReported,
                emergencyStopObservation = state.value.emergencyStopObservation)
        }
        closeBatchReader()
    }

    private fun readBatch(selected: JobArtifact, startLine: Long, byteLimit: Int): GcodeBatch = synchronized(batchLock) {
        if (batchReaderArtifact !== selected) {
            batchReader?.close()
            batchReader = selected.openBatchReader()
            batchReaderArtifact = selected
        }
        return checkNotNull(batchReader).batch(startLine, byteLimit)
    }

    private fun closeBatchReader() = synchronized(batchLock) {
        try { batchReader?.close() } finally { batchReader = null; batchReaderArtifact = null }
    }

    suspend fun connect() = lifecycle.withLock {
        check(!closed)
        checkNotNull(lease) { "The coordinator owns this job connection" }.connect()
    }

    /** Ordinary print preparation must not replace the file record for an already active controller. */
    suspend fun requireIdleController() {
        controller.subscribeControllerState()
        controller.nextControllerState()
        synchronized(lock) {
            check(!closed && controller.connected && state.value.connected)
            val current = controller.controllerReports.value?.records?.singleOrNull()
            check(current?.mode == ControllerMode.IDLE && !current.motionQueued) {
                "Controller must report fresh idle state without queued motion"
            }
        }
    }

    suspend fun reviewMachining(): MachiningReview = lifecycle.withLock {
        val current = state.value
        val selected = synchronized(lock) {
            review = null
            check(current.connected && !current.emergencyStopReported && current.phase in READY_OR_PAUSED_PHASES)
            checkNotNull(artifact)
        }
        val metadata = withContext(ioDispatcher) {
            selected.validateIdentity()
            JobMetadataReader.read(selected.directory.resolve("original.gcode")).also {
                if (it.isRotate != true) requireFlatCommands(selected.directory.resolve("canonical.gcode"))
            }
        }
        val checkpoint = if (current.phase == JobPhase.READY && recoverySelection)
            machiningCheckpoint(selected.identity) else null
        val checked = controller.inspectMachining(selected.identity, metadata, current.phase,
            checkBounds = checkpoint != null || current.phase != JobPhase.READY, checkpoint = checkpoint)
        synchronized(lock) {
            check(state.value.connected && state.value.phase == current.phase && !state.value.emergencyStopReported)
            if (current.phase == JobPhase.PAUSED) check(startedSetup?.sameSetup(checked) == true) {
                "The tool, rotary module or work origin changed since Start"
            }
            review = checked
        }
        checked
    }

    /** Consume one local confirmation. No file batches or durable intent until the checks pass. */
    suspend fun confirmMachining(confirmed: MachiningReview, admitted: (MachiningReview) -> Unit = {},
        beforeSend: () -> Unit = {}): JobActionReceipt {
        val action = when {
            confirmed.checkpoint != null -> JobAction.RECOVER
            confirmed.phase == JobPhase.READY -> JobAction.START
            else -> JobAction.RESUME
        }
        return act(action, setOf(confirmed.phase), beforeSend, machining = confirmed, guardMachining = admitted)
    }

    suspend fun start(beforeSend: () -> Unit = {}) = act(JobAction.START, READY_PHASE, beforeSend)

    /** Bed selection can change targets, so it follows durable Start intent and precedes AC03. */
    suspend fun start(bedKey: Int, mode: BedHeatMode, beforeSend: () -> Unit = {}) = act(JobAction.START, READY_PHASE, beforeSend) { guard ->
        val status = ReadOnlyCommands.bedStatus(bedKey)
        suspend fun read() = status.decodeResponse(request(status.commandSet, status.commandId, status.payload, guard))
        val before = read()
        check(before.key == bedKey && before.workMode in 0..1 && before.zones.map { it.index }.sorted() == listOf(0, 1) &&
            before.zones.all { it.targetTemperature in 0..110 }) { "Invalid bed status before Start" }
        val center = before.zones.single { it.index == 0 }.targetTemperature
        val command = BedCommands.heatMode(bedKey, mode)
        check(controller.immediateCommand(command) { guard() } == 0) {
            "Controller rejected bed mode before Start"
        }
        val expected = if (mode == BedHeatMode.GLOBAL) listOf(center.coerceAtMost(80), center.coerceAtMost(80)) else listOf(center, 0)
        val actual = read()
        check(actual.key == bedKey && actual.workMode == mode.wireValue &&
            actual.zones.sortedBy { it.index }.map { it.index to it.targetTemperature } == expected.mapIndexed { index, target -> index to target }) {
            "Bed mode readback mismatch; targets may have changed, job was not started"
        }
    }


    /** Explicit power-loss preflight. The query itself can invalidate a mismatched controller record. */
    suspend fun recoveryInfo(): RecoveryInfo = JobWire.decodeRecoveryInfo(request(0xac, 7, byteArrayOf()))

    /** Empty or prepared session only. Caller must persist explicit decline intent before sending. */
    suspend fun clearRecovery(): Int {
        val command = JobWire.clearRecovery()
        return JobWire.immediateResult(request(command.commandSet, command.commandId, command.payload) {
            synchronized(lock) {
                check(state.value.phase in EMPTY_OR_READY_PHASES && operation == null && pendingOperations == 0) {
                    "Recovery clearing requires an empty or prepared session without pending operations"
                }
            }
        })
    }

    suspend fun recover(): JobActionReceipt {
        val selected = synchronized(lock) {
            check(state.value.connected && state.value.phase == JobPhase.READY)
            checkNotNull(artifact)
        }
        check(selected.identity.workType == WorkType.FDM) { "Power-loss recovery is restricted to FDM" }
        withContext(ioDispatcher) { selected.validateIdentity() }
        val product = query(ReadOnlyCommands.productInfo())
        check(product.model == 3) { "Recovery requires the Artisan controller" }
        val modules = query(ReadOnlyCommands.modules())
        val headId = modules.onlyHead().deviceId
        check(headId == 0 || headId == 13) { "Recovery requires one online FDM toolhead" }
        if (state.value.recoveryRefused) requireIdleController()
        requireMatchingRecovery(selected.identity)
        // Firmware08 additionally validates the saved device ID and machine permission.
        // Keep those rejections and separate18 completion authoritative.
        return act(JobAction.RECOVER, READY_PHASE)
    }

    private suspend fun machiningCheckpoint(identity: JobIdentity): MachiningCheckpoint {
        check(controller.hasVersionedInventory) {
            "This controller cannot verify the saved machining origin. CNC and laser recovery requires Reloaded firmware."
        }
        requireIdleController()
        requireMatchingRecovery(identity)
        return JobWire.machiningCheckpoint(request(0xac, 7, byteArrayOf(1)), identity)
    }

    private suspend fun requireMatchingRecovery(identity: JobIdentity) {
        val saved = recoveryInfo()
        check(saved.result == 0) { "Controller recovery record unavailable (${saved.result})" }
        check(saved.md5 == identity.originalMd5 && saved.fileName == identity.fileName) { "Recovery artifact identity does not match the controller" }
    }

    /** Retry lookup also remains available while a terminal record is being settled. */
    fun replayRemoteForward(frame: SacpFrame): RemoteJobForward? = synchronized(lock) {
        if (frame.receiverId != 1 || frame.senderId != 0 || frame.attribute != 0 || frame.commandSet != 0xac) return@synchronized null
        val previous = remoteRequests[frame.commandId to frame.sequence] ?: return@synchronized null
        check(previous.request.payload.contentEquals(frame.payload)) { "Remote reused a print sequence with different payload" }
        RemoteJobForward(true, previous.reply, previous.pending.receipt, { error("Duplicate remote action must not be forwarded") }, {})
    }

    /** Persist intent before forwarding an unchanged peer0 request. No replacement screen2 request is sent. */
    suspend fun prepareRemoteForward(frame: SacpFrame, beforeSend: () -> Unit = {}): RemoteJobForward? {
        if (frame.receiverId != 1 || frame.senderId != 0 || frame.attribute != 0) return null
        beforeSend()
        check(frame.commandSet != JobWire.COMMAND_SET || (frame.commandId != 3 && frame.commandId != 8)) {
            "Raw remote Start and recovery are not admitted"
        }
        val action = JobAction.entries.singleOrNull { it.requestCommand == frame.commandId && it in REMOTE_FORWARD_ACTIONS }
            ?.takeIf { frame.commandSet == JobWire.COMMAND_SET }
        val previous = synchronized(lock) {
            check(state.value.identity?.workType.let { it == null || it == WorkType.FDM } || action == JobAction.STOP ||
                action == JobAction.PAUSE || frame.isMachiningQuery()) {
                "Remote control unavailable during machining"
            }
            observeRemoteRequestSequence(frame.sequence)
            if (action == null) return null
            require(frame.payload.isEmpty()) { "Remote print action requires an empty request" }
            remoteRequests[frame.commandId to frame.sequence]
        }
        if (previous != null) {
            check(previous.request.payload.contentEquals(frame.payload)) { "Remote reused a print sequence with different payload" }
            return RemoteJobForward(true, previous.reply, previous.pending.receipt, { error("Duplicate remote action must not be forwarded") }, {})
        }
        val selectedAction = checkNotNull(action)
        val phases = when (selectedAction) {
            JobAction.PAUSE -> WORKING_PHASE
            JobAction.RESUME -> PAUSED_PHASE
            JobAction.STOP -> STOPPABLE_PHASES
            else -> error("Unsupported remote action")
        }
        val selected = synchronized(lock) {
            requireAction(selectedAction, phases)
            checkNotNull(artifact).also { pendingOperations++ }
        }
        try {
            beforeAction(selectedAction, selected.identity)
            beforeSend()
            val pending = synchronized(lock) {
                requireAction(selectedAction, phases)
                beforeSend()
                Operation(selectedAction, state.value.phase, remote = true).also {
                    interruptOperation("Superseded by remote ${selectedAction.name}")
                    operation = it
                    remoteRequests[frame.commandId to frame.sequence] = RemoteOperation(frame.copy(payload = frame.payload.copyOf()), it)
                    mutableState.value = state.value.copy(phase = pendingPhase(selectedAction), error = null, resultCode = null, startRunout = false, recoveryRefused = false)
                }
            }
            return RemoteJobForward(false, null, pending.receipt, {
                synchronized(lock) {
                    requireAction(selectedAction, setOf(pendingPhase(selectedAction)))
                    check(operation === pending && !pending.sent) { "Remote action is superseded or already sent" }
                    beforeSend()
                    pending.sent = true
                }
            }, { cause ->
                synchronized(lock) {
                    pending.receipt.fail(cause)
                    if (operation === pending) {
                        operation = null
                        mutableState.value = state.value.copy(phase = if (pending.sent) JobPhase.UNKNOWN else pending.previous,
                            error = cause.message ?: "Remote print action failed")
                    }
                }
                if (pending.sent) withContext(NonCancellable) { abort() }
            })
        } finally { synchronized(lock) { pendingOperations-- } }
    }

    /** Called before delivery to Luban. Observes native replies without acknowledging peer0 completions. */
    fun observeRemoteFrame(frame: SacpFrame) = synchronized(lock) {
        if (!state.value.connected || frame.receiverId != 0 || frame.senderId != 1 || frame.commandSet != JobWire.COMMAND_SET) return@synchronized
        if (frame.attribute == 1) {
            val remote = remoteRequests[frame.commandId to frame.sequence] ?: return@synchronized
            if (!remote.pending.sent || remote.reply != null) return@synchronized
            val result = JobWire.immediateResult(frame.payload)
            remote.reply = frame.copy(payload = frame.payload.copyOf())
            val pending = remote.pending
            if (operation !== pending) return@synchronized
            if (result == 0) {
                pending.accepted = true
                pending.completion?.let { complete(pending, it) }
            } else {
                operation = null
                mutableState.value = state.value.copy(phase = pending.previous, resultCode = result,
                    error = "Controller rejected remote ${pending.action.name} ($result)")
                pending.receipt.confirm(result)
            }
        } else if (frame.attribute == 0) {
            val action = JobWire.completionAction(frame.commandId) ?: return@synchronized
            if (notifications[frame.sequence]) return@synchronized
            notifications.set(frame.sequence)
            operation?.takeIf { pending -> pending.action == action && pending.sent && pending.remote }?.let {
                it.completion = JobWire.decodeCompletion(frame.payload)
                if (it.accepted) complete(it, checkNotNull(it.completion))
            }
        }
    }

    /** Losing Luban before native completion is not completion evidence and never causes a replay. */
    fun remoteDisconnected(reason: String) = synchronized(lock) {
        val pending = operation?.takeIf { it.remote }
        remoteRequests.clear()
        remoteRequestSequence = null
        if (pending != null) {
            pending.receipt.fail(IllegalStateException(reason))
            operation = null
            mutableState.value = state.value.copy(phase = if (pending.sent) JobPhase.UNKNOWN else pending.previous, error = reason)
        }
    }

    private fun observeRemoteRequestSequence(sequence: Int) {
        val previous = remoteRequestSequence
        if (previous == null) remoteRequestSequence = sequence
        else if (((sequence - previous) and 0xffff) in 1..0x7fff) {
            val distance = (sequence - previous) and 0xffff
            remoteRequests.keys.removeAll { ((it.second - previous) and 0xffff) in 1..distance }
            remoteRequestSequence = sequence
        }
    }

    private fun pendingPhase(action: JobAction) = when (action) {
        JobAction.START -> JobPhase.STARTING
        JobAction.RECOVER -> JobPhase.RECOVERING
        JobAction.PAUSE -> JobPhase.PAUSING
        JobAction.RESUME -> JobPhase.RESUMING
        JobAction.STOP -> JobPhase.STOPPING
    }

    suspend fun pause() = act(JobAction.PAUSE, WORKING_PHASE)
    suspend fun resume(beforeSend: () -> Unit = {}) = act(JobAction.RESUME, PAUSED_PHASE, beforeSend)
    suspend fun stop() = act(JobAction.STOP, STOPPABLE_PHASES)

    suspend fun readPercent(kind: PrintAdjustment, moduleKey: Int): PercentReply =
        JobTuningWire.decodeReply(request(0xac, kind.getCommand, JobTuningWire.get(moduleKey, kind)), moduleKey)

    suspend fun setPercent(kind: PrintAdjustment, moduleKey: Int, extruder: Int, percent: Int): Int {
        require(percent in kind.operatorRange) { "Percentage is outside the stock A400 adjustment range" }
        return adjustment {
            JobWire.immediateResult(request(0xac, kind.setCommand, JobTuningWire.set(moduleKey, extruder, percent), ::requireAdjustable))
        }
    }

    suspend fun setNozzleTemperature(moduleKey: Int, extruder: Extruder, celsius: Int): Int {
        require(celsius >= 0)
        return adjust(FdmCommands.temperature(moduleKey, extruder, celsius))
    }

    suspend fun setBedTemperature(moduleKey: Int, celsius: Int): Int =
        adjust(BedCommands.temperatureWithMode(moduleKey, celsius, null))

    suspend fun setFan(moduleKey: Int, fan: FdmFan, speed: Int): Int =
        adjust(FdmCommands.fan(moduleKey, fan, speed))

    suspend fun setEnclosureLight(moduleKey: Int, percent: Int): Int = accessory(EnclosureCommands.light(moduleKey, percent))
    suspend fun setEnclosureFan(moduleKey: Int, percent: Int): Int = accessory(EnclosureCommands.fan(moduleKey, percent))
    suspend fun setPurifierGear(moduleKey: Int, gear: PurifierGear): Int = accessory(PurifierCommands.gear(moduleKey, gear))
    suspend fun setPurifierEnabled(moduleKey: Int, enabled: Boolean): Int = accessory(PurifierCommands.enabled(moduleKey, enabled))

    private fun requireMachining(setup: MachiningReview, phase: JobPhase) = synchronized(lock) {
        val current = state.value
        check(!closed && current.connected && !current.emergencyStopReported && current.phase == phase &&
            current.identity == setup.identity && startedSetup === setup) { "Machining job changed" }
        check(controller.controllerReports.value.fresh().mode == phase.machiningMode()) { "Controller mode changed" }
        machiningAdmission(setup)
    }

    private suspend fun accessory(command: ControllerCommand<Unit>): Int {
        val setup = synchronized(lock) { startedSetup } ?: return adjust(command)
        val phase = state.value.phase
        val guard = { requireMachining(setup, phase) }
        return adjustment(guard) {
            command.decodeImmediateResult(request(command.commandSet, command.commandId, command.payload, guard))
        }
    }

    suspend fun machiningTelemetry(): MachiningTelemetry {
        val setup = synchronized(lock) { checkNotNull(startedSetup) }
        val phase = state.value.phase
        requireMachining(setup, phase)
        return controller.readMachining(setup, phase).also { requireMachining(setup, phase) }
    }

    suspend fun adjustMachining(previous: MachiningTelemetry, kind: MachiningAdjustment, value: Int): MachiningTelemetry {
        val setup = previous.setup
        val guard = {
            requireMachining(setup, previous.phase)
            check(previous.fresh) { "Machining data expired" }
            setup.guardOutput(controller, previous.phase.machiningMode())
        }
        return adjustment(guard) {
            val live = machiningTelemetry()
            check(live.setup === setup && live.phase == previous.phase)
            val result = when (kind) {
                MachiningAdjustment.SPEED -> {
                    require(value in PrintAdjustment.FEEDRATE.operatorRange)
                    check(live.workSpeed == previous.workSpeed) { "Work speed changed" }
                    JobWire.immediateResult(request(JobWire.COMMAND_SET, PrintAdjustment.FEEDRATE.setCommand,
                        JobTuningWire.set(setup.head.key, 0, value), guard))
                }
                MachiningAdjustment.SPINDLE -> {
                    check(live.targetRange == previous.targetRange && live.spindleTarget == previous.spindleTarget) {
                        "Spindle target changed"
                    }
                    controller.immediateCommand(live.spindleCommand(value)) { guard() }
                }
            }
            check(result == 0) { "Machining adjustment rejected ($result)" }
            val observed = machiningTelemetry()
            check(observed.setup === setup && observed.phase == previous.phase && when (kind) {
                MachiningAdjustment.SPEED -> observed.workSpeed == value
                MachiningAdjustment.SPINDLE -> observed.targetRange == live.targetRange && observed.spindleTarget == value.toLong()
            }) { "Machining adjustment not confirmed" }
            observed
        }
    }

    suspend fun readLiveZOffsets(moduleKey: Int): ControllerReply<List<ExtruderZOffset>> =
        controller.query(CalibrationCommands.liveZOffsets(moduleKey))

    /** The immediate ACK only accepts the request; a0:19 reports its execution result. */
    suspend fun setLiveZOffset(moduleKey: Int, extruder: Extruder, offset: FixedPoint): Int {
        val command = CalibrationCommands.liveZOffset(moduleKey, extruder, offset)
        return adjustment { controller.completedCommand(command, ::requireAdjustable, onAdjustmentSent).result }
    }

    /** Sets reported targets (zero becomes 210°C), then verifies targets, not heating. */
    suspend fun prepareFilament(moduleKey: Int): FdmStatus =
        refill {
            controller.withCompletionReservation(filament, ::requireRefillable) {
                fun validate(status: FdmStatus) {
                    check(status.key == moduleKey && status.status == 2) { "FDM toolhead unavailable" }
                    val nozzles = status.extruders
                    check(nozzles.size in 1..2 && nozzles.map { it.index }.distinct().size == nozzles.size &&
                        nozzles.all { it.index in nozzles.indices } && nozzles.count { it.activeStatus == 1 } == 1) {
                        "FDM status requires valid unique nozzles and one active nozzle"
                    }
                }
                val observed = query(ReadOnlyCommands.fdmStatus(moduleKey))
                validate(observed)
                if (state.value.idleRunout) check(observed.extruders.all(IdleFilamentControls::recognized)) {
                    "A recognized nozzle is required before heating"
                }
                // These are current reported targets, not retained pre-pause temperatures.
                val targets = observed.extruders.associate { nozzle ->
                    val target = nozzle.targetTemperature
                    check(target in 0.0..(if (observed.extruders.size == 2) 300.0 else 275.0) && target == target.toInt().toDouble()) { "Invalid integral nozzle target" }
                    nozzle.index to if (target == 0.0) 210 else target.toInt()
                }
                for ((index, target) in targets) {
                    val command = FdmCommands.temperature(moduleKey, Extruder.entries.single { it.wireValue == index }, target)
                    val result = command.decodeImmediateResult(request(command.commandSet, command.commandId, command.payload) { synchronized(lock) { requireRefillable(); onAdjustmentSent() } })
                    check(result == 0) { "Controller rejected filament preparation for nozzle $index ($result); targets may be partially changed" }
                }
                val confirmed = query(ReadOnlyCommands.fdmStatus(moduleKey))
                requireRefillable()
                validate(confirmed)
                check(confirmed.extruders.associate { it.index to it.targetTemperature } == targets.mapValues { it.value.toDouble() } &&
                    confirmed.extruders.single { it.activeStatus == 1 }.index == observed.extruders.single { it.activeStatus == 1 }.index) {
                    "Filament preparation readback mismatch; targets may be partially changed"
                }
                confirmed
            }
        }

    /** Loads only the reported active nozzle. Never heats, switches, starts or resumes. */
    suspend fun loadFilament(moduleKey: Int, extruder: Extruder): Int {
        val command = FdmCommands.extrude(moduleKey, ExtrusionOrder.EXTRUDE_THEN_RETRACT,
            ExtrusionStep(100, 240), ExtrusionStep(0, 0))
        return refill {
            controller.completedCommand(command, ::requireRefillable, onAdjustmentSent) {
                val status = query(ReadOnlyCommands.fdmStatus(moduleKey))
                check(status.key == moduleKey && status.status == 2) { "FDM toolhead unavailable" }
                val active = status.extruders.filter { it.activeStatus == 1 }.singleOrNull()
                check(active != null && active.index == extruder.wireValue) { "Requested nozzle is not the sole active nozzle" }
                if (state.value.idleRunout) check(IdleFilamentControls.recognized(active)) { "Nozzle unavailable" }
                check(active.filamentStatus == 0) { "Active nozzle has no filament detected" }
                check(active.targetTemperature > 0 && active.currentTemperature >= maxOf(170.0, active.targetTemperature - 5)) {
                    "Active nozzle is not ready for filament loading"
                }
            }.result
        }
    }

    private suspend fun <T> refill(block: suspend () -> T): T {
        if (state.value.idleRunout) {
            requireIdleController()
            val current = state.value
            if (current.recoveryRefused) requireMatchingRecovery(checkNotNull(current.identity))
            else check(recoveryInfo().result == 208) { "Resolve recovery before loading filament" }
        }
        return adjustment(::requireRefillable, block)
    }

    private fun requireRefillable() = synchronized(lock) {
        check(!closed && state.value.canRefill) { "Refill requires a paused print or a runout refusal" }
        if (state.value.idleRunout) {
            val report = controller.controllerReports.value?.records?.singleOrNull()
            check(report?.mode == ControllerMode.IDLE && !report.motionQueued) { "Controller must remain idle for refill" }
            // Union of the idle nozzle heating and extrusion restrictions, including unknown bans.
            check(controller.faults.value?.restrictions.orEmpty().none {
                it in REFILL_RESTRICTIONS || it !in 0..5 && it !in 8..14
            }) { "Controller restrictions block refill" }
        }
        guardAdjustment()
    }

    suspend fun readFilamentDetection(moduleKey: Int): Boolean = controller.readFilamentDetection(moduleKey)

    suspend fun setFilamentDetection(moduleKey: Int, enabled: Boolean): Int =
        adjustment { controller.setFilamentDetection(moduleKey, enabled, ::requireAdjustable) }

    suspend fun subscribePrintTelemetry() = controller.subscribePrintTelemetry()

    private suspend fun adjust(command: ControllerCommand<Unit>): Int = adjustment {
        controller.immediateCommand(command) { synchronized(lock) { requireAdjustable(); onAdjustmentSent() } }
    }

    private suspend fun <T> adjustment(guard: () -> Unit = ::requireAdjustable, block: suspend () -> T): T {
        synchronized(lock) { guard(); pendingOperations++ }
        try { return block() }
        finally { synchronized(lock) { pendingOperations-- } }
    }

    private fun requireAdjustable() = synchronized(lock) {
        check(state.value.identity?.workType == WorkType.FDM) { "Print adjustments require FDM" }
        check(!closed && state.value.connected && state.value.phase in ADJUSTABLE_PHASES)
        guardAdjustment()
    }

    /** Abrupt disconnect cannot prove removal of the native subscription timer. Active jobs become UNKNOWN. */
    suspend fun abort() = lifecycle.withLock { controller.abort() }

    suspend fun close() {
        synchronized(lock) { closed = true }
        try { checkNotNull(lease) { "The coordinator owns this job connection" }.close() }
        catch (failure: Throwable) {
            synchronized(lock) { mutableState.value = state.value.copy(error = "Telemetry unsubscribe failed: ${failure.message}") }
            throw failure
        } finally {
            closeBatchReader()
        }
    }

    suspend fun <T> query(command: ReadOnlyRequest<T>): T = controller.query(command)

    private suspend fun act(action: JobAction, phases: Set<JobPhase>, beforeSend: () -> Unit = {},
        machining: MachiningReview? = null, guardMachining: (MachiningReview) -> Unit = {},
        prepare: suspend (guard: () -> Unit) -> Unit = {}): JobActionReceipt {
        val selected = synchronized(lock) {
            requireAction(action, phases)
            val file = checkNotNull(artifact)
            if (machining != null) {
                check(review === machining && machining.identity == file.identity) { "Review this job again" }
                check(System.nanoTime() - machining.observed in 0..120_000_000_000L) { "Review expired" }
            } else check(file.identity.workType == WorkType.FDM || action in UNREVIEWED_MACHINING_ACTIONS) {
                "Machining requires local operator review"
            }
            review = null
            pendingOperations++
            file
        }
        try {
            if (machining != null || action in FILE_VALIDATION_ACTIONS) withContext(ioDispatcher) { selected.validateIdentity() }
            val fresh = machining?.let { confirmed ->
                if (action == JobAction.START) check(recoveryInfo().result == 208) { "Resolve controller recovery before Start" }
                val checkpoint = if (action == JobAction.RECOVER) machiningCheckpoint(selected.identity) else null
                check(checkpoint == confirmed.checkpoint) { "Recovery checkpoint changed. Review again" }
                val checked = controller.inspectMachining(confirmed.identity, confirmed.metadata, confirmed.phase, checkpoint = checkpoint)
                if (checkpoint != null) check(confirmed.laserStatus?.focalLengthWord == checked.laserStatus?.focalLengthWord &&
                    confirmed.laserStatus?.platformHeight == checked.laserStatus?.platformHeight) { "Laser focus changed. Review again" }
                check(confirmed.sameSetup(checked) && confirmed.coordinates == checked.coordinates) {
                    "Machine setup or position changed. Review again"
                }
                guardMachining(checked)
                synchronized(lock) { requireAction(action, phases) }
                checked
            }
            // A durable owner can record intent before any action bytes are written.
            // Persistence failure leaves the operation unsent and the previous phase intact.
            beforeAction(action, selected.identity)
            val pendingPhase = pendingPhase(action)
            val pending = synchronized(lock) {
                requireAction(action, phases)
                Operation(action, state.value.phase).also {
                    interruptOperation("Superseded by ${action.name}")
                    operation = it
                    mutableState.value = state.value.copy(phase = pendingPhase, error = null, resultCode = null, startRunout = false, recoveryRefused = false)
                }
            }
            val command = when (action) {
                JobAction.START -> JobWire.start(selected.identity)
                JobAction.PAUSE -> JobWire.pause()
                JobAction.RESUME -> JobWire.resume()
                JobAction.STOP -> JobWire.stop()
                JobAction.RECOVER -> JobWire.recover(selected.identity, fresh?.checkpoint)
            }
            try {
                val guard = { synchronized(lock) {
                    requireAction(action, setOf(pendingPhase))
                    check(operation === pending) { "Job action superseded before sending" }
                    beforeSend()
                } }
                prepare(guard)
                val result = JobWire.immediateResult(request(0xac, command.commandId, command.payload) {
                    synchronized(lock) {
                        guard()
                        if (fresh != null) {
                            guardMachining(fresh)
                            fresh.guard(controller)
                            if (action == JobAction.START || action == JobAction.RECOVER) {
                                startedSetup = fresh
                                machiningAdmission = guardMachining
                            }
                        }
                        pending.sent = true
                    }
                })
                synchronized(lock) {
                    if (operation === pending) {
                        if (result != 0) {
                            operation = null
                            mutableState.value = state.value.copy(phase = when {
                                pending.stopObserved -> JobPhase.STOPPING
                                pending.action == JobAction.STOP && pending.previous in TRANSITIONAL_PHASES -> JobPhase.UNKNOWN
                                else -> pending.previous
                            }, resultCode = result, error = "Controller rejected ${action.name} ($result)",
                                recoveryRefused = retryableRecoveryAck(action, result, pending.completion, pending.stopObserved))
                            pending.receipt.confirm(result)
                        } else {
                            pending.accepted = true
                            pending.completion?.let { complete(pending, it) }
                        }
                    }
                }
            } catch (failure: Throwable) {
                pending.receipt.fail(failure)
                if (synchronized(lock) { pending.sent }) withContext(NonCancellable) { abort() }
                else synchronized(lock) {
                    if (operation === pending) {
                        operation = null
                        if (!pending.stopObserved) mutableState.value = state.value.copy(phase = pending.previous)
                    }
                }
                throw failure
            }
            return pending.receipt
        } finally { synchronized(lock) { pendingOperations-- } }
    }

    private fun interruptOperation(reason: String) {
        operation?.receipt?.fail(IllegalStateException(reason))
        operation = null
    }

    private fun requireAction(action: JobAction, phases: Set<JobPhase>) {
        check(!closed && state.value.connected && state.value.phase in phases)
        check(action != JobAction.RESUME && action != JobAction.RECOVER || !controller.hasPendingCompletion(filament)) { "A filament operation is still pending" }
        // STOP_EMERGENCY exits before standby. This session cannot reset that emergency.
        observeEmergency(controller.faults.value?.emergency)
        check(!state.value.emergencyStopReported) { "Emergency stop requires machine recovery" }
        guardAction(action)
    }

    private suspend fun request(set: Int, id: Int, payload: ByteArray, beforeSend: () -> Unit = {}): ByteArray =
        controller.request(set, id, payload) { beforeSend() }

    internal suspend fun dispatch(frame: SacpFrame) {
        observeEmergency(controller.faults.value?.emergency)
        if (frame.attribute == 1 && frame.commandSet == 0xac && frame.commandId == 0xa0) {
            val progress = JobWire.decodeConsumedLines(frame.payload)
            synchronized(lock) {
                // This timer survives artifact selection. Ignore the previous job's cursor until
                // start or recovery completes. A later fresh report can legitimately rewind.
                val current = state.value
                if (current.connected && progress.result == 0 && current.phase !in NON_CURSOR_PHASES) {
                    mutableState.value = current.copy(consumedLines = progress.count)
                }
            }
            return
        }
        if (frame.attribute != 0) return
        if (frame.commandSet != 0xac || frame.commandId == 0xa0) return
        val previous = lastResponses[frame.commandId]
        if (previous?.request?.sequence == frame.sequence) {
            check(previous.request.payload.contentEquals(frame.payload)) { "Controller reused a sequence with different payload" }
            controller.send(previous.bytes); return
        }
        val action = JobWire.completionAction(frame.commandId)
        var batchEnd: Long? = null
        var batchFailure: String? = null
        val response = when {
            frame.commandId == 2 -> {
                val request = JobWire.decodeBatchRequest(frame.payload)
                try {
                    val selected = synchronized(lock) {
                        check(state.value.phase in ACTIVE_STREAM_PHASES) { "No active job" }
                        check(state.value.phase != JobPhase.STARTING || operation?.sent == true) { "Start not dispatched" }
                        checkNotNull(artifact)
                    }
                    val batch = readBatch(selected, request.startLine, request.byteLimit)
                    if (!batch.isEndOfFile) batchEnd = batch.endLineInclusive
                    JobWire.batchResponse(batch)
                } catch (failure: Exception) {
                    batchFailure = failure.message ?: "Invalid batch request"
                    JobWire.batchError(request.startLine, 1)
                }
            }
            action != null -> { JobWire.decodeCompletion(frame.payload); byteArrayOf(0) }
            frame.commandId == 1 -> { JobWire.decodeIssue(frame.payload); byteArrayOf(0) }
            else -> return
        }
        val encoded = SacpCodec.encode(JobWire.responseFrameOwned(frame, response))
        controller.send(encoded) // ACK is sent before any state notification.
        lastResponses[frame.commandId] = ControllerRequestHistory.Reply(frame, encoded)
        synchronized(lock) {
            if (!state.value.connected) return@synchronized
            batchEnd?.let { mutableState.value = state.value.copy(servedThroughLine = maxOf(state.value.servedThroughLine ?: -1, it)) }
            if (batchFailure != null && state.value.phase in ACTIVE_STREAM_PHASES) {
                mutableState.value = state.value.copy(phase = JobPhase.FAILED, error = batchFailure)
                interruptOperation(batchFailure)
            }
            if (action != null) {
                if (!notifications[frame.sequence]) {
                    notifications.set(frame.sequence)
                    operation?.takeIf { it.action == action && it.sent && !it.remote }?.let {
                        it.completion = JobWire.decodeCompletion(frame.payload)
                        if (it.accepted) complete(it, checkNotNull(it.completion))
                    }
                }
            } else if (frame.commandId == 1 && !notifications[frame.sequence]) {
                notifications.set(frame.sequence)
                val issue = JobWire.decodeIssue(frame.payload)
                if (issue == 8) controller.observeEmergencyStop()
                if (state.value.phase !in NON_RUNNING_ISSUE_PHASES) {
                    val emergency = state.value.emergencyStopReported || issue == 8
                    mutableState.value = state.value.copy(issueCode = issue, emergencyStopReported = emergency,
                        emergencyStopObservation = if (emergency) state.value.emergencyStopObservation ?: EmergencyObservation() else null,
                        phase = if (emergency) JobPhase.FAILED else when (issue) {
                        0 -> JobPhase.COMPLETED
                        // do_pause reports 4 on CNC stall. do_stop(STOP_EXCEPTION) emits 22 first.
                        4 -> if (state.value.identity?.workType == WorkType.CNC && state.value.issueCode != 22)
                            JobPhase.PAUSED else JobPhase.STOPPED
                        12, 20 -> JobPhase.STOPPED
                        // STOP_EXCEPTION emits22 before machine_standby, which can fail with11.
                        22 -> JobPhase.STOPPING
                        // Codes2/5 have names but no emitters in the supplied source;
                        // they do not establish a resumable pause by themselves.
                        1, 16 -> JobPhase.PAUSED
                        3, in 17..19 -> if (state.value.identity?.workType == WorkType.FDM) JobPhase.PAUSED else JobPhase.FAILED
                        // do_resume emits this after entering PRINTING; it is a notification,
                        // despite the misleading source name REQ_RESUME. Never send another resume.
                        21 -> if (state.value.phase in PAUSED_OR_RESUMING_PHASES) JobPhase.WORKING else state.value.phase
                        else -> JobPhase.FAILED
                    })
                    if (issue == 22 && operation?.action == JobAction.STOP) operation?.stopObserved = true
                    else if (issue != 21) interruptOperation("Job issue $issue interrupted the pending action")
                }
            }
        }
    }

    private fun complete(pending: Operation, result: Int) {
        observeEmergency(controller.faults.value?.emergency)
        if (operation !== pending) return
        val outcome = classifyActionCompletion(pending.action, pending.previous, state.value.identity?.workType, result, pending.stopObserved)
        operation = null
        // Old pause reasons must not trigger a refill/door dialog on a later manual pause.
        val issue = state.value.issueCode?.takeUnless {
            outcome.clearPauseIssue && (it == 1 || it == 3 || it == 4 || it in 16..19)
        }
        mutableState.value = state.value.copy(resultCode = result, phase = outcome.phase, issueCode = issue,
            startRunout = outcome.startRunout, error = outcome.error)
        pending.receipt.confirm(result)
    }

    private fun observeEmergency(observation: EmergencyObservation?) {
        if (observation == null) return
        synchronized(lock) {
            if (!state.value.connected) return@synchronized
            interruptOperation("Emergency stop interrupted the pending action")
            mutableState.value = state.value.copy(emergencyStopReported = true, emergencyStopObservation = observation,
                phase = if (state.value.phase in TERMINAL_OR_IDLE_PHASES) state.value.phase else JobPhase.FAILED)
        }
    }

    internal fun connected() = synchronized(lock) {
        mutableState.value = state.value.copy(connected = true)
    }

    internal fun lost(message: String) {
        synchronized(lock) {
            interruptOperation(message)
            val old = state.value
            mutableState.value = old.copy(connected = false,
                phase = if (old.phase in ACTIVE_STREAM_PHASES) JobPhase.UNKNOWN else old.phase,
                error = if (old.phase in COMPLETED_OR_STOPPED_PHASES) old.error else message)
        }
        closeBatchReader()
    }
}
