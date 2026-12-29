package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private val AUTO_IDLE_MODES = setOf(ControllerMode.IDLE)
private val AUTO_ACTIVE_MODES = setOf(ControllerMode.AUTO_BED_LEVELING)
private val AUTO_TRANSITION_MODES = setOf(ControllerMode.IDLE, ControllerMode.AUTO_BED_LEVELING)
private val AUTO_TERMINAL_PHASES = setOf(AutoBedCalibrationPhase.SAVED, AutoBedCalibrationPhase.CANCELLED)
private val AUTO_HOME_RESTRICTIONS = setOf(0, 2, 8, 14)
private val LEVELING_AND_HEATING_RESTRICTIONS = levelingRestrictions + heatingRestrictions + bedHeatingRestrictions

enum class AutoBedCalibrationPhase { READY, PREPARED, PROBING, ABORTING, PROBED, SAVED, CANCELLED, FAILED, UNKNOWN }

data class AutoBedCalibrationState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val phase: AutoBedCalibrationPhase = AutoBedCalibrationPhase.READY,
    val grid: Int? = null,
    val requestedBedTemperature: Int? = null,
    val reportedPoints: Set<Int> = emptySet(),
    val nozzleTemperatureReached: Boolean = false,
    val bedTemperatureReached: Boolean = false,
    val coordinates: CoordinateInfo? = null,
    val fdm: FdmStatus? = null,
    val bed: BedStatus? = null,
    val faults: FaultObservation? = null,
    val error: String? = null,
    val lastResult: Int? = null,
) {
    val coverage: Int get() = reportedPoints.size
    // Reports describe finished probes. The next spiral cell is an inferred active
    // point, not a measured position; repeated reports must not move it backwards.
    val activePoint: Int? get() {
        if (phase != AutoBedCalibrationPhase.PROBING) return null
        val route = BedCalibrationGrid.forSize(grid ?: return null)
        val completedOrdinal = reportedPoints.maxOfOrNull { route.location(it).spiralOrdinal } ?: 0
        return route.pointsInOrder.getOrNull(completedOrdinal)
    }
    private val heatingTargetsMatch: Boolean get() {
        val target = requestedBedTemperature ?: return false
        val left = fdm?.extruders?.singleOrNull { it.index == 0 } ?: return false
        val currentBed = bed ?: return false
        return target > 0 && left.targetTemperature == 150.0 && currentBed.workMode == 1 &&
            currentBed.zones.all { it.targetTemperature == target }
    }
    val temperaturesReady: Boolean get() = requestedBedTemperature == 0 ||
        heatingTargetsMatch && nozzleTemperatureReached && bedTemperatureReached

    // Stock latches the left nozzle and inner bed independently once each reaches
    // its target. Normal temperature cycling does not make the Start button flash.
    internal fun withTemperatures(fdm: FdmStatus? = this.fdm, bed: BedStatus? = this.bed): AutoBedCalibrationState {
        val next = copy(fdm = fdm, bed = bed)
        val matching = next.heatingTargetsMatch
        return next.copy(
            nozzleTemperatureReached = matching && (nozzleTemperatureReached ||
                fdm?.extruders?.singleOrNull { it.index == 0 }?.currentTemperature?.let { it >= 150.0 } == true),
            bedTemperatureReached = matching && (bedTemperatureReached ||
                bed?.zones?.singleOrNull { it.index == 0 }?.currentTemperature?.let { it >= requestedBedTemperature!! } == true),
        )
    }
}

/** Exclusive automatic calibration owner; native firmware owns probe geometry and limits.
 * Coverage and save results do not prove physical accuracy or
 * flash durability. A null fault observation is UNKNOWN inventory, never a trusted clean snapshot.
 */
class AutoBedCalibrationSession(
    private val scope: CoroutineScope,
    private val session: ControllerSession,
) {
    private val mutableState = MutableStateFlow(AutoBedCalibrationState())
    val state: StateFlow<AutoBedCalibrationState> = mutableState.asStateFlow()
    private val gate = SessionActionGate(session, session::abort)
    private var attached = false
    private var entered = false
    private var interrupted = false
    private var probeStoppedByFault = false
    private var probeDispatched = false
    private var abortDispatched = false
    private var watching = false
    private var probeSequence: Int? = null
    private var startAccepted = false
    private var head: ModuleInfo? = null
    private var bedModule: ModuleInfo? = null
    private var confirmedFdm: FdmStatus? = null
    private var reportObserver: Job? = null
    private var progress: AutoBedProbeProgress? = null
    private var sentRestrictions = emptySet<Int>()
    private var allowedModes = AUTO_IDLE_MODES
    private val events = ControllerSession.Events(
        onLost = { reason -> update {
            confirmedFdm = null
            if (entered || gate.sent) interrupted = true
            copy(connected = false, coordinates = null, fdm = null, bed = null, faults = null,
            nozzleTemperatureReached = false, bedTemperatureReached = false,
            phase = if ((entered || gate.sent) && phase !in AUTO_TERMINAL_PHASES) AutoBedCalibrationPhase.UNKNOWN else phase,
            error = error ?: "Connection lost: $reason") } },
        onFrame = { frame -> observeProgress(frame) },
        onFaults = { faults -> observeFaults(faults) },
        onControllerState = { report ->
            // Probing continues after the start ACK, with busy=false and queued motion.
            if ((entered || gate.sent) && !gate.closed && report.mode !in allowedModes) {
                interrupted = true
                invalidateReadbacks("Controller mode changed during automatic calibration")
            }
        })

    init {
        listOf(MotionCommands.home(HomeAxis.ALL), CalibrationCommands.exit(false), CalibrationCommands.abortAutoBed())
            .forEach { session.registerCompletion(checkNotNull(it.completion)) }
    }

    private fun startObservers() {
        reportObserver = scope.launch {
            launch {
                session.fdmReports.collect { packet ->
                    synchronized(session) {
                        if (packet != null && !gate.closed && session.connected && !state.value.busy) {
                            val report = packet.records.singleOrNull { it.key == head?.key }
                            val fdm = report?.let { confirmedFdm?.copy(extruders = it.extruders) }?.takeIf(::validFdm)
                            if (fdm == null && entered) invalidateReadbacks("Invalid nozzle telemetry during calibration")
                            else mutableState.value = state.value.withTemperatures(fdm = fdm)
                        }
                    }
                }
            }
            launch {
                session.bedReports.collect { packet ->
                    synchronized(session) {
                        if (packet != null && !gate.closed && session.connected && !state.value.busy) {
                            val bed = packet.records.singleOrNull { it.key == bedModule?.key }?.takeIf(::validBed)
                            if (bed == null && entered) invalidateReadbacks("Invalid bed telemetry during calibration")
                            else mutableState.value = state.value.withTemperatures(bed = bed)
                        }
                    }
                }
            }
        }
    }

    suspend fun attach() = action(requireConnected = false) {
        session.attachStage(events, isAttached = { attached }, onAttach = {
            synchronized(session) {
                attached = true
                check(!gate.closed && session.connected) { "Controller disconnected during stage attachment" }
                mutableState.value = state.value.copy(connected = true, faults = session.faults.value)
            }
        }, rollback = {
            reportObserver?.cancelAndJoin()
            attached = false; update { copy(connected = false) }
        }) {
            startObservers()
            val (h, b) = requireModel3FdmHardware(session, requireDualHead = true)
            head = h; bedModule = b
            session.subscribeControllerState()
            freshMode(ControllerMode.IDLE)
            session.requireNoRecovery()
            ensureMachineCoordinateSystem(session) { immediate(it, ControllerMode.IDLE) }
            readCoordinates(requireHomed = false)
            readModules()
            session.subscribeFdmTelemetry()
            if (bedModule != null) session.subscribeBedTelemetry()
            freshMode(ControllerMode.IDLE)
        }
    }

    suspend fun refresh() = action { readModules(); readCoordinates(requireHomed = entered) }

    suspend fun prepare(grid: Int, bedTemperature: Int) = action {
        check(state.value.phase == AutoBedCalibrationPhase.READY && !entered) { "Calibration has already been prepared" }
        BedCalibrationGrid.forSize(grid) // Validate the stock grid before any effects.
        require(bedTemperature in 0..80) { "Whole-bed target must be 0..80°C" }
        if (bedTemperature > 0) checkNotNull(bedModule) { "Heating requires an online bed" }
        val tool = checkNotNull(head)
        readModules()
        val coordinates = readCoordinates(requireHomed = false)
        freshMode(ControllerMode.IDLE, if (bedTemperature > 0) LEVELING_AND_HEATING_RESTRICTIONS else levelingRestrictions)
        session.requireNoRecovery()
        if (!coordinates.homed) {
            completed(MotionCommands.home(HomeAxis.ALL), ControllerMode.IDLE, AUTO_HOME_RESTRICTIONS)
            readCoordinates()
        }
        freshMode(ControllerMode.IDLE)
        update { allowedModes = AUTO_TRANSITION_MODES; this }
        immediate(CalibrationCommands.enter(CalibrationMode.AUTO_BED), ControllerMode.IDLE)
        update {
            entered = true
            progress = AutoBedProbeProgress(grid)
            copy(grid = grid, requestedBedTemperature = bedTemperature, phase = AutoBedCalibrationPhase.PREPARED)
        }
        freshMode(ControllerMode.AUTO_BED_LEVELING)
        update { allowedModes = AUTO_ACTIVE_MODES; this }
        if (bedTemperature > 0) {
            immediate(BedCommands.temperatureWithMode(checkNotNull(bedModule).key, bedTemperature, BedHeatMode.GLOBAL),
                ControllerMode.AUTO_BED_LEVELING, bedHeatingRestrictions)
            immediate(FdmCommands.temperature(tool.key, Extruder.LEFT, 150), ControllerMode.AUTO_BED_LEVELING, heatingRestrictions)
        }
        readModules()
    }

    suspend fun startProbing() = action {
        check(state.value.phase == AutoBedCalibrationPhase.PREPARED && !probeDispatched) { "No prepared calibration" }
        readCoordinates()
        readModules()
        requireThermalReadiness()
        freshMode(ControllerMode.AUTO_BED_LEVELING)
        try {
            immediate(CalibrationCommands.startBed(checkNotNull(state.value.grid)), ControllerMode.AUTO_BED_LEVELING,
                beforeEffect = { sequence ->
                    progress = AutoBedProbeProgress(checkNotNull(state.value.grid))
                    startAccepted = false
                    probeSequence = sequence
                    watching = true
                    probeDispatched = true
                    mutableState.value = state.value.copy(phase = AutoBedCalibrationPhase.PROBING,
                        reportedPoints = emptySet())
                })
            observe {
                check(!interrupted) { "Probe start outcome unknown after interruption" }
                startAccepted = true
                copy(phase = if (progress?.allPointsReported == true) AutoBedCalibrationPhase.PROBED else AutoBedCalibrationPhase.PROBING)
            }
        } catch (failure: RejectedDispatch) {
            update { watching = false; probeDispatched = false; progress = AutoBedProbeProgress(checkNotNull(grid));
                copy(phase = if (interrupted) AutoBedCalibrationPhase.UNKNOWN else AutoBedCalibrationPhase.PREPARED, reportedPoints = emptySet()) }
            throw failure
        }
    }

    suspend fun save() = action {
        check(state.value.phase == AutoBedCalibrationPhase.PROBED && progress?.allPointsReported == true && !interrupted) {
            "Every valid probe coordinate must be observed before saving"
        }
        exit(save = true)
    }

    suspend fun cancel() = action {
        check(entered) { "No owned calibration to cancel" }
        // Abort is a normal-thread request: queued motion and a fault must not prevent
        // requesting interruption. Exit still checks motion restrictions separately.
        if (probeDispatched && progress?.allPointsReported != true && !probeStoppedByFault) {
            check(!abortDispatched) { "Abort outcome unknown; close without replaying it" }
            session.nextControllerState()
            val abort = CalibrationCommands.abortAutoBed()
            var immediateResult: Int? = null
            val reply = session.completedCommand(abort,
                guard = { guard(ControllerMode.AUTO_BED_LEVELING, emptySet(), true, allowQueuedMotion = true) },
                beforeSend = { gate.sent = true; abortDispatched = true; sentRestrictions = emptySet() },
                onImmediate = {
                    immediateResult = it
                    if (it == 0) update { copy(phase = AutoBedCalibrationPhase.ABORTING) }
                })
            // Native ACK10 explicitly means probing is no longer active. Completion10
            // is a different, unsuccessful outcome and cannot authorize exit.
            if (immediateResult != 10) result(reply.result, immediate = immediateResult != 0)
            update { watching = false; probeDispatched = false; copy(phase = AutoBedCalibrationPhase.PREPARED) }
        }
        exit(save = false)
    }

    private suspend fun exit(save: Boolean) {
        readCoordinates()
        readModules()
        val restrictions = if (save) levelingRestrictions else movementRestrictions
        freshMode(ControllerMode.AUTO_BED_LEVELING, restrictions, allowUncertain = !save)
        update { allowedModes = AUTO_TRANSITION_MODES; this }
        completed(CalibrationCommands.exit(save), ControllerMode.AUTO_BED_LEVELING, restrictions, allowUncertain = !save)
        freshMode(ControllerMode.IDLE, emptySet(), allowUncertain = !save)
        readCoordinates()
        update {
            if (save) check(!interrupted) { "Save outcome unknown after interruption" }
            entered = false; watching = false; allowedModes = AUTO_IDLE_MODES
            copy(phase = if (save) AutoBedCalibrationPhase.SAVED else AutoBedCalibrationPhase.CANCELLED)
        }
        bedModule?.let {
            coolBedToZero(session, it.key, { cmd ->
                immediate(cmd, ControllerMode.IDLE, emptySet(), allowUncertain = true)
            })
            val readback = session.query(ReadOnlyCommands.bedStatus(it.key))
            observe { copy(bed = readback) }
        }
    }

    private suspend fun readCoordinates(requireHomed: Boolean = true): CoordinateInfo = try {
        val coordinates = session.query(ReadOnlyCommands.coordinates())
        check(coordinates.hasMachineXyz() && (!requireHomed || coordinates.homed)) {
            "Valid machine XYZ coordinates and required homing must be confirmed"
        }
        val previous = state.value.coordinates
        check(!entered || previous == null || coordinates.sameMachineFrame(previous)) {
            "Calibration coordinate frame changed"
        }
        observe { copy(coordinates = coordinates) }
        coordinates
    } catch (failure: Exception) {
        invalidateReadbacks(); throw failure
    }

    private suspend fun readModules(): Unit = try {
        val modules = session.query(ReadOnlyCommands.modules())
        val tool = checkNotNull(head)
        check(modules.singleOrNull { it.status == 2 && (it.deviceId == 0 || it.deviceId == 13) } == tool) { "FDM toolhead changed or unavailable" }
        check(modules.singleOptionalOnlineBed() == bedModule) { "Bed changed or unavailable" }
        val fdm = session.query(ReadOnlyCommands.fdmStatus(tool.key))
        check(validFdm(fdm)) { "Invalid FDM readback" }
        val bed = bedModule?.let { session.query(ReadOnlyCommands.bedStatus(it.key)).also(::validateBed) }
        observe { confirmedFdm = fdm; withTemperatures(fdm, bed) }
        Unit
    } catch (failure: Exception) {
        invalidateReadbacks(); throw failure
    }

    private fun invalidateReadbacks(message: String? = null) = update {
        confirmedFdm = null
        if (entered || gate.sent) interrupted = true
        copy(coordinates = null, fdm = null, bed = null, nozzleTemperatureReached = false, bedTemperatureReached = false, error = message ?: error,
            phase = if (interrupted && phase !in AUTO_TERMINAL_PHASES)
                AutoBedCalibrationPhase.UNKNOWN else phase)
    }

    private fun validFdm(fdm: FdmStatus) = fdm.key == head?.key && fdm.status == 2 &&
        validDualExtruders(fdm.extruders)

    private fun validBed(bed: BedStatus) = validDualBed(bed, bedModule?.key)

    private fun validateBed(bed: BedStatus) = check(validBed(bed)) { "Invalid bed readback" }

    private fun requireThermalReadiness() = check(state.value.temperaturesReady) {
        "Calibration temperatures are not ready or targets have changed"
    }

    private fun observeProgress(frame: SacpFrame) = synchronized(session) {
        if (frame.attribute != 1 || frame.commandSet != 0xa0 || frame.commandId != 0xa1 ||
            gate.closed || !session.connected || !watching || interrupted || frame.sequence != probeSequence) return@synchronized
        try {
            val report = CalibrationCommands.decodeBedProbeProgress(frame.payload)
            val coverage = checkNotNull(progress)
            coverage.observe(report)
            mutableState.value = state.value.copy(reportedPoints = coverage.reportedPointIds, phase = when {
                    state.value.phase == AutoBedCalibrationPhase.ABORTING -> AutoBedCalibrationPhase.ABORTING
                    startAccepted && coverage.allPointsReported -> AutoBedCalibrationPhase.PROBED
                    else -> AutoBedCalibrationPhase.PROBING
                })
        } catch (failure: Exception) {
            interrupted = true
            mutableState.value = state.value.copy(phase = AutoBedCalibrationPhase.UNKNOWN, error = failure.message)
        }
    }

    private fun observeFaults(faults: FaultObservation) = synchronized(session) {
        if (gate.closed || !session.connected) return@synchronized
        val failed = (entered || gate.sent) && faults.faults.any { it.owner == head?.deviceId && it.code == 13 }
        if (failed) { interrupted = true; probeStoppedByFault = true }
        if ((entered || gate.sent) && faults.restrictions.any { isRestrictionBlocked(it, levelingRestrictions) || it in sentRestrictions }) interrupted = true
        mutableState.value = state.value.copy(faults = faults,
            phase = if (entered && interrupted) if (probeStoppedByFault) AutoBedCalibrationPhase.FAILED else AutoBedCalibrationPhase.UNKNOWN else state.value.phase)
    }

    private suspend fun freshMode(mode: ControllerMode, restrictions: Set<Int> = levelingRestrictions, allowUncertain: Boolean = false) =
        session.freshModeCheck(session) { guard(mode, restrictions, allowUncertain) }
    private fun guard(mode: ControllerMode, restrictions: Set<Int>, allowUncertain: Boolean, allowQueuedMotion: Boolean = false) {
        check(!gate.closed && attached && session.connected && gate.operation != null) { "Calibration is not connected and reserved" }
        if (!allowUncertain) {
            check(!interrupted) { "Calibration outcome unknown after interruption" }
            check(session.faults.value?.faults?.none { it.owner == head?.deviceId && it.code == 13 } != false) { "Observed probe failure blocks calibration" }
        }
        if (restrictions.isNotEmpty()) check(!session.faults.value.hasBlockedRestriction(restrictions)) {
            "Controller restrictions block calibration"
        }
        val report = session.controllerReports.value?.records?.singleOrNull()
        if (report?.mode != mode) {
            if (entered) mutableState.value = state.value.copy(phase = AutoBedCalibrationPhase.UNKNOWN)
            error("Controller must report ${mode.name}")
        }
        check(allowQueuedMotion || !report.motionQueued) { "Wait for controller motion to finish" }
    }
    private fun result(value: Int, immediate: Boolean) {
        update { copy(lastResult = value) }
        if (value == 17 && immediate) throw RejectedDispatch()
        check(value == 0) { "Controller reported calibration failure ($value)" }
    }
    private suspend fun immediate(command: ControllerCommand<Unit>, mode: ControllerMode,
        restrictions: Set<Int> = levelingRestrictions, allowUncertain: Boolean = false, beforeEffect: (Int) -> Unit = {}) {
        result(session.immediateCommand(command) { sequence ->
            synchronized(session) { guard(mode, restrictions, allowUncertain); gate.sent = true; sentRestrictions = restrictions; beforeEffect(sequence) }
        }, immediate = true)
    }
    private suspend fun <T> completed(command: ControllerCommand<T>, mode: ControllerMode,
        restrictions: Set<Int>, allowUncertain: Boolean = false): T {
        var immediateResult: Int? = null
        val reply = session.completedCommand(command,
            guard = { guard(mode, restrictions, allowUncertain) },
            beforeSend = { gate.sent = true; sentRestrictions = restrictions }, onImmediate = { immediateResult = it })
        result(reply.result, immediate = immediateResult == 17)
        return checkNotNull(reply.value) { "Missing command completion" }
    }
    private fun observe(block: AutoBedCalibrationState.() -> AutoBedCalibrationState) = synchronized(session) {
        check(!gate.closed && session.connected) { "Calibration disconnected before readback" }
        mutableState.value = state.value.block()
    }
    private fun update(block: AutoBedCalibrationState.() -> AutoBedCalibrationState) = synchronized(session) {
        mutableState.value = state.value.block()
    }
    private suspend fun action(requireConnected: Boolean = true, block: suspend () -> Unit) = gate.run(
        checkStart = {
            if (!requireConnected) check(!attached && session.connected) { "Stage requires an open controller and cannot reattach" }
            else check(attached && session.connected) { "Calibration disconnected" }
        },
        onStarted = { sentRestrictions = emptySet(); mutableState.value = state.value.copy(busy = true, error = null, lastResult = null) },
        onFailure = { failure ->
            update {
                if (failure is RejectedDispatch) allowedModes = if (entered) AUTO_ACTIVE_MODES else AUTO_IDLE_MODES
                val uncertain = gate.sent && failure !is RejectedDispatch && phase !in AUTO_TERMINAL_PHASES
                if (uncertain) interrupted = true
                copy(error = failure.message ?: "Calibration failed",
                    phase = if (uncertain) { if (probeStoppedByFault) AutoBedCalibrationPhase.FAILED else AutoBedCalibrationPhase.UNKNOWN } else phase)
            }
        },
        onFinally = { sentRestrictions = emptySet(); mutableState.value = state.value.copy(busy = false) },
        block = block,
    )

    /** End stage observation; an uncertain pending operation invalidates the controller. */
    suspend fun detach() = gate.close("Automatic calibration closed during operation", onFinally = {
        reportObserver?.cancelAndJoin()
        if (synchronized(session) { attached }) session.detach(events)
        update {
            attached = false
            copy(connected = false, coordinates = null, fdm = null, bed = null, faults = null,
                nozzleTemperatureReached = false, bedTemperatureReached = false)
        }
    })
}
