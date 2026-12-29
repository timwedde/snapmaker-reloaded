package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.abs

enum class FdmSetupLoadingPhase { READY, LEFT, RIGHT, COMPLETE, UNKNOWN }

data class FdmSetupLoadingState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val phase: FdmSetupLoadingPhase = FdmSetupLoadingPhase.READY,
    val coordinates: CoordinateInfo? = null,
    val fdm: FdmStatus? = null,
    val bed: BedStatus? = null,
    val faults: FaultObservation? = null,
    val leftLoads: Int = 0,
    val rightLoads: Int = 0,
    val lastResult: Int? = null,
    val error: String? = null,
) {
    val selected: Extruder? get() = when (phase) {
        FdmSetupLoadingPhase.LEFT -> Extruder.LEFT
        FdmSetupLoadingPhase.RIGHT -> Extruder.RIGHT
        else -> null
    }
    val heatingReady: Boolean get() = fdm?.extruders?.singleOrNull { it.index == 0 }
        ?.currentTemperature?.let { it >= 200.0 } == true
    val canLoad: Boolean get() {
        val nozzle = selected ?: return false
        val active = fdm?.extruders?.singleOrNull { it.activeStatus == 1 } ?: return false
        return connected && !busy && active.index == nozzle.wireValue && active.filamentStatus == 0 &&
            active.currentTemperature.isFinite() && active.currentTemperature > 200.0 &&
            active.targetTemperature == if (nozzle == Extruder.LEFT) 205.0 else 220.0
    }
    val canConfirmLoaded: Boolean get() = connected && !busy && when (selected) {
        Extruder.LEFT -> leftLoads > 0
        Extruder.RIGHT -> rightLoads > 0
        null -> false
    }
}

/** Stock first-use loading recipe, with explicit operator extrusion and confirmation.
 * Native homing, soft limits and nozzle switching own geometry.
 * Completion reports never prove physical extrusion or mechanical nozzle switching.
 * Detach is observation/connection invalidation only; the source exposes no loading cancel command.
 */
class FdmSetupLoadingSession(
    private val scope: CoroutineScope,
    private val session: ControllerSession,
) {
    private val mutableState = MutableStateFlow(FdmSetupLoadingState())
    val state: StateFlow<FdmSetupLoadingState> = mutableState.asStateFlow()
    private val gate = SessionActionGate(session, session::abort)
    private var observers: Job? = null
    private var attached = false
    private var affected = false
    private var head: ModuleInfo? = null
    private var bedModule: ModuleInfo? = null
    private var confirmedFdm: FdmStatus? = null
    private var nozzleIdentity: List<Pair<Int, Double>>? = null
    private var positioningFrame: CoordinateInfo? = null
    private var reachedPosition: Map<Int, Double>? = null
    private val restrictions = setOf(0, 1, 2, 4, 5, 8, 10, 11)
    private val position = listOf(AxisPosition(MotionAxis.X, FixedPoint.wholeUnits(375)),
        AxisPosition(MotionAxis.Y, FixedPoint.wholeUnits(15)), AxisPosition(MotionAxis.Z, FixedPoint.wholeUnits(25)))
    private val events = ControllerSession.Events(
        onLost = { reason -> update {
            copy(connected = false, coordinates = null, fdm = null, bed = null, faults = null,
                phase = if (affected) FdmSetupLoadingPhase.UNKNOWN else phase,
                error = error ?: "Connection lost: $reason")
        } },
        onFaults = { faults -> synchronized(session) {
            if (affected && (faults.restrictions.any(::blocked) || faults.faults.any { it.owner == head?.deviceId || it.owner == bedModule?.deviceId }))
                unknown("Observed faults interrupted setup loading")
            mutableState.value = state.value.copy(faults = faults)
        } },
        onControllerState = { report -> synchronized(session) {
            if (affected && (report.mode != ControllerMode.IDLE || gate.operation == null && report.motionQueued))
                unknown("Controller mode or queued motion changed during setup loading")
        } },
    )

    init {
        listOf(MotionCommands.home(HomeAxis.ALL), MotionCommands.move(position, 6000),
            FdmCommands.selectExtruder(0, Extruder.LEFT), loadingCommand(0))
            .forEach { session.registerCompletion(checkNotNull(it.completion)) }
    }

    suspend fun attach() = action(attaching = true) {
        session.attachStage(events, isAttached = { attached }, onAttach = {
            synchronized(session) {
                attached = true
                check(!gate.closed && session.connected) { "Controller disconnected during loading attachment" }
                mutableState.value = state.value.copy(connected = true, faults = session.faults.value)
            }
        }, rollback = {
            observers?.cancelAndJoin()
            attached = false; update { copy(connected = false) }
        }) {
            observers = scope.launch {
                launch { session.fdmReports.collect { packet -> synchronized(session) {
                    if (!gate.closed && attached && session.connected && gate.operation == null && packet != null) {
                        val report = packet.records.singleOrNull { it.key == head?.key }
                        val fdm = report?.let { confirmedFdm?.copy(extruders = it.extruders) }
                        if (fdm == null || !validFdm(fdm) || !expectedNozzleAndTargets(fdm)) {
                            if (affected) unknown("Nozzle telemetry changed during setup loading")
                            else mutableState.value = state.value.copy(fdm = null)
                        } else mutableState.value = state.value.copy(fdm = fdm)
                    }
                } } }
                launch { session.bedReports.collect { packet -> synchronized(session) {
                    if (!gate.closed && attached && session.connected && gate.operation == null && packet != null) {
                        val bed = packet.records.singleOrNull { it.key == bedModule?.key }
                        if (bed == null || !validBed(bed) || state.value.phase != FdmSetupLoadingPhase.READY && !expectedBed(bed)) {
                            if (affected) unknown("Bed telemetry changed during setup loading")
                            else mutableState.value = state.value.copy(bed = null)
                        } else mutableState.value = state.value.copy(bed = bed)
                    }
                } } }
            }
            val (h, b) = requireModel3FdmHardware(session, requireDualHead = true, requireBed = true)
            head = h; bedModule = checkNotNull(b)
            session.subscribeControllerState()
            freshIdle()
            session.requireNoRecovery()
            ensureMachineCoordinateSystem(session) { immediate(it) }
            session.subscribeFdmTelemetry()
            session.subscribeBedTelemetry()
            readback(requireHomed = false)
            freshIdle()
        }
    }

    suspend fun prepare() = action {
        check(state.value.phase == FdmSetupLoadingPhase.READY) { "Loading has already been prepared" }
        readback(requireHomed = false)
        freshIdle()
        session.requireNoRecovery()
        completed(MotionCommands.home(HomeAxis.ALL), before = {
            check(session.faults.value?.restrictions?.contains(14) != true) { "Observed homing restriction blocks setup" }
        })
        readback()
        synchronized(session) { positioningFrame = checkNotNull(state.value.coordinates) }
        select(Extruder.LEFT)
        freshIdle()
        val moved = completed(MotionCommands.move(position, 6000))
        requireCoordinates(moved)
        readback()
        val observed = checkNotNull(state.value.coordinates)
        check(xyz(moved) == xyz(observed)) { "Fresh setup XYZ readback differs from native movement completion" }
        synchronized(session) { reachedPosition = xyz(observed) }
        immediate(BedCommands.temperatureWithMode(checkNotNull(bedModule).key, 65, BedHeatMode.GLOBAL))
        immediate(FdmCommands.temperature(checkNotNull(head).key, Extruder.LEFT, 205))
        immediate(FdmCommands.temperature(checkNotNull(head).key, Extruder.RIGHT, 220))
        readback()
        check(expectedBed(checkNotNull(state.value.bed))) { "Setup bed target readback mismatch" }
        check(nozzleAndTargets(checkNotNull(state.value.fdm), 0, listOf(205.0, 220.0))) { "Setup nozzle target readback mismatch" }
        requirePosition(checkNotNull(state.value.coordinates))
        freshIdle()
        update { guard(); copy(phase = FdmSetupLoadingPhase.LEFT) }
    }

    suspend fun refresh() = action { readback(requireHomed = state.value.phase != FdmSetupLoadingPhase.READY); validatePrepared() }

    /** Always operator initiated; sensor/temperature changes never issue an extrusion. */
    suspend fun load() = action {
        val selected = checkNotNull(state.value.selected) { "No selected loading nozzle" }
        readback(); validatePrepared()
        freshFilamentReport()
        freshIdle()
        completed(loadingCommand(checkNotNull(head).key), before = { requireLoadReady(selected) })
        readback(); validatePrepared(); freshIdle()
        update { guard(); if (selected == Extruder.LEFT) copy(leftLoads = leftLoads + 1) else copy(rightLoads = rightLoads + 1) }
    }

    suspend fun confirmLoaded() = action {
        val selected = checkNotNull(state.value.selected) { "No nozzle awaiting confirmation" }
        check(if (selected == Extruder.LEFT) state.value.leftLoads > 0 else state.value.rightLoads > 0) {
            "Complete an operator load before confirming filament"
        }
        readback(); validatePrepared(); freshIdle()
        immediate(FdmCommands.temperature(checkNotNull(head).key, selected, 150))
        if (selected == Extruder.LEFT) select(Extruder.RIGHT)
        readback()
        val targets = if (selected == Extruder.LEFT) listOf(150.0, 220.0) else listOf(150.0, 150.0)
        check(nozzleAndTargets(checkNotNull(state.value.fdm), 1, targets)) { "Confirmation nozzle readback mismatch" }
        check(expectedBed(checkNotNull(state.value.bed))) { "Setup bed targets changed" }
        requirePosition(checkNotNull(state.value.coordinates))
        freshIdle()
        update { guard(); copy(phase = if (selected == Extruder.LEFT) FdmSetupLoadingPhase.RIGHT else FdmSetupLoadingPhase.COMPLETE) }
    }

    private suspend fun select(extruder: Extruder) {
        val fdm = checkNotNull(state.value.fdm)
        val switched = fdm.extruders.single { it.activeStatus == 1 }.index != extruder.wireValue
        if (switched) {
            val coordinates = checkNotNull(state.value.coordinates)
            check(coordinates.homed) { "Home before selecting a nozzle" }
            freshIdle()
            completed(FdmCommands.selectExtruder(checkNotNull(head).key, extruder))
        }
        readback()
        check(state.value.fdm!!.extruders.single { it.activeStatus == 1 }.index == extruder.wireValue) { "Nozzle selection readback mismatch" }
        if (switched && reachedPosition != null) synchronized(session) {
            guard()
            reachedPosition = xyz(checkNotNull(state.value.coordinates))
        }
    }

    private suspend fun readback(requireHomed: Boolean = true) {
        try {
            check(session.query(ReadOnlyCommands.productInfo()).model == 3) { "Machine model changed" }
            val modules = session.query(ReadOnlyCommands.modules())
            check(modules.filter { it.status == 2 && it.deviceId in setOf(0, 13) }.singleOrNull() == head &&
                modules.filter { it.status == 2 && it.deviceId == 515 }.singleOrNull() == bedModule) { "Setup module inventory changed" }
            val fdm = session.query(ReadOnlyCommands.fdmStatus(checkNotNull(head).key))
            check(validFdm(fdm)) { "Invalid setup nozzle readback" }
            val identity = fdm.extruders.sortedBy { it.index }.map { it.nozzleType to it.nozzleDiameter }
            check(nozzleIdentity == null || identity == nozzleIdentity) { "Setup nozzle identity changed" }
            val bed = session.query(ReadOnlyCommands.bedStatus(checkNotNull(bedModule).key))
            check(validBed(bed)) { "Invalid setup bed readback" }
            val coordinates = session.query(ReadOnlyCommands.coordinates())
            requireCoordinates(coordinates, requireHomed)
            synchronized(session) {
                check(attached && !gate.closed && session.connected && state.value.phase != FdmSetupLoadingPhase.UNKNOWN) { "Setup loading interrupted" }
                nozzleIdentity = identity
                confirmedFdm = fdm
                mutableState.value = state.value.copy(fdm = fdm, bed = bed, coordinates = coordinates)
            }
        } catch (failure: Exception) {
            if (affected) unknown(failure.message ?: "Loading readback failed")
            else update { copy(fdm = null, bed = null, coordinates = null) }
            throw failure
        }
    }

    private suspend fun freshFilamentReport() {
        session.readFilamentDetection(checkNotNull(head).key)
        synchronized(session) {
            val report = session.fdmReports.value?.records?.singleOrNull { it.key == head?.key }
            val fdm = checkNotNull(report?.let { confirmedFdm?.copy(extruders = it.extruders) }) { "No fresh filament report" }
            if (!validFdm(fdm) || !expectedNozzleAndTargets(fdm)) {
                unknown("Filament report identity or targets changed")
                error("Filament report identity or targets changed")
            }
            mutableState.value = state.value.copy(fdm = fdm)
        }
    }

    private fun requireLoadReady(selected: Extruder) {
        val report = session.fdmReports.value?.records?.singleOrNull { it.key == head?.key }
        val fdm = checkNotNull(report?.let { confirmedFdm?.copy(extruders = it.extruders) }) { "Filament telemetry unavailable" }
        if (!validFdm(fdm) || !expectedNozzleAndTargets(fdm)) {
            unknown("Loading nozzle or target changed")
            error("Loading nozzle or target changed")
        }
        val nozzle = fdm.extruders.single { it.activeStatus == 1 }
        check(nozzle.index == selected.wireValue && nozzle.filamentStatus == 0 && nozzle.currentTemperature > 200.0) {
            "Selected nozzle requires current temperature above200°C and filament present"
        }
    }

    private fun validFdm(fdm: FdmStatus): Boolean {
        if (fdm.key != head?.key || fdm.status != 2 || !validDualExtruders(fdm.extruders, checkFilamentAndActiveRange = true)) return false
        val identity = fdm.extruders.sortedBy { it.index }.map { it.nozzleType to it.nozzleDiameter }
        return nozzleIdentity == null || identity == nozzleIdentity
    }
    private fun validBed(bed: BedStatus) = validDualBed(bed, bedModule?.key)
    private fun expectedBed(bed: BedStatus) = bed.workMode == 1 && bed.zones.all { it.targetTemperature == 65 }
    private fun nozzleAndTargets(fdm: FdmStatus, selected: Int, targets: List<Double>) =
        fdm.extruders.single { it.activeStatus == 1 }.index == selected && fdm.extruders.sortedBy { it.index }.map { it.targetTemperature } == targets
    private fun expectedNozzleAndTargets(fdm: FdmStatus) = when (state.value.phase) {
        FdmSetupLoadingPhase.LEFT -> nozzleAndTargets(fdm, 0, listOf(205.0, 220.0))
        FdmSetupLoadingPhase.RIGHT -> nozzleAndTargets(fdm, 1, listOf(150.0, 220.0))
        FdmSetupLoadingPhase.COMPLETE -> nozzleAndTargets(fdm, 1, listOf(150.0, 150.0))
        FdmSetupLoadingPhase.READY -> true
        FdmSetupLoadingPhase.UNKNOWN -> false
    }
    private fun xyz(coordinates: CoordinateInfo) = coordinates.coordinates.filter { it.axis in 0..2 }.associate { it.axis to it.value }
    private fun requireCoordinates(coordinates: CoordinateInfo, requireHomed: Boolean = true) {
        check(coordinates.hasMachineXyz() && (!requireHomed || coordinates.homed)) { "Valid machine XYZ coordinates and required homing must be confirmed" }
        positioningFrame?.let { frame ->
            check(coordinates.sameMachineFrame(frame)) {
                "Setup loading coordinate frame changed"
            }
        }
    }
    private fun requirePosition(coordinates: CoordinateInfo) = check(checkNotNull(reachedPosition).all { (axis, value) ->
        abs((axisValueOrNull(coordinates.coordinates, axis) ?: return@all false) - value) <= 0.001
    }) { "Setup reached position changed" }
    private fun validatePrepared() {
        check(state.value.phase != FdmSetupLoadingPhase.UNKNOWN) { "Loading outcome unknown" }
        if (state.value.phase != FdmSetupLoadingPhase.READY) {
            try {
                check(expectedNozzleAndTargets(checkNotNull(state.value.fdm)) && expectedBed(checkNotNull(state.value.bed))) { "Setup targets or active nozzle changed" }
                requirePosition(checkNotNull(state.value.coordinates))
            } catch (failure: Exception) {
                unknown(failure.message ?: "Setup loading changed")
                throw failure
            }
        }
    }
    private fun blocked(code: Int) = isRestrictionBlocked(code, restrictions)
    private suspend fun freshIdle() = session.freshModeCheck(session) { guard() }
    private fun guard() {
        check(attached && !gate.closed && session.connected && gate.operation != null && state.value.phase != FdmSetupLoadingPhase.UNKNOWN) { "Setup loading unavailable" }
        check(!session.faults.value.hasBlockedRestriction(restrictions) && session.faults.value?.faults?.none {
            it.owner == head?.deviceId || it.owner == bedModule?.deviceId
        } != false) { "Observed faults or restrictions block setup loading" }
        requireFreshIdleReport(session)
    }
    private fun markSent() { gate.sent = true; affected = true }
    private fun result(code: Int) { update { copy(lastResult = code) }; check(code == 0) { "Controller reported setup loading failure ($code)" } }
    private suspend fun immediate(command: ControllerCommand<Unit>) {
        freshIdle()
        result(session.immediateCommand(command) {
            synchronized(session) { guard(); markSent() }
        })
    }
    private suspend fun <T> completed(command: ControllerCommand<T>, before: () -> Unit = {}): T {
        val reply = session.completedCommand(command, guard = { guard(); before() }, beforeSend = ::markSent)
        result(reply.result)
        return checkNotNull(reply.value) { "Missing setup loading completion" }
    }
    private fun loadingCommand(key: Int) = FdmCommands.extrude(key, ExtrusionOrder.EXTRUDE_THEN_RETRACT,
        ExtrusionStep(160, 240), ExtrusionStep(16, 1500))
    private fun unknown(reason: String) = update { copy(phase = FdmSetupLoadingPhase.UNKNOWN, fdm = null, bed = null, coordinates = null, error = reason) }
    private fun update(block: FdmSetupLoadingState.() -> FdmSetupLoadingState) = synchronized(session) { mutableState.value = state.value.block() }
    private suspend fun action(attaching: Boolean = false, block: suspend () -> Unit) = gate.run(
        checkStart = {
            check(session.connected) { "Loading closed, disconnected or another action pending" }
            check(if (attaching) !attached else attached) { "Loading stage attachment mismatch" }
        },
        onStarted = { mutableState.value = state.value.copy(busy = true, error = null, lastResult = null) },
        onFailure = { failure ->
            update {
                if (gate.sent) copy(phase = FdmSetupLoadingPhase.UNKNOWN, fdm = null, bed = null, coordinates = null,
                    error = failure.message ?: "Loading failed")
                else copy(error = failure.message ?: "Loading failed")
            }
        },
        onFinally = { mutableState.value = state.value.copy(busy = false) },
        block = block,
    )

    suspend fun detach() = gate.close("Setup loading detached during operation", onFinally = {
        observers?.cancelAndJoin()
        if (synchronized(session) { attached }) session.detach(events)
        update { attached = false; copy(connected = false, fdm = null, bed = null, coordinates = null, faults = null) }
    })
}
