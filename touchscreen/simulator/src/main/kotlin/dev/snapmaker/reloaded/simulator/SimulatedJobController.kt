package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import dev.snapmaker.reloaded.protocol.FaultNotification
import dev.snapmaker.reloaded.protocol.MachineFault
import dev.snapmaker.reloaded.protocol.PayloadReader
import dev.snapmaker.reloaded.protocol.payload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

enum class JobScenario {
    NORMAL, FDM_WITH_ACCESSORIES, REJECT_START, REJECT_PAUSE, REJECT_STOP, MISSING_COMPLETION, DROP_LINK_ON_START,
    EARLY_COMPLETION, REPEATED_BATCH, NOTIFICATIONS, START_RUNOUT,
}

data class SimulatedRecoveryRecord(val identity: StartJob, val nextLine: Long, val toolheadId: Int = 13,
    val feedratePercent: List<Int> = listOf(100, 100), val flowPercent: List<Int> = listOf(100, 100),
    val thermal: SimulatedThermalState = SimulatedThermalState(),
    val adjustments: SimulatedAdjustmentState = SimulatedAdjustmentState(),
    val accessoriesPresent: Boolean = false)

data class SimulatedJobState(
    val started: Boolean = false,
    val paused: Boolean = false,
    val runoutLatched: Boolean = false,
    val completed: Boolean = false,
    val nextRequestedLine: Long = 0,
    /** Synthetic consumed-line count, not evidence of completed command execution or motion. */
    val consumedLines: Long? = null,
    val acceptedBatches: Int = 0,
    /** Reported synthetic extrusion operations, never physical filament movement. */
    val extrusionReports: Int = 0,
    val repeatedResponses: Int = 0,
    val awaitingBatch: Boolean = false,
    val error: String? = null,
    val recovered: Boolean = false,
    val feedratePercent: List<Int> = listOf(100, 100),
    val flowPercent: List<Int> = listOf(100, 100),
)

/** Requested power-domain removals and restart exchange observations, not hardware measurements. */
data class SimulatedReplacementState(val removedPowerDomains: Int, val restartRequested: Boolean,
    val restartReceiptSeen: Boolean, val transportClosed: Boolean)

/** Scripted bidirectional job peer with owned report subscriptions; no toolpath interpreter. */
class SimulatedJobController(val scenario: JobScenario = JobScenario.NORMAL,
    private var recovery: SimulatedRecoveryRecord? = null,
    private val toolheadId: Int = 13,
    subscriptionScope: CoroutineScope? = null,
    hotendIds: List<Int> = listOf(0, 0),
    coldBootAmbientCelsius: Double? = null,
    dryer: SimulatedDryerState? = null,
    emergencyButtonPressed: Boolean? = null,
    rotary: Boolean = false,
    laserLocked: Boolean = false,
    stockInventory: Boolean = false,
    private val onRecoveryCleared: () -> Unit = {},
) : ByteTransport {
    private val queue = ChunkedFrameQueue()
    private val decoder = SacpStreamDecoder()
    private val fdm = toolheadId == 0 || toolheadId == 13
    private val enclosurePresent = !fdm || (recovery?.accessoriesPresent ?: (scenario == JobScenario.FDM_WITH_ACCESSORIES))
    private val purifierPresent = enclosurePresent && toolheadId !in setOf(1, 15)
    private val telemetry = SimulatedController(when {
        !fdm -> SimulatedMachining.scenarioFor(toolheadId)
        enclosurePresent -> Scenario.FDM_WITH_ACCESSORIES
        else -> Scenario.DUAL_EXTRUDER
    }, fdmDeviceId = if (fdm) toolheadId else 13, machiningDeviceId = toolheadId.takeUnless { fdm },
        rotary = rotary, laserLocked = laserLocked, hotendIds = hotendIds, coldBootAmbientCelsius = coldBootAmbientCelsius,
        dryer = dryer, emergencyButtonPressed = emergencyButtonPressed, stockInventory = stockInventory)
    private var cncCalibrating = false
    private val manualBedCalibration = SimulatedManualBedCalibration(telemetry, toolheadId)
    private val autoBedCalibration = SimulatedAutoBedCalibration(telemetry)
    private val zCalibration = SimulatedZCalibration(telemetry, toolheadId)
    // bed_level.cpp mode101 and job_ctrl.cpp's status_before_start are distinct lifetimes.
    private var xyControllerState: Int? = null
    private var xyPrintOrigin = false
    private var autoBedStartRequest: SacpFrame? = null
    private fun initialState(started: Boolean = false) = SimulatedJobState(started = started,
        feedratePercent = if (fdm) listOf(100, 100) else listOf(100))
    private val mutableState = MutableStateFlow(initialState())
    val state = mutableState.asStateFlow()
    private val lock = Any()
    private val subscriptionOwner = SupervisorJob(subscriptionScope?.coroutineContext?.get(Job))
    private val reportScope = CoroutineScope((subscriptionScope?.coroutineContext ?: Dispatchers.Default) + subscriptionOwner)
    private data class Subscription(val period: Int, val job: Job)
    // This transport models one channel; native timer ownership is peer + channel + node.
    private data class SubscriptionKey(val peer: Int, val node: Pair<Int, Int>)
    private val jobProgressNode = JobWire.COMMAND_SET to JobWire.CONSUMED_LINES
    private val subscriptions = mutableMapOf<SubscriptionKey, Subscription>()
    private var sequence = 0x8000
    private var faultRestrictions = emptyList<Int>()
    private var controllerStateOverride: Pair<Int, Boolean>? = null
    private var replacementPowerDomains = 0
    private var restartNotice: SacpFrame? = null
    private var restartReceiptSeen = false
    private var homingAllowed = true
    private var levelingAllowed = true
    private var homeResult = 0
    private var movingAllowed = true
    private var zDownBlocked = false
    private var motionBlocked = false
    private var fileIdentity: StartJob? = null
    private var batchRequest: SacpFrame? = null
    private var previousBatchResponse: ByteArray? = null
    private var repeating = false
    private var lastBatchRequest: SacpFrame? = null
    private var lastBatchResponse: ByteArray? = null
    private val requests = mutableMapOf<Int, Pair<Int, Int>>()
    private val remoteActionReceipts = mutableSetOf<Int>()
    // Native recovery saves live Z, but filament enable comes from persistent settings instead.
    private var persistedSensorEnabled = recovery?.adjustments?.filamentSensorEnabled ?: true
    init {
        require(fdm || scenario !in setOf(JobScenario.FDM_WITH_ACCESSORIES, JobScenario.START_RUNOUT))
        telemetry.restoreAdjustmentState(SimulatedAdjustmentState(filamentSensorEnabled = persistedSensorEnabled))
        if (scenario == JobScenario.START_RUNOUT) telemetry.simulateFilamentPresence(telemetry.activeNozzle(), false)
        if (purifierPresent) reportScope.launch {
            while (isActive) {
                delay(500) // purifier.h PURIFIER_SAMP_STATUS_INTERVAL
                synchronized(lock) { if (isActive && !queue.isClosed) telemetry.samplePurifierModule() }
            }
        }
    }

    override fun read(buffer: ByteArray): Int = queue.read(buffer)

    override fun write(bytes: ByteArray) = synchronized(lock) {
        if (queue.isClosed) throw IOException("Job simulator is closed")
        try {
            decoder.feed(bytes).forEach(::receive)
        } catch (error: Exception) {
            mutableState.value = mutableState.value.copy(error = error.message)
            throw error
        }
    }

    /** One user step pulls at most one unique batch. A repeated-sequence scenario replays that pull. */
    fun advance(): Boolean = synchronized(lock) {
        val current = state.value
        if (!current.started || current.paused || current.completed || current.awaitingBatch || queue.isClosed) return false
        val request = request(JobWire.BATCH, JobWire.batchRequest(current.nextRequestedLine, 511))
        batchRequest = request
        repeating = false
        previousBatchResponse = null
        mutableState.value = current.copy(awaitingBatch = true)
        emit(request)
        true
    }

    /** Replays the last accepted pull, including EOF after completion, without consuming it again. */
    fun repeatLastBatch(): Boolean = synchronized(lock) {
        if (queue.isClosed || state.value.awaitingBatch) return false
        val request = lastBatchRequest ?: return false
        val response = lastBatchResponse ?: return false
        batchRequest = request
        previousBatchResponse = response
        repeating = true
        mutableState.value = state.value.copy(awaitingBatch = true)
        emit(request)
        true
    }

    /** Injects source-defined controller issue values, including unknown numeric values. */
    fun notifyIssue(code: Int) = synchronized(lock) {
        require(code in 0..255)
        if (queue.isClosed) throw IOException("Job simulator is closed")
        when (code) {
            0 -> mutableState.value = state.value.copy(started = false, completed = true)
            4, 8, 12, 20, 22 -> mutableState.value = state.value.copy(started = false, paused = false)
            21 -> mutableState.value = state.value.copy(paused = false)
            else -> mutableState.value = state.value.copy(paused = true)
        }
        if (xyPrintOrigin && code in setOf(0, 4, 12, 20)) {
            xyControllerState = 31
            xyPrintOrigin = false
        } else if (xyPrintOrigin) {
            if (code in setOf(1, 3, 16, 17, 18, 19)) xyControllerState = 4
            else if (code == 21) xyControllerState = 32
        }
        if (!state.value.started || state.value.paused) stopJobSpindle()
        // Only reports emitted after successful standby establish persistence. Emergency,
        // failed/unknown transitions and the early exception-stop report do not.
        if (code in setOf(0, 1, 3, 4, 6, 7, 12, 16, 17, 18, 19, 20)) persistAdjustments()
        emit(request(JobWire.ISSUE, byteArrayOf(code.toByte())))
    }

    /** Emits an observed fault event only; native mechanical/power effects are not simulated. */
    fun reportFault(event: FaultNotification) = synchronized(lock) {
        check(!queue.isClosed)
        val body = payload {
            when (event) {
                is FaultNotification.Raised -> {
                    u8(event.fault.level); u16(event.fault.owner); u8(event.fault.code)
                }
                is FaultNotification.Cleared -> {
                    u8(event.faults.size)
                    event.faults.forEach { u8(it.level); u16(it.owner); u8(it.code) }
                }
            }
            u8(event.restrictions.size)
            event.restrictions.forEach { u8(it) }
        }
        faultRestrictions = event.restrictions.toList()
        val command = if (event is FaultNotification.Raised) 0 else 1
        emit(notificationFrame(4, command, body))
    }

    /** Explicit report injection remains available independently of periodic subscription reports. */
    fun reportExtruders() = synchronized(lock) {
        check(!queue.isClosed)
        emit(SacpFrame(2, 1, 1, nextSequence(), 0x10, 0xa0, telemetry.extruderReport()))
    }

    fun dryerState(): SimulatedDryerState? = synchronized(lock) { telemetry.dryerState() }
    fun simulateDryerFeedback(readings: dev.snapmaker.reloaded.protocol.DryerReadings) = synchronized(lock) {
        check(!queue.isClosed)
        val previous = checkNotNull(telemetry.dryerState()).readings
        telemetry.simulateDryerFeedback(readings)
        if (previous.cover != readings.cover || previous.heaterPower != readings.heaterPower) {
            subscriptions.keys.filter { it.node == (0x18 to 0xa0) }.forEach { reportNode(it.node, it.peer) }
        }
    }
    fun simulateDryerModuleStatus(status: Int) = synchronized(lock) { check(!queue.isClosed); telemetry.simulateDryerModuleStatus(status) }
    internal fun simulateDryerCanResult(result: Int) = synchronized(lock) { check(!queue.isClosed); telemetry.simulateDryerCanResult(result) }
    /** Explicit feedback injection, independent of timer registration. */
    fun simulateJobSpindle(target: Int) = synchronized(lock) {
        check(!queue.isClosed && state.value.started && !state.value.paused)
        checkNotNull(telemetry.machining).reportJobSpindle(target)
    }

    private fun stopJobSpindle() {
        telemetry.machining?.takeIf { it.scenario == Scenario.CNC }?.reportJobSpindle(0)
    }

    fun simulateLaserSafety(state: Int) = synchronized(lock) {
        check(!queue.isClosed && telemetry.machining?.supportsLaserSafety == true)
        checkNotNull(telemetry.machining).safetyState = state
    }

    internal fun reportDryer() = synchronized(lock) { check(!queue.isClosed); reportNode(0x18 to 0xa0) }

    /** Explicit state fixture; planner occupancy does not imply physical motion. */
    fun simulateControllerState(rawState: Int?, motionQueued: Boolean = false) = synchronized(lock) {
        check(!queue.isClosed)
        require(rawState == null || rawState in 0..255)
        controllerStateOverride = rawState?.let { it to motionQueued }
    }

    internal fun reportControllerState() = synchronized(lock) {
        check(!queue.isClosed)
        reportNode(1 to 0xa0)
    }

    internal fun simulateHomingAllowed(value: Boolean) = synchronized(lock) {
        check(!queue.isClosed)
        homingAllowed = value
    }

    internal fun simulateHomeResult(result: Int) = synchronized(lock) {
        check(!queue.isClosed)
        require(result in 0..2)
        homeResult = result
    }

    internal fun simulateMovingAllowed(value: Boolean) = synchronized(lock) { movingAllowed = value }
    internal fun simulateLevelingAllowed(value: Boolean) = synchronized(lock) {
        check(!queue.isClosed)
        levelingAllowed = value
    }

    internal fun manualBedCalibrationState(): SimulatedManualBedCalibrationState = synchronized(lock) {
        manualBedCalibration.snapshot()
    }

    internal fun zCalibrationState(): SimulatedZCalibrationState = synchronized(lock) { zCalibration.snapshot() }
    fun simulateZProbeReturn(extruder: Int, z: Double) = synchronized(lock) { check(!queue.isClosed); zCalibration.configureProbe(extruder, z) }
    internal fun simulateZCenterMesh(z: Double) = synchronized(lock) { check(!queue.isClosed); zCalibration.configureCenter(z) }

    fun autoBedCalibrationState(): SimulatedAutoBedCalibrationState = synchronized(lock) {
        autoBedCalibration.snapshot()
    }

    /** One synthetic probe return, or abort observation; no timer or physical probe model. */
    fun advanceAutoBedProbe(sampleZ: Double = 20.0): Boolean = synchronized(lock) {
        check(!queue.isClosed)
        if (!autoBedCalibration.running) return false
        if (autoBedCalibration.abortRequested) {
            autoBedCalibration.finishAbort()
            emitCompletion(0xa0, 0x0e, 0)
        } else {
            val point = autoBedCalibration.advance(sampleZ)
            if (point == null) reportFault(FaultNotification.Raised(MachineFault(0, toolheadId, 13), faultRestrictions))
            else emit(checkNotNull(autoBedStartRequest).copy(receiverId = 2, senderId = 1,
                attribute = 1, commandId = 0xa1, payload = byteArrayOf(0, point.toByte(), 0)))
        }
        if (!autoBedCalibration.running) autoBedStartRequest = null
        true
    }

    private val motionDispatchBlocked get() = motionBlocked || autoBedCalibration.running
    internal fun simulateZDownBlocked(value: Boolean) = synchronized(lock) { zDownBlocked = value }

    internal fun simulateMotionBlocked(value: Boolean) = synchronized(lock) {
        check(!queue.isClosed)
        motionBlocked = value
    }

    /** Synthetic checkpoint; no actual planner or flash model is claimed. */
    fun checkpoint(): SimulatedRecoveryRecord = synchronized(lock) {
        check(fdm && state.value.started && !state.value.awaitingBatch)
        SimulatedRecoveryRecord(checkNotNull(fileIdentity), state.value.nextRequestedLine, toolheadId,
            state.value.feedratePercent.toList(), state.value.flowPercent.toList(), telemetry.thermalState(),
            telemetry.adjustmentState().copy(filamentSensorEnabled = persistedSensorEnabled), enclosurePresent)
    }
    fun powerLoss(): SimulatedRecoveryRecord = synchronized(lock) {
        checkpoint().also { close() }
    }

    override fun close() = synchronized(lock) {
        if (queue.close()) {
            reportScope.cancel()
            subscriptions.clear()
            telemetry.close()
        }
    }

    /** Synthetic active-nozzle feedback only; does not model homing or switch motion. */
    internal fun simulateActiveNozzle(extruder: Int) = synchronized(lock) {
        check(!queue.isClosed)
        telemetry.simulateActiveNozzle(extruder)
    }

    fun simulateHomed(value: Boolean) = synchronized(lock) {
        check(!queue.isClosed)
        telemetry.simulateHomed(value)
    }

    fun simulateFilamentPresence(extruder: Int, present: Boolean) = synchronized(lock) {
        check(!queue.isClosed)
        telemetry.simulateFilamentPresence(extruder, present)
    }

    /** Explicit monitor step. The source unsigned timer comparison is not a reliable 1s hold. */
    fun checkFilamentRunout(): Boolean = synchronized(lock) {
        check(!queue.isClosed)
        if (state.value.runoutLatched && telemetry.adjustmentState().filamentSensorEnabled && telemetry.isFilamentPresent(telemetry.activeNozzle()))
            mutableState.value = state.value.copy(runoutLatched = false)
        !state.value.runoutLatched
    }

    /** Explicit source fault event for the fixture's active nozzle; no distance model. */
    fun simulateFilamentRunout() = synchronized(lock) {
        check(!queue.isClosed)
        check(state.value.started && !state.value.paused && !state.value.completed)
        check(telemetry.adjustmentState().filamentSensorEnabled)
        simulateFilamentPresence(telemetry.activeNozzle(), false)
        mutableState.value = state.value.copy(runoutLatched = true)
        notifyIssue(3)
    }

    fun simulateBedTemperature(zone: Int, celsius: Double) = synchronized(lock) {
        check(!queue.isClosed)
        telemetry.simulateBedTemperature(zone, celsius)
    }

    fun simulateNozzleTemperature(extruder: Int, celsius: Double) = synchronized(lock) {
        check(!queue.isClosed)
        telemetry.simulateNozzleTemperature(extruder, celsius)
    }

    /** Changes only the input observation; mode, faults and power effects remain explicit fixtures. */
    fun simulateEmergencyButton(pressed: Boolean) = synchronized(lock) {
        check(!queue.isClosed)
        telemetry.simulateEmergencyButton(pressed)
    }

    fun replacementState(): SimulatedReplacementState = synchronized(lock) {
        SimulatedReplacementState(replacementPowerDomains, restartNotice != null, restartReceiptSeen, queue.isClosed)
    }

    /** Explicit reset boundary: native resets even when notification receipt fails. No timer guessed. */
    internal fun finishRestart() = synchronized(lock) {
        check(restartNotice != null && !queue.isClosed) { "Request restart before completing its fixture" }
        close()
    }

    internal fun repeatRestartNotice() = synchronized(lock) {
        check(!queue.isClosed)
        emit(checkNotNull(restartNotice) { "No restart announcement to repeat" })
    }

    private fun receive(frame: SacpFrame) {
        require(frame.receiverId == 1 && frame.senderId in setOf(0, 2)) { "Wrong simulator host IDs" }
        if (frame.senderId == 0) {
            val action = frame.commandSet == JobWire.COMMAND_SET && frame.commandId in setOf(4, 5, 6)
            val receipt = frame.attribute == 1 && frame.commandSet == JobWire.COMMAND_SET &&
                frame.commandId in setOf(0x15, 0x16, 0x17) && frame.sequence in remoteActionReceipts
            require(receipt || frame.attribute == 0 &&
                (action || frame.commandSet == 1 && frame.commandId in setOf(0, 1, 7) || telemetry.supportsRemoteQuery(frame))) {
                "Simulator does not model remote command ${frame.commandSet}:${frame.commandId}"
            }
        }
        if (frame.attribute == 1) {
            if (frame.commandSet == 1 && frame.commandId == 4) {
                // send_sync matches correlation and accepts any nonempty body, not just result0.
                if (frame.sequence == restartNotice?.sequence && frame.payload.isNotEmpty()) restartReceiptSeen = true
                return
            }
            if (frame.commandSet == JobWire.COMMAND_SET && frame.commandId == JobWire.BATCH) acceptBatch(frame)
            else {
                val expected = requests[frame.sequence] ?: error("Unrequested controller ACK")
                val remoteReceipt = frame.sequence in remoteActionReceipts
                check(frame.senderId == if (remoteReceipt) 0 else 2) { "Controller notification receipt peer mismatch" }
                check(expected == (frame.commandSet to frame.commandId)) { "Controller ACK command mismatch" }
                // Native send_sync accepts the matching nonempty receipt body, not a Boolean success proof.
                check(if (remoteReceipt) frame.payload.isNotEmpty() else frame.payload.contentEquals(byteArrayOf(0))) {
                    "Controller notification receipt is invalid"
                }
                requests.remove(frame.sequence)
                remoteActionReceipts.remove(frame.sequence)
            }
            return
        }
        require(frame.attribute == 0) { "Unsupported simulator attribute" }
        if (frame.commandSet == 1 && frame.commandId == 7) {
            val result = if (frame.payload.isEmpty()) 6 else {
                val peer = frame.payload[0].toInt() and 255
                subscriptions.keys.filter { it.peer == peer }.forEach { subscriptions.remove(it)?.job?.cancel() }
                0
            }
            reply(frame, result, toSender = true)
            return
        }
        if (frame.commandSet == 1 && frame.commandId == 0x3d) {
            val result = when {
                frame.payload.size != 1 -> 6
                reportedControllerState().first != 0 -> 10
                else -> {
                    val keepEnclosure = frame.payload[0].toInt() != 0
                    replacementPowerDomains = if (keepEnclosure) 0x17 else 0x1f
                    telemetry.deinitializeForReplacement(keepEnclosure)
                    0
                }
            }
            reply(frame, result)
            return
        }
        if (frame.commandSet == 1 && frame.commandId == 3) {
            check(restartNotice == null) { "Restart already requested; finish the explicit reset fixture" }
            // Native has no state or payload guard and sends ACK before its empty announcement.
            reply(frame, 0)
            restartNotice = notificationFrame(1, 4, byteArrayOf()).also(::emit)
            return
        }
        if (frame.commandSet == 1 && frame.commandId in setOf(0, 1)) {
            subscription(frame)
            return
        }
        if (frame.commandSet == 0xa4 && frame.commandId in 0..1) {
            val enter = frame.commandId == 0
            val result = when {
                telemetry.machining?.scenario != Scenario.CNC -> 9
                frame.payload.size != 1 || enter && frame.payload[0].toInt() !in 0..3 -> 6
                reportedControllerState().first != (if (enter) 0 else 95) -> 1
                else -> { cncCalibrating = enter; 0 }
            }
            reply(frame, result)
            return
        }
        if (!fdm && (frame.commandSet in setOf(0x10, 0x14, 0xa0) ||
            frame.commandSet == JobWire.COMMAND_SET && frame.commandId in 0x10..0x11)) {
            reply(frame, 9, toSender = true)
            return
        }
        if (frame.commandSet == 1 && frame.commandId == 0x32 && motionDispatchBlocked) {
            reply(frame, 17)
            return
        }
        if (frame.commandSet == 1 && frame.commandId == 0x34) {
            moveXYZ(frame)
            return
        }
        if (frame.commandSet == 1 && frame.commandId == 0x35) {
            home(frame)
            return
        }
        if (frame.commandSet == 0x10 && frame.commandId == 5) {
            selectNozzle(frame)
            return
        }
        if (frame.commandSet == 0x10 && frame.commandId == 9) {
            extrude(frame)
            return
        }
        if (frame.commandSet == 0xa0 && frame.commandId in setOf(0x15, 0x16)) {
            liveZ(frame)
            return
        }
        if (frame.commandSet == 0xa0 && frame.commandId in setOf(0, 3, 4, 6, 9, 0x12, 0x13)) {
            if ((frame.commandId == 0 && frame.payload.singleOrNull()?.toInt()?.and(255) == 101) ||
                (frame.commandId == 6 && xyControllerState != null && zCalibration.mode == null &&
                    !autoBedCalibration.active && !manualBedCalibration.active)) {
                xyCalibration(frame)
                return
            }
            if (zCalibration.mode != null || frame.commandId in setOf(0x12, 0x13) ||
                (frame.commandId == 0 && frame.payload.firstOrNull()?.toInt() in 52..54)) zCalibration(frame)
            else if (frame.commandId == 9 || autoBedCalibration.active ||
                (frame.commandId == 0 && frame.payload.firstOrNull()?.toInt() == 2)) autoBedCalibration(frame)
            else manualBedCalibration(frame)
            return
        }
        if (frame.commandSet != JobWire.COMMAND_SET) {
            val response = telemetry.handleRequest(frame)
            if (frame.commandSet == 0x10 && frame.commandId == 4 && response.payload.contentEquals(byteArrayOf(0))) {
                if (!telemetry.adjustmentState().filamentSensorEnabled) {
                    mutableState.value = state.value.copy(runoutLatched = false)
                }
                if (!state.value.started) persistAdjustments()
            }
            emit(response)
            val head = telemetry.machining
            if (frame.senderId == 2 && frame.commandSet == 0x12 && frame.commandId == 1 &&
                head != null && head.id in setOf(2, 14) && response.payload.firstOrNull() == 0.toByte()) {
                emit(notificationFrame(0x12, 6, byteArrayOf(7, 0, 6, 2, 0, 0, 0, 0, head.id.toByte())))
            }
            return
        }
        when (frame.commandId) {
            3 -> {
                val start = JobWire.decodeStart(frame.payload)
                if (start.workType != (telemetry.machining?.workType ?: 0) || cncCalibrating) {
                    actionResult(frame, 0x14, 13)
                    return
                }
                if (scenario == JobScenario.START_RUNOUT && !telemetry.isFilamentPresent(telemetry.activeNozzle())) {
                    actionResult(frame, 0x14, 222)
                    return
                }
                if (scenario == JobScenario.REJECT_START) { actionResult(frame, 0x14, 214); return }
                if (scenario == JobScenario.DROP_LINK_ON_START) { close(); return }
                if ((xyControllerState != null || replacementPowerDomains != 0) && reportedControllerState().first !in setOf(0, 31)) {
                    actionResult(frame, 0x14, 13); return
                }
                check(!state.value.started || xyControllerState in setOf(0, 31)) { "Simulated job is already active" }
                xyPrintOrigin = reportedControllerState().first == 31
                xyControllerState = if (xyPrintOrigin) 32 else null
                fileIdentity = start
                mutableState.value = initialState(started = scenario != JobScenario.MISSING_COMPLETION)
                recovery = null
                onRecoveryCleared() // job_ctrl.cpp:913 prepares flash before normal Start.
                actionResult(frame, 0x14)
            }
            4 -> {
                require(frame.payload.isEmpty())
                check(state.value.started && !state.value.paused)
                if (scenario == JobScenario.REJECT_PAUSE) { actionResult(frame, 0x15, 9); return }
                stopJobSpindle()
                mutableState.value = state.value.copy(paused = true)
                if (xyPrintOrigin) xyControllerState = 4
                persistAdjustments()
                actionResult(frame, 0x15)
            }
            5 -> {
                require(frame.payload.isEmpty())
                if (xyControllerState != null && reportedControllerState().first !in setOf(4, 9)) {
                    actionResult(frame, 0x16, 206); return
                }
                check(state.value.started && state.value.paused)
                if (state.value.runoutLatched && telemetry.adjustmentState().filamentSensorEnabled) {
                    actionResult(frame, 0x16, 222)
                    return
                }
                mutableState.value = state.value.copy(paused = false)
                if (xyPrintOrigin) xyControllerState = 32
                actionResult(frame, 0x16)
            }
            6 -> {
                require(frame.payload.isEmpty())
                if (xyControllerState != null && reportedControllerState().first !in setOf(2, 4, 7, 10, 32, 68)) {
                    actionResult(frame, 0x17, 206); return
                }
                if (scenario == JobScenario.REJECT_STOP) { actionResult(frame, 0x17, 9); return }
                stopJobSpindle()
                mutableState.value = state.value.copy(started = false, paused = false, awaitingBatch = false)
                if (xyPrintOrigin) { xyControllerState = 31; xyPrintOrigin = false }
                persistAdjustments()
                actionResult(frame, 0x17)
            }
            0x0e, 0x10 -> {
                val value = JobTuningWire.decodeSet(frame.payload)
                // CNC and laser validate the module key and ignore the extruder byte.
                if (!fdm) {
                    if (value.moduleKey != 7) { emit(JobWire.responseFrame(frame, byteArrayOf(7))); return }
                    mutableState.value = state.value.copy(feedratePercent = listOf(value.percent))
                    emit(JobWire.responseFrame(frame))
                    return
                }
                if (value.extruder !in 0..1) { emit(JobWire.responseFrame(frame, byteArrayOf(6))); return }
                // Supplied FDM handlers ignore key and store signed int16 values.
                if (frame.commandId == 0x0e) mutableState.value = state.value.copy(
                    feedratePercent = state.value.feedratePercent.toMutableList().also { it[value.extruder] = value.percent })
                else mutableState.value = state.value.copy(
                    flowPercent = state.value.flowPercent.toMutableList().also { it[value.extruder] = value.percent })
                emit(JobWire.responseFrame(frame))
            }
            0x0f, 0x11 -> {
                require(frame.payload.isNotEmpty())
                val values = if (frame.commandId == 0x0f) state.value.feedratePercent else state.value.flowPercent
                emit(JobWire.responseFrame(frame, JobTuningWire.reply(frame.payload[0].toInt() and 255, values)))
            }
            7 -> {
                val saved = recovery
                val response = when {
                    saved == null || saved.identity.workType != (telemetry.machining?.workType ?: 0) -> JobWire.recoveryInfoResponse(208)
                    frame.payload.isEmpty() -> JobWire.recoveryInfoResponse(0, saved.identity.md5, saved.identity.fileName)
                    !fdm && frame.payload.contentEquals(byteArrayOf(1)) -> payload {
                        u8(0); u8(saved.identity.workType); u16(saved.toolheadId); u32(saved.nextLine)
                        u32(saved.nextLine); repeat(3) { i32(0) } // Synthetic token and G54 origin.
                    }
                    else -> byteArrayOf(6)
                }
                emit(JobWire.responseFrame(frame, response))
            }
            8 -> {
                val requested = JobWire.decodeRecoveryRequest(if (fdm) frame.payload else frame.payload.dropLast(4).toByteArray())
                val saved = recovery
                // emergency_handler.cpp: missing record207, wrong type/device13,
                // mismatched exact MD5/name6. These are distinct native rejections.
                val rejection = when {
                    saved == null -> 207
                    fdm && !telemetry.isFilamentPresent(telemetry.activeNozzle()) -> 222
                    saved.identity.workType != (telemetry.machining?.workType ?: 0) || saved.toolheadId != toolheadId -> 13
                    !fdm && PayloadReader(frame.payload.takeLast(4).toByteArray()).u32() != saved.nextLine -> 207
                    saved.identity.md5 != requested.md5 || saved.identity.fileName != requested.fileName -> 6
                    else -> 0
                }
                if (rejection != 0) {
                    emit(JobWire.responseFrame(frame, byteArrayOf(rejection.toByte())))
                    return
                }
                checkNotNull(saved)
                check(!state.value.started)
                fileIdentity = saved.identity
                mutableState.value = SimulatedJobState(started = true, recovered = true, nextRequestedLine = saved.nextLine,
                    consumedLines = saved.nextLine,
                    feedratePercent = saved.feedratePercent, flowPercent = saved.flowPercent)
                if (fdm) {
                    telemetry.restoreThermalState(saved.thermal)
                    telemetry.restoreAdjustmentState(saved.adjustments)
                    persistedSensorEnabled = saved.adjustments.filamentSensorEnabled
                } else telemetry.simulateHomed(true)
                recovery = null
                onRecoveryCleared() // job_ctrl.cpp:1207 prepares flash after successful recovery.
                actionResult(frame, 0x18)
            }
            9 -> {
                // Native clear handler has no payload/state validation or completion report.
                // This synthetic model covers successful clearing, not flash erase failures.
                recovery = null
                onRecoveryCleared()
                emit(JobWire.responseFrame(frame))
            }
            else -> throw IOException("Simulator does not implement job command ${frame.commandId}")
        }
    }

    private fun actionResult(frame: SacpFrame, completion: Int, result: Int = 0) {
        val notification = if (scenario == JobScenario.MISSING_COMPLETION) null else request(completion, byteArrayOf(result.toByte()), frame.senderId)
        val early = scenario == JobScenario.EARLY_COMPLETION && result == 0
        if (early && notification != null) emit(notification)
        emit(JobWire.responseFrame(frame))
        if (!early && notification != null) emit(notification)
    }

    private fun acceptBatch(frame: SacpFrame) {
        val request = checkNotNull(batchRequest) { "Unrequested batch response" }
        check(frame.sequence == request.sequence) { "Batch response sequence mismatch" }
        val batch = JobWire.decodeBatchResponse(frame.payload)
        check(batch.startLine == state.value.nextRequestedLine || repeating) { "Batch start does not match requested line" }
        check(batch.content.size < 511) { "Batch exceeds advertised capacity" }
        if (repeating) {
            check(previousBatchResponse!!.contentEquals(frame.payload)) { "Repeated batch response changed" }
            mutableState.value = state.value.copy(repeatedResponses = state.value.repeatedResponses + 1, awaitingBatch = false)
            batchRequest = null
            return
        }
        lastBatchRequest = request
        lastBatchResponse = frame.payload.copyOf()
        if (batch.result == JobWire.LAST_BATCH) {
            check(batch.content.isEmpty() && batch.endLineInclusive == batch.startLine - 1) { "Invalid EOF batch" }
            mutableState.value = state.value.copy(awaitingBatch = false)
            batchRequest = null
            notifyIssue(0)
            return
        }
        check(batch.result == 0) { "Rejected batch ${batch.result}" }
        val lines = batch.content.count { it == '\n'.code.toByte() }.toLong()
        check(lines > 0 && batch.content.last() == '\n'.code.toByte()) { "Batch must end each line with LF" }
        check(batch.endLineInclusive - batch.startLine + 1 == lines) { "Batch inclusive line range mismatch" }
        mutableState.value = state.value.copy(nextRequestedLine = batch.endLineInclusive + 1,
            consumedLines = batch.endLineInclusive + 1, acceptedBatches = state.value.acceptedBatches + 1,
            awaitingBatch = false)
        if (scenario == JobScenario.REPEATED_BATCH) {
            previousBatchResponse = frame.payload.copyOf()
            repeating = true
            mutableState.value = state.value.copy(awaitingBatch = true)
            emit(request)
        } else batchRequest = null
        if (scenario == JobScenario.NOTIFICATIONS && state.value.acceptedBatches == 1) notifyIssue(16)
    }

    private fun nextSequence(): Int = ((sequence + 1) and 65535).also { sequence = it }

    private fun notificationFrame(set: Int, id: Int, payload: ByteArray, peer: Int = 2): SacpFrame {
        val seq = nextSequence()
        requests[seq] = set to id
        if (peer == 0) remoteActionReceipts.add(seq)
        return SacpFrame(peer, 1, 0, seq, set, id, payload)
    }

    private fun emitCompletion(set: Int, id: Int, payload: ByteArray) {
        if (scenario != JobScenario.MISSING_COMPLETION) emit(notificationFrame(set, id, payload))
    }

    private fun emitCompletion(set: Int, id: Int, result: Int) =
        emitCompletion(set, id, byteArrayOf(result.toByte()))

    private fun reply(frame: SacpFrame, payload: ByteArray, toSender: Boolean = false) =
        emit(frame.copy(receiverId = if (toSender) frame.senderId else 2, senderId = 1, attribute = 1, payload = payload))

    private fun reply(frame: SacpFrame, result: Int, toSender: Boolean = false) =
        reply(frame, byteArrayOf(result.toByte()), toSender)

    private inline fun ackAndComplete(frame: SacpFrame, crossinline complete: () -> Unit) {
        if (scenario == JobScenario.EARLY_COMPLETION) complete()
        reply(frame, 0)
        if (scenario != JobScenario.EARLY_COMPLETION) complete()
    }

    private fun request(command: Int, payload: ByteArray, peer: Int = 2): SacpFrame {
        val seq = nextSequence()
        if (command != JobWire.BATCH) requests[seq] = JobWire.COMMAND_SET to command
        if (peer == 0) remoteActionReceipts.add(seq)
        return SacpFrame(peer, 1, 0, seq, JobWire.COMMAND_SET, command, payload)
    }

    /** Registered controller/FDM/bed nodes use source minimum periods and independent timer ownership. */
    private fun subscription(frame: SacpFrame) {
        val subscribing = frame.commandId == 0
        val minimumLength = if (subscribing) 4 else 2
        val result = if (frame.payload.size < minimumLength) 6 else {
            val reader = PayloadReader(frame.payload)
            val node = reader.u8() to reader.u8()
            val key = SubscriptionKey(frame.senderId, node)
            val period = if (subscribing) reader.u16() else 0
            val old = subscriptions[key]
            when {
                subscribing && period < 500 -> 6
                node != (1 to 0xa0) && node != jobProgressNode &&
                    !(fdm && node in setOf(0x10 to 0xa0, 0x14 to 0xa0, 0x10 to 0xa3)) &&
                    !(node == (0x12 to 0xa0) && telemetry.machining?.supportsLaserSafety == true) &&
                    !(node == (0x18 to 0xa0) && telemetry.dryerState() != null) &&
                    !(node == (0x15 to 0xa0) && enclosurePresent) -> if (subscribing) 9 else 6
                !subscribing && old == null -> 6
                else -> {
                    if (!subscribing) subscriptions.remove(key)?.job?.cancel()
                    else if (old?.period != period) {
                        old?.job?.cancel()
                        val timer = reportScope.launch {
                            while (isActive) {
                                delay(period.toLong())
                                synchronized(lock) { if (isActive && !queue.isClosed) reportNode(node, frame.senderId) }
                            }
                        }
                        subscriptions[key] = Subscription(period, timer)
                    }
                    0
                }
            }
        }
        reply(frame, result, toSender = true)
    }

    private fun reportedControllerState(): Pair<Int, Boolean> = controllerStateOverride ?: (when {
        replacementPowerDomains != 0 -> 13
        cncCalibrating -> 95
        zCalibration.mode != null -> checkNotNull(zCalibration.controllerState)
        autoBedCalibration.active -> 33
        manualBedCalibration.active -> 34
        xyControllerState != null -> checkNotNull(xyControllerState)
        state.value.completed || !state.value.started -> 0
        state.value.paused -> 4
        else -> 2
    } to false)

    private fun reportNode(node: Pair<Int, Int>, peer: Int = 2) {
        val data = when (node) {
            1 to 0xa0 -> {
                val fixture = reportedControllerState()
                byteArrayOf(0, fixture.first.toByte(), if (fixture.second) 1 else 0)
            }
            jobProgressNode -> JobWire.consumedLines(state.value.consumedLines ?: 0L)
            0x10 to 0xa0 -> telemetry.extruderReport()
            0x12 to 0xa0 -> checkNotNull(telemetry.machining).safetyReport()
            0x14 to 0xa0 -> telemetry.bedReport()
            0x10 to 0xa3 -> telemetry.fanReport()
            0x18 to 0xa0 -> telemetry.dryerReport()
            0x15 to 0xa0 -> telemetry.enclosureReport()
            else -> error("Unknown report node")
        }
        emit(SacpFrame(peer, 1, 1, nextSequence(), node.first, node.second, data))
    }

    private fun persistAdjustments() {
        persistedSensorEnabled = telemetry.adjustmentState().filamentSensorEnabled
    }

    private fun manualBedCalibration(frame: SacpFrame) {
        if (motionDispatchBlocked) { reply(frame, 17); return }
        val value = frame.payload.firstOrNull()?.toInt()?.and(255)
        val idle = reportedControllerState().first == 0
        when (frame.commandId) {
            0 -> reply(frame, manualBedCalibration.enter(value, idle, levelingAllowed))
            3 -> {
                val result = manualBedCalibration.startResult(value, levelingAllowed)
                reply(frame, result)
                if (result == 0) {
                    manualBedCalibration.start(checkNotNull(value))
                    persistAdjustments()
                }
            }
            else -> ackAndComplete(frame) {
                val result = if (frame.commandId == 4) manualBedCalibration.point(value)
                    else if (value == null) 6 else manualBedCalibration.exit(value != 0, idle, levelingAllowed)
                emitCompletion(0xa0, if (frame.commandId == 4) 0x0b else 0x0c, result)
            }
        }
    }

    /** Native mode101 owns a real job; this models statuses, never calibration motion or storage. */
    private fun xyCalibration(frame: SacpFrame) {
        if (motionDispatchBlocked) { reply(frame, 17); return }
        val value = frame.payload.singleOrNull()?.toInt()?.and(255)
        if (frame.commandId == 0) {
            val result = when {
                value != 101 -> 6
                reportedControllerState().first != 0 -> 11
                !levelingAllowed -> 14
                else -> { xyControllerState = 31; 0 }
            }
            reply(frame, result)
            return
        }
        ackAndComplete(frame) {
            val current = reportedControllerState().first
            val result = when {
                value == null -> 6
                current == 0 -> 0
                current !in 31..37 && !(xyPrintOrigin && current in setOf(1, 2, 3, 4, 10)) -> 13
                current in setOf(3, 10, 32) -> 10
                else -> {
                    // Neither save nor cancel rolls back the already-written module/RAM offsets.
                    xyControllerState = 0
                    // Native exit does not clear JobCtrl's saved start origin, even when paused.
                    if (value != 0 && !levelingAllowed) 12 else 0
                }
            }
            emitCompletion(0xa0, 0x0c, result)
        }
    }

    private fun zCalibration(frame: SacpFrame) {
        if (frame.commandId == 9) { reply(frame, 13); return }
        if (motionDispatchBlocked) { reply(frame, 17); return }
        val value = frame.payload.singleOrNull()?.toInt()?.and(255)
        val idle = reportedControllerState().first == 0
        when (frame.commandId) {
            0 -> reply(frame, zCalibration.enter(value, idle, levelingAllowed))
            3 -> reply(frame, 11)
            else -> ackAndComplete(frame) {
                val previousMode = zCalibration.mode
                val result = when (frame.commandId) {
                    0x12 -> zCalibration.detect(value)
                    0x13 -> zCalibration.sensor(value)
                    4 -> 11
                    else -> if (value == null) 6 else zCalibration.exit(value != 0, idle, levelingAllowed)
                }
                // Initial live-Z clearing saves settings even when homing then fails.
                // Cancel and rejected saves must not persist unrelated RAM adjustments.
                val savedSettings = when (frame.commandId) {
                    0x12 -> value == 0 && previousMode in 52..53
                    0x13 -> value == 0 && previousMode == 54
                    6 -> value != null && value != 0 && !idle && previousMode != null && levelingAllowed && result == 0
                    else -> false
                }
                if (savedSettings) persistAdjustments()
                val completion = when (frame.commandId) { 0x12 -> 0x17; 0x13 -> 0x18; 4 -> 0x0b; else -> 0x0c }
                emitCompletion(0xa0, completion, result)
            }
        }
    }

    private fun autoBedCalibration(frame: SacpFrame) {
        // Abort is a normal-thread callback and bypasses the occupied motion dispatcher.
        if (frame.commandId == 9) { reply(frame, autoBedCalibration.abort()); return }
        if (motionDispatchBlocked) { reply(frame, 17); return }
        val value = frame.payload.firstOrNull()?.toInt()?.and(255)
        val idle = reportedControllerState().first == 0
        when (frame.commandId) {
            0 -> reply(frame, if (value == 2) autoBedCalibration.enter(idle, levelingAllowed) else 11)
            3 -> {
                val result = autoBedCalibration.startResult(value, levelingAllowed)
                reply(frame, result)
                if (result == 0) {
                    autoBedStartRequest = frame
                    autoBedCalibration.start(checkNotNull(value))
                    persistAdjustments()
                }
            }
            else -> ackAndComplete(frame) {
                val result = if (frame.commandId == 4) 11 else if (value == null) 6
                    else autoBedCalibration.exit(value != 0, idle, levelingAllowed)
                emitCompletion(0xa0, if (frame.commandId == 4) 0x0b else 0x0c, result)
            }
        }
    }

    private fun moveXYZ(frame: SacpFrame) {
        if (motionDispatchBlocked) { reply(frame, 17); return }
        val targets = try {
            val reader = PayloadReader(frame.payload)
            val count = reader.u8()
            require(count in 1..4 && frame.payload.size == 4 + count * 5)
            val values = List(count) { dev.snapmaker.reloaded.protocol.AxisValue(reader.u8(), reader.fixed()) }
            reader.u16() // Speed is encoded, but no synthetic timing or movement physics is inferred.
            require(reader.u8() == 0 && values.all { telemetry.supportsAxis(it.axis) } && values.map { it.axis }.distinct().size == count)
            values
        } catch (_: IllegalArgumentException) { reply(frame, 6); return }
        if (!movingAllowed) { reply(frame, 14); return }
        if (zDownBlocked && targets.any { it.axis == 2 && it.value < telemetry.position(2) }) { reply(frame, 200); return }
        ackAndComplete(frame) {
            telemetry.moveXYZ(targets)
            emitCompletion(1, 0x33, telemetry.coordinatesReport())
        }
    }

    private fun home(frame: SacpFrame) {
        val axis = frame.payload.singleOrNull()?.toInt()?.and(255)
        val rejection = when {
            motionDispatchBlocked -> 17
            axis == null || axis !in 0..3 -> 6
            !homingAllowed -> 12
            else -> 0
        }
        if (rejection != 0) { reply(frame, rejection); return }
        ackAndComplete(frame) {
            telemetry.applyHomeResult(checkNotNull(axis), homeResult)
            emitCompletion(1, 0x36, homeResult)
        }
    }

    private fun selectNozzle(frame: SacpFrame) {
        if (motionDispatchBlocked) { reply(frame, 17); return }
        // toolhead_fdm.cpp: ACK receipt, then motion-thread result 10:0b. The
        // module key is ignored. Reject index 2 rather than emulate native OOB.
        ackAndComplete(frame) {
            val index = frame.payload.getOrNull(1)?.toInt()?.and(255)
            val result = when {
                index == null || index !in 0..1 -> 6
                toolheadId != 13 || !telemetry.isHomed() -> 10
                else -> {
                    // Synthetic successful feedback only: no physical CAN result,
                    // switch motion, coordinate compensation, or thermal changes.
                    telemetry.simulateActiveNozzle(index)
                    0
                }
            }
            emitCompletion(0x10, 0x0b, result)
        }
    }

    private fun extrude(frame: SacpFrame) {
        if (motionDispatchBlocked) { reply(frame, 17); return }
        // Deliberately no thermal or motion physics. Exercise acceptance/result ordering only.
        require(frame.payload.size == 18) { "Malformed extrusion request" }
        ackAndComplete(frame) {
            if (scenario != JobScenario.MISSING_COMPLETION) {
                mutableState.value = state.value.copy(extrusionReports = state.value.extrusionReports + 1)
            }
            emitCompletion(0x10, 0x0c, 0)
        }
    }

    private fun liveZ(frame: SacpFrame) {
        val extruderCount = if (toolheadId == 13) 2 else 1
        if (frame.commandId == 0x16) {
            if (frame.payload.size != 1) { reply(frame, 6); return }
            val values = telemetry.adjustmentState()
            reply(frame, payload {
                u8(0); u8(frame.payload[0].toInt() and 255); u8(extruderCount)
                repeat(extruderCount) { u8(it); i32(values.liveZReadback(it)) }
            })
            return
        }
        // Source acknowledges receipt before validation, then sends a separate one-byte result.
        reply(frame, 0)
        val result = if (frame.payload.size != 6) 6 else if (reportedControllerState().first !in setOf(0, 2, 4, 32, 68)) 13 else {
            val reader = PayloadReader(frame.payload)
            reader.u8() // Native handler ignores the module key.
            val extruder = reader.u8(); val offset = reader.u32().toInt()
            if (extruder !in 0 until extruderCount || offset !in -500..500) 6 else {
                val values = telemetry.adjustmentState()
                // Native idle/paused active-nozzle adjustment moves by the float offset delta,
                // then restores logical Z. Printing babysteps; an inactive nozzle only changes
                // its value. Keep reported coordinates unchanged; physical effects and EEPROM
                // persistence are outside this fixture's model.
                telemetry.restoreAdjustmentState(if (extruder == 0) values.copy(liveZ0 = offset) else values.copy(liveZ1 = offset))
                0
            }
        }
        emitCompletion(0xa0, 0x19, result)
    }

    private fun emit(frame: SacpFrame) { queue.offer(frame) }
}
