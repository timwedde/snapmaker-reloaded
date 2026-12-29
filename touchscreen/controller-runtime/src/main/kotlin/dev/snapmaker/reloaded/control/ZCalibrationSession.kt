package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class ZCalibrationProcedure(val calibrationMode: CalibrationMode, val controllerMode: ControllerMode, val steps: Int) {
    AUTOMATIC(CalibrationMode.AUTO_BED_DETECTION, ControllerMode.AUTO_BED_DETECTION, 2),
    MANUAL(CalibrationMode.MANUAL_BED_DETECTION, ControllerMode.MANUAL_BED_DETECTION, 2),
    SENSOR(CalibrationMode.PROBE_SENSOR, ControllerMode.PROBE_CALIBRATION, 4),
}
enum class ZCalibrationPhase { READY, ACTIVE, READY_TO_SAVE, ACCEPTED, CANCELLED, UNKNOWN }
data class ZCalibrationState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val phase: ZCalibrationPhase = ZCalibrationPhase.READY,
    val procedure: ZCalibrationProcedure? = null,
    val completedSteps: Int = 0,
    val coordinates: CoordinateInfo? = null,
    val fdm: FdmStatus? = null,
    val rightNozzleOffsets: List<AxisValue>? = null,
    val faults: FaultObservation? = null,
    val error: String? = null,
    val lastResult: Int? = null,
) {
    val manualExtruder: Extruder? get() = when (procedure) {
        ZCalibrationProcedure.MANUAL -> when (completedSteps) { 1 -> Extruder.LEFT; 2 -> Extruder.RIGHT; else -> null }
        ZCalibrationProcedure.SENSOR -> when (completedSteps) { 3 -> Extruder.RIGHT; 4 -> Extruder.LEFT; else -> null }
        else -> null
    }
}

/** Ordered dual-head procedure. Native motion owns transformed limits and probe travel.
 * The source exposes no pending probe/contact validity query. ACCEPTED means ordered controller
 * completions and finite RAM offset readback only, never physical quality or flash persistence.
 */
class ZCalibrationSession(
    private val session: ControllerSession,
) {
    private val mutableState = MutableStateFlow(ZCalibrationState())
    val state: StateFlow<ZCalibrationState> = mutableState.asStateFlow()
    private val gate = SessionActionGate(session, session::abort)
    private var attached = false
    private var entered = false
    private var interrupted = false
    private var head: ModuleInfo? = null
    private var bed: ModuleInfo? = null
    private val restrictions = setOf(0, 1, 2, 5, 8)
    private var allowedModes = setOf(ControllerMode.IDLE)
    private val events = ControllerSession.Events(
        onLost = { reason -> update {
            if (entered || gate.sent) interrupted = true
            copy(connected = false, coordinates = null, fdm = null, faults = null,
                phase = if ((entered || gate.sent) && !terminal()) ZCalibrationPhase.UNKNOWN else phase,
                error = error ?: "Connection lost: $reason")
        } }, onFaults = { observeFaults(it) }, onControllerState = { report ->
            if ((entered || gate.sent) && !gate.closed && (report.mode !in allowedModes || !state.value.busy && report.motionQueued))
                unknown("Controller mode or queued motion changed during Z calibration")
        })

    init {
        listOf(MotionCommands.home(HomeAxis.ALL),
            MotionCommands.move(listOf(AxisPosition(MotionAxis.Z, FixedPoint(0))), 1800),
            CalibrationCommands.detectBedPosition(Extruder.LEFT),
            CalibrationCommands.probeSensor(ProbeSensorStep.PROBE_LEFT), CalibrationCommands.exit(false))
            .forEach { session.registerCompletion(checkNotNull(it.completion)) }
    }

    suspend fun attach() = action(requireConnected = false) {
        session.attachStage(events, isAttached = { attached }, onAttach = {
            synchronized(session) {
                attached = true
                check(!gate.closed && session.connected) { "Controller disconnected during stage attachment" }
                mutableState.value = state.value.copy(connected = true, faults = session.faults.value)
            }
        }, rollback = {
            attached = false; update { copy(connected = false) }
        }) {
            val (h, b) = requireModel3FdmHardware(session, requireDualHead = true)
            head = h; bed = b
            session.subscribeControllerState()
            freshMode(ControllerMode.IDLE)
            session.requireNoRecovery()
            ensureMachineCoordinateSystem(session) { immediate(it, ControllerMode.IDLE) }
            readback(requireHomed = false)
            freshMode(ControllerMode.IDLE)
        }
    }

    /** Home, enter and execute the first step; later steps require explicit next(). */
    suspend fun begin(procedure: ZCalibrationProcedure) = action {
        check(state.value.phase == ZCalibrationPhase.READY && !entered) { "Calibration has already begun" }
        readback(requireHomed = false)
        freshMode(ControllerMode.IDLE)
        session.requireNoRecovery()
        if (!checkNotNull(state.value.coordinates).homed) {
            completed(MotionCommands.home(HomeAxis.ALL), ControllerMode.IDLE, setOf(0, 2, 8, 14))
            readback()
        }
        freshMode(ControllerMode.IDLE)
        update { allowedModes = setOf(ControllerMode.IDLE, procedure.controllerMode); copy(procedure = procedure) }
        immediate(CalibrationCommands.enter(procedure.calibrationMode), ControllerMode.IDLE)
        update { entered = true; copy(phase = ZCalibrationPhase.ACTIVE) }
        freshMode(procedure.controllerMode)
        update { allowedModes = setOf(procedure.controllerMode); this }
        step()
    }

    suspend fun next() = action {
        requireActive()
        check(state.value.completedSteps < checkNotNull(state.value.procedure).steps) { "Every ordered step is complete" }
        checkUnchanged()
        step()
    }

    private suspend fun step() {
        val previous = checkNotNull(state.value.coordinates)
        val procedure = checkNotNull(state.value.procedure)
        val index = state.value.completedSteps
        val command = if (procedure == ZCalibrationProcedure.SENSOR)
            CalibrationCommands.probeSensor(ProbeSensorStep.values().single { it.wireValue == index })
        else CalibrationCommands.detectBedPosition(if (index == 0) Extruder.LEFT else Extruder.RIGHT)
        freshMode(procedure.controllerMode)
        completed(command, procedure.controllerMode)
        freshMode(procedure.controllerMode)
        readback(expectedNozzle = if (procedure == ZCalibrationProcedure.SENSOR && index == 3 || index == 0) 0 else 1)
        requireFrame(previous, checkNotNull(state.value.coordinates))
        update {
            check(!interrupted) { "Calibration interrupted before step readback" }
            copy(completedSteps = index + 1,
                phase = if (index + 1 == procedure.steps) ZCalibrationPhase.READY_TO_SAVE else ZCalibrationPhase.ACTIVE)
        }
    }

    suspend fun adjustZ(delta: FixedPoint) = action {
        requireActive()
        checkNotNull(state.value.manualExtruder) { "Jogging requires a manual contact stage" }
        require(delta.milliunits in setOf(-5000, -1000, -100, -20, 20, 100, 1000, 5000)) {
            "Z step must be signed 0.02, 0.1, 1 or 5mm"
        }
        checkUnchanged()
        val initial = checkNotNull(state.value.coordinates)
        val target = FixedPoint(Math.addExact(position(initial, MotionAxis.Z).milliunits, delta.milliunits))
        val mode = checkNotNull(state.value.procedure).controllerMode
        freshMode(mode)
        val completion = completed(MotionCommands.move(listOf(AxisPosition(MotionAxis.Z, target)), 1800), mode)
        requireFrame(initial, completion)
        freshMode(mode)
        readback(expectedNozzle = checkNotNull(state.value.manualExtruder).wireValue)
        val observed = checkNotNull(state.value.coordinates)
        requireFrame(initial, observed)
        // Native limits may clamp every destination axis. Confirm actual readback,
        // without treating the requested target or unchanged XY as physical proof.
        check(axesWithinMilliunitTolerance(completion, observed)) { "Jog completion/readback mismatch" }
    }

    suspend fun save() = action {
        check(state.value.phase == ZCalibrationPhase.READY_TO_SAVE && !interrupted) { "Complete every ordered step before saving" }
        checkUnchanged()
        exit(save = true)
    }
    suspend fun cancel() = action {
        check(entered) { "No owned calibration to cancel" }
        // Cancel is a new explicit exit, not a replay of an uncertain capture.
        readback()
        exit(save = false)
    }
    private suspend fun exit(save: Boolean) {
        val mode = checkNotNull(state.value.procedure).controllerMode
        val bans = if (save) restrictions else setOf(0, 2, 8)
        freshMode(mode, bans, allowUncertain = !save)
        update { allowedModes = setOf(mode, ControllerMode.IDLE); this }
        completed(CalibrationCommands.exit(save), mode, bans, allowUncertain = !save)
        freshMode(ControllerMode.IDLE, emptySet(), allowUncertain = !save)
        readback(expectedNozzle = 0)
        if (save) {
            val offsets = session.query(ReadOnlyCommands.rightNozzleOffsets(checkNotNull(head).key))
            readback(expectedNozzle = 0)
            freshMode(ControllerMode.IDLE, emptySet())
            update { check(session.connected && !gate.closed); copy(rightNozzleOffsets = offsets) }
        }
        update {
            if (save) check(!interrupted) { "Exit outcome unknown after interruption" }
            entered = false
            allowedModes = setOf(ControllerMode.IDLE)
            copy(phase = if (save) ZCalibrationPhase.ACCEPTED else ZCalibrationPhase.CANCELLED)
        }
        if (!save) bed?.let { module ->
            coolBedToZero(session, module.key, { cmd ->
                immediate(cmd, ControllerMode.IDLE, emptySet(), allowUncertain = true)
            })
        }
    }

    private suspend fun readback(requireHomed: Boolean = true, expectedNozzle: Int? = null) {
        try {
            val modules = session.query(ReadOnlyCommands.modules())
            check(modules.singleOrNull { it.status == 2 && it.deviceId in setOf(0, 13) } == head &&
                modules.singleOptionalOnlineBed() == bed) { "Module inventory changed" }
            val fdm = session.query(ReadOnlyCommands.fdmStatus(checkNotNull(head).key))
            check(fdm.status == 2 && validDualExtruders(fdm.extruders) &&
                (expectedNozzle == null || fdm.extruders.single { it.activeStatus == 1 }.index == expectedNozzle)) { "Invalid active-nozzle readback" }
            val coordinates = session.query(ReadOnlyCommands.coordinates())
            check(coordinates.hasMachineXyz() && (!requireHomed || coordinates.homed)) {
                "Valid machine XYZ coordinates and required homing must be confirmed"
            }
            update { check(session.connected && !gate.closed); copy(coordinates = coordinates, fdm = fdm) }
        } catch (failure: Exception) {
            update { copy(coordinates = null, fdm = null) }
            if (entered) unknown(failure.message)
            throw failure
        }
    }
    private suspend fun checkUnchanged() {
        val previous = checkNotNull(state.value.coordinates)
        val nozzle = checkNotNull(state.value.fdm).extruders.single { it.activeStatus == 1 }.index
        readback(requireHomed = previous.homed, expectedNozzle = nozzle)
        if (state.value.coordinates != previous) { unknown("Calibration coordinates changed outside this owner"); error("Calibration coordinates changed") }
    }
    private fun requireFrame(initial: CoordinateInfo, observed: CoordinateInfo) {
        check(observed.homed && observed.hasMachineXyz() && observed.sameMachineFrame(initial)) {
            "Calibration coordinate frame changed"
        }
    }
    private fun requireActive() = check(!interrupted && state.value.phase in setOf(ZCalibrationPhase.ACTIVE, ZCalibrationPhase.READY_TO_SAVE)) {
        "No confirmed active Z procedure"
    }
    private fun terminal() = state.value.phase in setOf(ZCalibrationPhase.ACCEPTED, ZCalibrationPhase.CANCELLED)
    private fun observeFaults(faults: FaultObservation) = update {
        if ((entered || gate.sent) && (faults.hasBlockedRestriction(restrictions) ||
            faults.faults.any { it.owner == head?.deviceId && it.code == 13 })) interrupted = true
        val uncertain = interrupted && !terminal()
        copy(faults = faults, phase = if (uncertain) ZCalibrationPhase.UNKNOWN else phase,
            coordinates = if (uncertain) null else coordinates, fdm = if (uncertain) null else fdm)
    }
    private fun unknown(message: String?) = update {
        interrupted = true
        if (terminal()) copy(error = message ?: error)
        else copy(phase = ZCalibrationPhase.UNKNOWN, coordinates = null, fdm = null, error = message ?: error)
    }
    private suspend fun freshMode(mode: ControllerMode, bans: Set<Int> = restrictions, allowUncertain: Boolean = false) =
        session.freshModeCheck(session) { guard(mode, bans, allowUncertain) }
    private fun guard(mode: ControllerMode, bans: Set<Int>, allowUncertain: Boolean = false) {
        check(!gate.closed && attached && session.connected && gate.operation != null) { "Z calibration unavailable" }
        if (!allowUncertain) check(!interrupted && session.faults.value?.faults?.none {
            it.owner == head?.deviceId && it.code == 13
        } != false) { "Z calibration interrupted by observed faults" }
        if (bans.isNotEmpty()) check(!session.faults.value.hasBlockedRestriction(bans)) {
            "Observed restrictions block Z calibration"
        }
        val report = session.controllerReports.value?.records?.singleOrNull()
        if (report?.mode != mode || report.motionQueued) {
            if (entered) unknown("Unexpected controller mode or queued motion")
            error("Controller must report $mode without queued motion")
        }
        // Null fault state remains unobserved; native command guards still apply.
    }
    private fun result(code: Int, immediate: Boolean) {
        update { copy(lastResult = code) }
        if (code == 17 && immediate) throw RejectedDispatch(code)
        check(code == 0) { "Controller reported Z calibration failure ($code)" }
    }
    private suspend fun immediate(command: ControllerCommand<Unit>, mode: ControllerMode, bans: Set<Int> = restrictions, allowUncertain: Boolean = false) {
        result(session.immediateCommand(command) {
            synchronized(session) { guard(mode, bans, allowUncertain); gate.sent = true }
        }, true)
    }
    private suspend fun <T> completed(command: ControllerCommand<T>, mode: ControllerMode, bans: Set<Int> = restrictions, allowUncertain: Boolean = false): T {
        var immediate: Int? = null
        val reply = session.completedCommand(command, guard = { guard(mode, bans, allowUncertain) }, beforeSend = { gate.sent = true },
            onImmediate = { immediate = it })
        if (immediate == 200 && command.commandSet == 1 && command.commandId == 0x34) {
            update { copy(lastResult = 200) }
            throw RejectedDispatch(200)
        }
        result(reply.result, immediate == 17)
        return checkNotNull(reply.value) { "Missing Z calibration completion" }
    }
    private fun position(c: CoordinateInfo, axis: MotionAxis) = c.fixedAxis(axis)
    private fun update(block: ZCalibrationState.() -> ZCalibrationState) = synchronized(session) { mutableState.value = state.value.block() }
    private suspend fun action(requireConnected: Boolean = true, block: suspend () -> Unit) = gate.run(
        checkStart = {
            if (!requireConnected) check(!attached && session.connected) { "Stage requires an open controller and cannot reattach" }
            else check(attached && session.connected) { "Z calibration disconnected" }
        },
        onStarted = { mutableState.value = state.value.copy(busy = true, error = null, lastResult = null) },
        onFailure = { failure ->
            if (failure is RejectedDispatch) {
                try {
                    checkUnchanged()
                    freshMode(if (entered) checkNotNull(state.value.procedure).controllerMode else ControllerMode.IDLE)
                    update { allowedModes = setOf(if (entered) checkNotNull(procedure).controllerMode else ControllerMode.IDLE); this }
                } catch (_: Exception) { unknown("Dispatch rejected; unchanged stage could not be confirmed") }
            } else if (synchronized(session) { gate.sent }) unknown(failure.message)
            update { copy(error = failure.message ?: "Z calibration failed") }
        },
        onFinally = { mutableState.value = state.value.copy(busy = false) },
        block = block,
    )
    /** End stage observation; an uncertain pending operation invalidates the controller. */
    suspend fun detach() = gate.close("Z calibration closed during operation", onFinally = {
        if (synchronized(session) { attached }) session.detach(events)
        update { attached = false; copy(connected = false, coordinates = null, fdm = null, faults = null) }
    })
}
