package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private val MANUAL_IDLE_MODES = setOf(ControllerMode.IDLE)
private val MANUAL_ACTIVE_MODES = setOf(ControllerMode.MANUAL_BED_LEVELING)
private val MANUAL_TRANSITION_MODES = setOf(ControllerMode.IDLE, ControllerMode.MANUAL_BED_LEVELING)
private val MANUAL_HOME_RESTRICTIONS = setOf(0, 2, 8, 14)
private val MANUAL_Z_STEPS = setOf(-5000, -1000, -100, -20, 20, 100, 1000, 5000)
private val MANUAL_CANCELLABLE_PHASES = setOf(ManualBedCalibrationPhase.ACTIVE, ManualBedCalibrationPhase.UNKNOWN, ManualBedCalibrationPhase.FAILED)
private val MANUAL_TERMINAL_PHASES = setOf(ManualBedCalibrationPhase.SAVED, ManualBedCalibrationPhase.CANCELLED, ManualBedCalibrationPhase.FAILED)

enum class ManualBedCalibrationPhase { READY, ACTIVE, SAVED, CANCELLED, FAILED, UNKNOWN }

data class ManualBedCalibrationState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val phase: ManualBedCalibrationPhase = ManualBedCalibrationPhase.READY,
    val grid: Int? = null,
    val ordinal: Int = 0,
    val currentPoint: Int? = null,
    val coordinates: CoordinateInfo? = null,
    val error: String? = null,
    val lastResult: Int? = null,
    val faults: FaultObservation? = null,
)

/**
 * Exclusive manual calibration owner; native firmware owns point geometry and motion limits.
 * Readbacks do not establish physical clearance, compensation or flash durability.
 * Entry/start may reset stored live-Z even after cancel.
 */
class ManualBedCalibrationSession(
    scope: CoroutineScope,
    private val lease: ControllerLease,
) {
    constructor(scope: CoroutineScope, transportFactory: () -> ByteTransport,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : this(scope, ControllerLease.owned(scope, transportFactory, ioDispatcher))
    private val mutableState = MutableStateFlow(ManualBedCalibrationState())
    val state: StateFlow<ManualBedCalibrationState> = mutableState.asStateFlow()
    private val session = lease.controller
    private val gate = SessionActionGate(session, session::abort)
    private var entered = false
    private var interrupted = false
    private var coordinateFrame: CoordinateInfo? = null
    private var allowedModes = MANUAL_IDLE_MODES
    private var sentRestrictions = emptySet<Int>()
    private var route: BedCalibrationGrid? = null
    private var head: ModuleInfo? = null
    private var bed: ModuleInfo? = null
    init { lease.callbacks(
        onFaults = { faults -> observeFaults(faults) },
        onControllerState = { report -> observeControllerState(report) },
        onConnected = { mutableState.value = state.value.copy(connected = true) },
        onLost = { reason ->
            mutableState.value = state.value.copy(connected = false, coordinates = null, faults = null,
                phase = if (!terminal() && (entered || gate.sent)) ManualBedCalibrationPhase.UNKNOWN else state.value.phase,
                error = state.value.error ?: "Connection lost: $reason")
        }) }

    init {
        for (command in listOf(MotionCommands.home(HomeAxis.ALL),
            MotionCommands.move(listOf(AxisPosition(MotionAxis.Z, FixedPoint(0))), 1800),
            CalibrationCommands.probePoint(2, 1), CalibrationCommands.exit(false))) {
            session.registerCompletion(checkNotNull(command.completion))
        }
    }

    suspend fun connect() = action(requireConnected = false) {
        try {
            lease.connect()
            val (h, b) = requireModel3FdmHardware(session)
            head = h; bed = b
            session.subscribeControllerState()
            freshMode(ControllerMode.IDLE)
            session.requireNoRecovery()
            ensureMachineCoordinateSystem(session) { immediate(it, ControllerMode.IDLE) }
            readCoordinates(requireHomed = false)
            freshMode(ControllerMode.IDLE)
        } catch (failure: Throwable) {
            withContext(NonCancellable) { lease.close() }
            throw failure
        }
    }

    suspend fun begin(grid: Int) = action {
        check(state.value.phase == ManualBedCalibrationPhase.READY) { "Calibration has already been started" }
        val planned = BedCalibrationGrid.forSize(grid)
        verifyHead(requireLeft = false)
        val coordinates = readCoordinates(requireHomed = false)
        freshMode(ControllerMode.IDLE)
        session.requireNoRecovery()
        if (!coordinates.homed) {
            completed(MotionCommands.home(HomeAxis.ALL), ControllerMode.IDLE, MANUAL_HOME_RESTRICTIONS)
            readCoordinates()
        }
        freshMode(ControllerMode.IDLE)
        update { allowedModes = MANUAL_TRANSITION_MODES; this }
        immediate(CalibrationCommands.enter(CalibrationMode.MANUAL_BED), ControllerMode.IDLE)
        synchronized(session) { entered = true; route = planned; coordinateFrame = state.value.coordinates }
        update { copy(grid = grid) }
        freshMode(ControllerMode.MANUAL_BED_LEVELING)
        update { allowedModes = MANUAL_ACTIVE_MODES; this }
        immediate(CalibrationCommands.startBed(grid), ControllerMode.MANUAL_BED_LEVELING)
        visit(0)
    }

    suspend fun nextPoint() = action {
        requireActive()
        val planned = checkNotNull(route)
        check(state.value.ordinal < planned.totalPoints) { "All planned points have been visited" }
        visit(state.value.ordinal)
    }

    private suspend fun visit(index: Int) {
        val planned = checkNotNull(route)
        val point = planned.pointsInOrder[index]
        verifyHead(requireLeft = index > 0)
        readCoordinates()
        freshMode(ControllerMode.MANUAL_BED_LEVELING)
        completed(CalibrationCommands.probePoint(planned.grid, point), ControllerMode.MANUAL_BED_LEVELING)
        readCoordinates()
        verifyHead(requireLeft = true)
        observe {
            check(!interrupted) { "Calibration outcome unknown after interruption" }
            copy(phase = ManualBedCalibrationPhase.ACTIVE, ordinal = index + 1, currentPoint = point)
        }
    }

    suspend fun adjustZ(delta: FixedPoint) = action {
        requireActive()
        require(delta.milliunits in MANUAL_Z_STEPS) {
            "Manual Z step must be signed 0.02, 0.1, 1 or 5 mm"
        }
        verifyHead(requireLeft = true)
        val initial = readCoordinates()
        val target = FixedPoint(Math.addExact(position(initial, MotionAxis.Z).milliunits, delta.milliunits))
        freshMode(ControllerMode.MANUAL_BED_LEVELING)
        val completion = completed(MotionCommands.move(listOf(AxisPosition(MotionAxis.Z, target)), 1800),
            ControllerMode.MANUAL_BED_LEVELING)
        validateCoordinates(completion)
        val observed = readCoordinates()
        // Native clamping can affect any destination axis. Confirm the actual
        // completion/readback, not exact arrival at the requested target.
        check(axesWithinMilliunitTolerance(completion, observed)) { "Z move readback mismatch" }
        verifyHead(requireLeft = true)
    }

    suspend fun save() = action {
        requireActive()
        check(state.value.ordinal == checkNotNull(route).totalPoints) { "Visit every planned point before saving" }
        exit(save = true)
    }

    suspend fun cancel() = action {
        check(entered && state.value.phase in MANUAL_CANCELLABLE_PHASES) { "No owned calibration to cancel" }
        exit(save = false)
    }

    private suspend fun exit(save: Boolean) {
        verifyHead(requireLeft = save)
        readCoordinates(requireFrame = save)
        val exitRestrictions = if (save) levelingRestrictions else movementRestrictions
        freshMode(ControllerMode.MANUAL_BED_LEVELING, exitRestrictions, allowUncertain = !save)
        update { allowedModes = MANUAL_TRANSITION_MODES; this }
        try {
            completed(CalibrationCommands.exit(save), ControllerMode.MANUAL_BED_LEVELING,
                exitRestrictions, allowUncertain = !save)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // Native failed save may still perform cleanup. Never keep an ACTIVE route then.
            if (session.connected && session.nextControllerState().mode == ControllerMode.IDLE) {
                entered = false
                allowedModes = MANUAL_IDLE_MODES
                update { copy(phase = ManualBedCalibrationPhase.FAILED) }
                readCoordinates()
            }
            throw failure
        }
        freshMode(ControllerMode.IDLE, emptySet(), allowUncertain = true)
        readCoordinates(requireFrame = save)
        update {
            if (save) check(!interrupted) { "Save outcome unknown after interruption" }
            entered = false
            allowedModes = MANUAL_IDLE_MODES
            copy(phase = if (save) ManualBedCalibrationPhase.SAVED else ManualBedCalibrationPhase.CANCELLED)
        }
        if (!save) bed?.let { module ->
            freshMode(ControllerMode.IDLE, emptySet(), allowUncertain = true)
            coolBedToZero(session, module.key, { cmd ->
                immediate(cmd, ControllerMode.IDLE, emptySet(), allowUncertain = true)
            }, "Cancelled; bed cooldown readback mismatch")
        }
    }

    private suspend fun verifyHead(requireLeft: Boolean) = try {
        val tool = checkNotNull(head)
        val current = session.query(ReadOnlyCommands.modules()).singleOrNull { it.status == 2 && (it.deviceId == 0 || it.deviceId == 13) }
        check(current == tool) { "FDM toolhead changed or is unavailable" }
        val status = session.query(ReadOnlyCommands.fdmStatus(tool.key))
        val count = if (tool.deviceId == 13) 2 else 1
        check(status.key == tool.key && status.status == 2 &&
            validDualExtruders(status.extruders, count = count) &&
            (!requireLeft || status.extruders.single { it.activeStatus == 1 }.index == 0)) { "Active nozzle readback mismatch" }
    } catch (failure: Exception) {
        if (entered && !terminal()) update { copy(phase = ManualBedCalibrationPhase.UNKNOWN) }
        throw failure
    }

    private suspend fun readCoordinates(requireHomed: Boolean = true, requireFrame: Boolean = true): CoordinateInfo = try {
        val coordinates = session.query(ReadOnlyCommands.coordinates())
        validateCoordinates(coordinates, requireHomed, requireFrame)
        observe { copy(coordinates = coordinates) }
        coordinates
    } catch (failure: Exception) {
        update { copy(coordinates = null,
            phase = if (entered && !terminal()) ManualBedCalibrationPhase.UNKNOWN else phase) }
        throw failure
    }

    private fun validateCoordinates(coordinates: CoordinateInfo, requireHomed: Boolean = true, requireFrame: Boolean = true): Unit = try {
        check(coordinates.hasMachineXyz() && (!requireHomed || coordinates.homed)) {
            "Valid machine XYZ coordinates and required homing must be confirmed"
        }
        val previous = coordinateFrame
        check(!requireFrame || !entered || previous == null || coordinates.sameMachineFrame(previous)) {
            "Calibration coordinate frame changed"
        }
    } catch (failure: Exception) {
        if (entered && !terminal()) update { copy(phase = ManualBedCalibrationPhase.UNKNOWN) }
        throw failure
    }

    private fun position(coordinates: CoordinateInfo, axis: MotionAxis) = coordinates.fixedAxis(axis)
    private fun requireActive() = check(state.value.phase == ManualBedCalibrationPhase.ACTIVE) { "No confirmed active point" }
    private fun terminal() = state.value.phase in MANUAL_TERMINAL_PHASES && !entered

    private suspend fun freshMode(mode: ControllerMode, restrictions: Set<Int> = levelingRestrictions, allowUncertain: Boolean = false) =
        session.freshModeCheck(session) { guard(mode, restrictions, allowUncertain) }

    private fun guard(mode: ControllerMode, restrictions: Set<Int> = levelingRestrictions, allowUncertain: Boolean = false) {
        if (!allowUncertain) check(!interrupted) { "Calibration outcome unknown after interruption" }
        // Null fault inventory remains unobserved; native command guards still apply.
        if (restrictions.isNotEmpty()) check(!session.faults.value.hasBlockedRestriction(restrictions)) {
            "Controller restrictions block calibration: ${session.faults.value?.restrictions}"
        }
        check(!gate.closed && session.connected && gate.operation != null && state.value.busy) { "Calibration is not reserved and connected" }
        val report = session.controllerReports.value?.records?.singleOrNull()
        if (report?.mode != mode || report.motionQueued) {
            if (entered && !terminal()) update { copy(phase = ManualBedCalibrationPhase.UNKNOWN) }
            error("Controller must report ${mode.name} without queued motion")
        }
    }

    private fun result(value: Int, immediate: Boolean = false) {
        update { copy(lastResult = value) }
        if (value == 17 && immediate) throw RejectedDispatch()
        check(value == 0) { "Controller reported calibration failure ($value)" }
    }

    private suspend fun immediate(command: ControllerCommand<Unit>, mode: ControllerMode,
        restrictions: Set<Int> = levelingRestrictions, allowUncertain: Boolean = false) {
        result(session.immediateCommand(command) {
            synchronized(session) { guard(mode, restrictions, allowUncertain); sentRestrictions = restrictions; gate.sent = true }
        }, immediate = true)
    }

    private suspend fun <T> completed(command: ControllerCommand<T>, mode: ControllerMode,
        restrictions: Set<Int> = levelingRestrictions, allowUncertain: Boolean = false): T {
        var immediateResult: Int? = null
        val reply = session.completedCommand(command, guard = { guard(mode, restrictions, allowUncertain) },
            beforeSend = { sentRestrictions = restrictions; gate.sent = true }, onImmediate = { immediateResult = it })
        result(reply.result, immediate = immediateResult == 17)
        return checkNotNull(reply.value) { "Missing command completion" }
    }

    private fun observe(block: ManualBedCalibrationState.() -> ManualBedCalibrationState) = synchronized(session) {
        check(!gate.closed && session.connected) { "Calibration disconnected before readback" }
        mutableState.value = state.value.block()
    }

    private fun update(block: ManualBedCalibrationState.() -> ManualBedCalibrationState) = synchronized(session) {
        mutableState.value = state.value.block()
    }

    private fun blocked(code: Int, restrictions: Set<Int>) = isRestrictionBlocked(code, restrictions)

    /** Latch uncertainty during owned calibration; a later clear never resumes the route. */
    private fun observeControllerState(report: ControllerStateReport): Unit = synchronized(session) {
        if (!gate.closed && !terminal() && (entered || gate.sent) && report.mode !in allowedModes) {
            interrupted = true
            mutableState.value = state.value.copy(phase = ManualBedCalibrationPhase.UNKNOWN,
                error = "Controller mode changed during manual calibration")
        }
    }

    private fun observeFaults(reported: FaultObservation) {
        val faults = if (!gate.closed && session.connected) reported else null
        if (!terminal() && (entered || gate.sent) && faults?.restrictions?.any {
            blocked(it, levelingRestrictions) || it in sentRestrictions
        } == true) interrupted = true
        mutableState.value = state.value.copy(faults = faults,
            phase = if (interrupted && !terminal()) ManualBedCalibrationPhase.UNKNOWN else state.value.phase)
    }

    private suspend fun action(requireConnected: Boolean = true, block: suspend () -> Unit) = gate.run(
        checkStart = { if (requireConnected) check(session.connected) { "Calibration is disconnected" } },
        onStarted = { sentRestrictions = emptySet(); mutableState.value = state.value.copy(busy = true, error = null, lastResult = null) },
        onFailure = { failure ->
            update {
                if (failure is RejectedDispatch) allowedModes = if (entered) MANUAL_ACTIVE_MODES else MANUAL_IDLE_MODES
                copy(error = failure.message ?: "Calibration failed",
                    phase = if (gate.sent && !terminal() && (failure !is RejectedDispatch || entered && phase != ManualBedCalibrationPhase.ACTIVE))
                        ManualBedCalibrationPhase.UNKNOWN else phase)
            }
        },
        onFinally = { sentRestrictions = emptySet(); mutableState.value = state.value.copy(busy = false) },
        block = block,
    )

    /** Disconnect only. Does not exit calibration, move axes or change heater targets. */
    suspend fun close() = gate.close("Manual calibration closed during operation", onFinally = { hadOperation -> if (!hadOperation) lease.close() })
}
