package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class XyHeatingTargets(val left: Int, val right: Int, val bed: Int) {
    init { require(left in 1..300 && right in 1..300 && bed in 0..80) }
    companion object {
        val PLA = XyHeatingTargets(210, 210, 60)
        val PETG = XyHeatingTargets(230, 230, 80)
        val ABS = XyHeatingTargets(235, 235, 80)
    }
}
enum class XyCalibrationPhase { READY, HEATING, PRINTING, ADJUSTING, APPLIED, EXITED, VERIFYING, CHECK_RESULT, FINISHED, CANCELLED, UNKNOWN }
data class XyCalibrationState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val phase: XyCalibrationPhase = XyCalibrationPhase.READY,
    val fdm: FdmStatus? = null,
    val bed: BedStatus? = null,
    val targets: XyHeatingTargets? = null,
    val job: JobState = JobState(),
    val offsets: XyOffsetState? = null,
    val faults: FaultObservation? = null,
    val filamentRefill: FilamentRefillGuidance? = null,
    val error: String? = null,
) {
    val temperaturesReady: Boolean get() {
        val target = targets ?: return false
        val nozzles = fdm?.extruders?.sortedBy { it.index } ?: return false
        val center = bed?.zones?.singleOrNull { it.index == 0 } ?: return false
        return nozzles.size == 2 && nozzles.map { it.targetTemperature } == listOf(target.left.toDouble(), target.right.toDouble()) &&
            nozzles[0].currentTemperature >= maxOf(170, target.left - 3) && nozzles[1].currentTemperature >= maxOf(170, target.right - 3) &&
            center.targetTemperature == target.bed && center.currentTemperature >= target.bed - 3 &&
            bed.zones.singleOrNull { it.index == 1 }?.targetTemperature == (if (bed.workMode == 1) target.bed else 0)
    }
}

/** Shared controller coordinator. Callers supply generated artifacts; no arbitrary G-code is made safe
 * by this workflow. One controller/reader spans calibration, job serving, offsets and optional check.
 * Completion means controller acceptance; only the operator can assess the printed alignment.
 */
class XyCalibrationSession(
    private val scope: CoroutineScope,
    private val controller: ControllerSession,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    beforeJobAction: suspend (JobAction, dev.snapmaker.reloaded.jobs.JobIdentity) -> Unit = { _, _ -> },
) {
    private val mutableState = MutableStateFlow(XyCalibrationState())
    val state = mutableState.asStateFlow()
    private var operation: Job? = null
    private var closed = false
    private var attached = false
    private var sent = false
    private var interrupted = false
    private var entered = false
    private var head: ModuleInfo? = null
    private var bedModule: ModuleInfo? = null
    private var nozzleIdentity: List<Pair<Int, Double>>? = null
    private var adjustment: XyOffsetAdjustment? = null
    private var allowedModes = setOf(ControllerMode.IDLE)
    private val restrictions = setOf(0, 1, 2, 5, 8)
    private val events = ControllerSession.Events(
        onLost = { reason ->
            job.lost(reason)
            if (!closed) unknown(reason)
            update { copy(connected = false, fdm = null, bed = null, faults = null) }
        }, onFrame = { job.dispatch(it) },
        onFaults = { observed ->
            update { copy(faults = observed) }
            if ((sent || state.value.phase != XyCalibrationPhase.READY) && observed.restrictions.any { blocked(it, restrictions) })
                unknown("Observed restrictions interrupted XY calibration")
        }, onControllerState = { report ->
            if (!closed && (report.mode !in allowedModes || report.motionQueued && !state.value.busy && !printingPhase()))
                unknown("Unexpected controller mode or queued motion during XY calibration")
        })
    private val job = JobSession(controller, ioDispatcher, beforeAction = beforeJobAction, guardAction = ::guardJob,
        guardAdjustment = ::guardJobAdjustment, onAdjustmentSent = { sent = true })
    private var observers: Job? = null

    init {
        listOf(MotionCommands.home(HomeAxis.ALL), CalibrationCommands.exit(false)).forEach {
            controller.registerCompletion(checkNotNull(it.completion))
        }
    }

    private fun startObservers() {
        observers = scope.launch {
            launch { state.collect { current ->
                val guide = current.filamentRefill
                if (!current.busy && guide?.step == FilamentRefillStep.READY && guide.canLoad) {
                    try { loadFilament(Extruder.entries[guide.nozzle.index]) }
                    catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        // Failed admission or execution requires an explicit new preparation.
                        update { if (busy) this else copy(filamentRefill = null) }
                    }
                }
            } }
            launch { job.state.collect { value ->
                update { copy(job = value, filamentRefill = filamentRefill.takeIf { value.phase == JobPhase.PAUSED }) }
                if (value.phase == JobPhase.UNKNOWN && !closed) unknown(value.error ?: "Print outcome unknown")
            } }
            launch { controller.fdmReports.collect { packet -> update {
                if (packet == null || busy || closed || !connected || interrupted && !terminal()) this
                else {
                    val current = packet.records.singleOrNull { it.key == head?.key }?.let { report ->
                        fdm?.copy(extruders = report.extruders)?.takeIf { validFdm(it) }
                    }
                    copy(fdm = current, filamentRefill = advanceRefill(current))
                }
            } } }
            launch { controller.bedReports.collect { packet -> update {
                if (packet == null || busy || closed || !connected || interrupted && !terminal()) this
                else copy(bed = packet.records.singleOrNull { it.key == bedModule?.key }?.takeIf { validBed(it) })
            } } }
        }
    }

    suspend fun attach() = action(requireConnected = false) {
        check(controller.connected) { "Connect the controller before attaching XY calibration" }
        controller.attach(events)
        update {
            attached = true
            check(controller.connected && !closed)
            this@XyCalibrationSession.job.connected()
            copy(connected = true, faults = controller.faults.value)
        }
        startObservers()
        check(controller.query(ReadOnlyCommands.productInfo()).model == 3) { "XY calibration requires Artisan model3" }
        val modules = controller.query(ReadOnlyCommands.modules())
        head = modules.filter { it.status == 2 && it.deviceId in setOf(0, 13) }.singleOrNull()
        check(head?.deviceId == 13) { "XY calibration requires one online dual head" }
        bedModule = checkNotNull(modules.filter { it.status == 2 && it.deviceId == 515 }.singleOrNull()) { "XY calibration requires one heated bed" }
        controller.subscribeControllerState()
        controller.subscribeFdmTelemetry()
        controller.subscribeBedTelemetry()
        readback()
        nozzleIdentity = checkNotNull(state.value.fdm).extruders.sortedBy { it.index }.map { it.nozzleType to it.nozzleDiameter }
        check(nozzleIdentity!!.all { it.second in listOf(0.2, 0.4, 0.6, 0.8) }) { "Unsupported calibration nozzle diameter" }
        freshMode(setOf(ControllerMode.IDLE))
        controller.requireNoRecovery()
        if (controller.query(ReadOnlyCommands.coordinates()).coordinateSystem != 0) {
            immediate(MotionCommands.coordinateSystem(CoordinateSystem.MACHINE))
        }
        coordinates(requireHomed = false)
        freshMode(setOf(ControllerMode.IDLE))
    }

    /** The generated job must match the connected nozzle pair. */
    suspend fun prepare(artifact: JobArtifact, targets: XyHeatingTargets) = action {
        require(targets.left >= 170 && targets.right >= 170) { "XY calibration requires both nozzles at 170°C or above" }
        check(state.value.phase == XyCalibrationPhase.READY)
        readback()
        val pair = checkNotNull(nozzleIdentity).joinToString("_") { "0${(it.second * 10).toInt()}" }
        check(artifact.identity.fileName == "calibrationXY_$pair.gcode") { "Calibration artifact does not match the connected nozzle pair" }
        freshMode(setOf(ControllerMode.IDLE))
        controller.requireNoRecovery()
        val coordinates = coordinates(requireHomed = false)
        job.selectWorkflowArtifact(artifact)
        update { check(!interrupted); copy(targets = targets, phase = XyCalibrationPhase.HEATING) }
        if (!coordinates.homed) {
            complete(MotionCommands.home(HomeAxis.ALL))
            coordinates()
            freshMode(setOf(ControllerMode.IDLE))
        }
        immediate(FdmCommands.temperature(checkNotNull(head).key, Extruder.LEFT, targets.left))
        immediate(FdmCommands.temperature(checkNotNull(head).key, Extruder.RIGHT, targets.right))
        immediate(BedCommands.temperatureWithMode(checkNotNull(bedModule).key, targets.bed, null))
        readback()
        checkTargets()
    }

    suspend fun refresh() = action { readback(); freshMode(allowedModes, allowQueued = printingPhase()) }

    suspend fun startCalibrationPrint() = action {
        check(state.value.phase == XyCalibrationPhase.HEATING)
        readback(); checkTargets()
        check(state.value.temperaturesReady) { "Wait for both nozzles and bed to reach their targets" }
        coordinates()
        freshMode(setOf(ControllerMode.IDLE))
        controller.requireNoRecovery()
        update { allowedModes = setOf(ControllerMode.IDLE, ControllerMode.XY_CALIBRATION); this }
        immediate(CalibrationCommands.enter(CalibrationMode.XY))
        entered = true
        freshMode(setOf(ControllerMode.XY_CALIBRATION))
        update { check(!interrupted); allowedModes = printModes(calibration = true); copy(phase = XyCalibrationPhase.PRINTING) }
        sent = true
        job.start()
    }

    suspend fun setNozzleTemperature(extruder: Extruder, celsius: Int) = action {
        require(celsius in 0..300)
        adjustmentReadback()
        check(job.setNozzleTemperature(checkNotNull(head).key, extruder, celsius) == 0) {
            "Controller rejected nozzle temperature adjustment"
        }
        adjustmentReadback()
        check(state.value.fdm!!.extruders.single { it.index == extruder.wireValue }.targetTemperature == celsius.toDouble()) {
            "Nozzle temperature readback mismatch"
        }
    }

    /** Retains bed mode; Whole mode natively caps both zones at 80°C. */
    suspend fun setBedTemperature(celsius: Int) = action {
        require(celsius in 0..110)
        adjustmentReadback()
        val mode = state.value.bed!!.workMode
        check(job.setBedTemperature(checkNotNull(bedModule).key, celsius) == 0) { "Controller rejected bed temperature adjustment" }
        adjustmentReadback()
        val observed = state.value.bed!!
        val target = if (mode == 1) celsius.coerceAtMost(80) else celsius
        check(observed.workMode == mode && observed.zones.sortedBy { it.index }.map { it.targetTemperature } ==
            listOf(target, if (mode == 1) target else 0)) { "Bed temperature readback mismatch" }
    }

    /** Preserves current targets, replacing zero with 210°C. No automatic resume. */
    suspend fun prepareFilament() = action {
        adjustmentReadback(paused = true)
        update { copy(filamentRefill = null) }
        val observed = job.prepareFilament(checkNotNull(head).key)
        check(validFdm(observed)) { "Invalid filament preparation readback" }
        val active = observed.extruders.single { it.activeStatus == 1 }
        val guide = FilamentRefillGuidance(checkNotNull(head).key, active, FilamentRefillStep.HEATING)
        update {
            guardJobAdjustment()
            check(this@XyCalibrationSession.job.state.value.phase == JobPhase.PAUSED) { "Filament preparation requires the paused job" }
            copy(fdm = observed, filamentRefill = advanceFilamentGuidance(guide, observed.extruders))
        }
    }

    /** Requires the reported removal/insertion sequence; loads the current active nozzle only. */
    suspend fun loadFilament(extruder: Extruder) = action {
        adjustmentReadback(paused = true)
        val guide = checkNotNull(state.value.filamentRefill) { "Prepare filament refill first" }
        check(guide.nozzle.index == extruder.wireValue && guide.canLoad) {
            "Wait for heating and the reported removal/insertion sequence on the active nozzle"
        }
        check(job.loadFilament(checkNotNull(head).key, extruder) == 0) { "Controller rejected filament loading" }
        adjustmentReadback(paused = true)
        update { copy(filamentRefill = filamentRefill?.takeIf { it.nozzle.index == extruder.wireValue && it.canLoad }
            ?.copy(step = FilamentRefillStep.COMPLETE)) }
    }

    private fun advanceRefill(observed: FdmStatus?): FilamentRefillGuidance? =
        state.value.filamentRefill?.takeIf { observed != null && job.state.value.phase == JobPhase.PAUSED }
            ?.let { advanceFilamentGuidance(it, checkNotNull(observed).extruders) }

    private suspend fun adjustmentReadback(paused: Boolean = false) {
        check(printingPhase() && job.state.value.phase in adjustmentPhases(paused)) {
            "Adjustment requires a working or paused XY job"
        }
        readback()
        val working = job.state.value.phase == JobPhase.WORKING
        val mode = if (!working) ControllerMode.PAUSED else if (state.value.phase == XyCalibrationPhase.PRINTING)
            ControllerMode.XY_CALIBRATION_PRINTING else ControllerMode.PRINTING
        freshMode(setOf(mode), allowQueued = working)
        guardJobAdjustment()
    }

    private fun guardJobAdjustment() {
        check(printingPhase() && job.state.value.phase in WORKING_OR_PAUSED_PHASES && !job.state.value.emergencyStopReported) {
            "Adjustment requires an uninterrupted working or paused XY job"
        }
        val working = job.state.value.phase == JobPhase.WORKING
        val mode = if (!working) ControllerMode.PAUSED else if (state.value.phase == XyCalibrationPhase.PRINTING)
            ControllerMode.XY_CALIBRATION_PRINTING else ControllerMode.PRINTING
        guard(setOf(mode))
        if (!working) check(controller.controllerReports.value?.records?.singleOrNull()?.motionQueued == false) {
            "Wait for paused motion to finish"
        }
    }

    suspend fun pausePrint() = action { check(printingPhase()); freshMode(allowedModes, allowQueued = true); job.pause() }
    suspend fun resumePrint() = action { check(printingPhase()); readback(); freshMode(allowedModes); job.resume() }
    /** Stop remains explicit after faults; it does not exit calibration or roll back offsets. */
    suspend fun stopPrint() = action(allowUncertain = true) {
        check(printingPhase() || state.value.phase == XyCalibrationPhase.UNKNOWN)
        controller.nextControllerState()
        job.stop()
    }

    suspend fun reviewCalibrationPrint() = action {
        check(state.value.phase == XyCalibrationPhase.PRINTING && job.state.value.phase == JobPhase.COMPLETED) {
            "A successfully completed calibration print is required"
        }
        freshMode(setOf(ControllerMode.XY_CALIBRATION))
        readback()
        update { allowedModes = setOf(ControllerMode.XY_CALIBRATION); this }
        val offsets = XyOffsetAdjustment(controller, checkNotNull(head)) { guard(setOf(ControllerMode.XY_CALIBRATION)) }
        adjustment = offsets
        offsets.load()
        update { check(!interrupted); copy(offsets = offsets.state.value, phase = XyCalibrationPhase.ADJUSTING) }
    }

    fun selectCorrection(x: Int, y: Int) = synchronized(controller) {
        check(!closed && attached && state.value.connected && controller.connected && !state.value.busy && state.value.phase == XyCalibrationPhase.ADJUSTING && !interrupted)
        checkNotNull(adjustment).select(x, y)
        update { copy(offsets = adjustment!!.state.value) }
    }
    suspend fun applyCorrection() = action {
        check(state.value.phase == XyCalibrationPhase.ADJUSTING)
        readback()
        freshMode(setOf(ControllerMode.XY_CALIBRATION))
        try { checkNotNull(adjustment).apply() }
        finally { update { copy(offsets = adjustment?.state?.value) } }
        update { check(!interrupted); copy(phase = XyCalibrationPhase.APPLIED) }
    }
    suspend fun exitCalibration() = action {
        check(state.value.phase == XyCalibrationPhase.APPLIED)
        exit(save = true)
        update { check(!interrupted); copy(phase = XyCalibrationPhase.EXITED) }
    }

    /** Verification G-code owns its heating/cooldown; it starts from idle without mode101. */
    suspend fun startVerification(artifact: JobArtifact) = action {
        check(state.value.phase == XyCalibrationPhase.EXITED)
        check(nozzleIdentity!!.all { it.second == 0.4 }) { "Verification requires 0.4/0.4 mm nozzles" }
        check(artifact.identity.fileName == "calibrationXY.gcode") { "Expected verification artifact" }
        readback(); freshMode(setOf(ControllerMode.IDLE))
        controller.requireNoRecovery()
        coordinates()
        job.selectWorkflowArtifact(artifact)
        update { check(!interrupted); allowedModes = printModes(calibration = false); copy(phase = XyCalibrationPhase.VERIFYING) }
        sent = true
        job.start()
    }
    suspend fun reviewVerification() = action {
        check(state.value.phase == XyCalibrationPhase.VERIFYING && job.state.value.phase == JobPhase.COMPLETED)
        freshMode(setOf(ControllerMode.IDLE))
        update { check(!interrupted); allowedModes = setOf(ControllerMode.IDLE); copy(phase = XyCalibrationPhase.CHECK_RESULT) }
    }
    fun finish() = synchronized(controller) {
        check(!closed && attached && state.value.connected && controller.connected && !state.value.busy && !interrupted && state.value.phase in setOf(XyCalibrationPhase.EXITED, XyCalibrationPhase.CHECK_RESULT))
        update { copy(phase = XyCalibrationPhase.FINISHED) }
    }

    suspend fun cancel() = action(allowUncertain = true) {
        check(!terminal()) { "Calibration is already finished" }
        check(job.state.value.phase in setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.STOPPED, JobPhase.COMPLETED)) {
            "Stop the print and wait for its confirmed result before cancelling calibration"
        }
        if (entered) exit(save = false) else freshMode(setOf(ControllerMode.IDLE), allowUncertain = true)
        update { copy(phase = XyCalibrationPhase.CANCELLED) }
        // Keep the known cancellation outcome if independent cooldown fails.
        for (extruder in Extruder.entries) immediate(FdmCommands.temperature(checkNotNull(head).key, extruder, 0), cooling = true)
        immediate(BedCommands.temperatureWithMode(checkNotNull(bedModule).key, 0, null), cooling = true)
        readback(allowUncertain = true)
        check(state.value.fdm!!.extruders.all { it.targetTemperature == 0.0 } && state.value.bed!!.zones.all { it.targetTemperature == 0 }) {
            "Cooldown readback mismatch after cancellation"
        }
    }

    private suspend fun exit(save: Boolean) {
        freshMode(setOf(ControllerMode.XY_CALIBRATION), allowUncertain = !save)
        update { allowedModes = setOf(ControllerMode.XY_CALIBRATION, ControllerMode.IDLE); this }
        complete(CalibrationCommands.exit(save), allowUncertain = !save)
        freshMode(setOf(ControllerMode.IDLE), allowUncertain = !save)
        entered = false
        update { allowedModes = setOf(ControllerMode.IDLE); this }
    }
    /** Native homing, tool offsets and soft limits own geometry; reported origins need not be zero.
     * Tool changes can shift the reported origin during a print.
     */
    private suspend fun coordinates(requireHomed: Boolean = true): CoordinateInfo {
        val value = controller.query(ReadOnlyCommands.coordinates())
        check(value.hasMachineXyz() && (!requireHomed || value.homed)) {
            "Valid machine XYZ coordinates and homing are required"
        }
        return value
    }

    private fun checkTargets() {
        val targets = checkNotNull(state.value.targets)
        check(state.value.fdm?.extruders?.sortedBy { it.index }?.map { it.targetTemperature } == listOf(targets.left.toDouble(), targets.right.toDouble()) &&
            state.value.bed?.zones?.sortedBy { it.index }?.map { it.targetTemperature } ==
            listOf(targets.bed, if (state.value.bed?.workMode == 1) targets.bed else 0)) { "Heater target readback mismatch" }
    }
    private fun validFdm(value: FdmStatus) = value.key == head?.key && value.status == 2 &&
        value.extruders.map { it.index }.sorted() == listOf(0, 1) && value.extruders.count { it.activeStatus == 1 } == 1 &&
        value.extruders.all { it.currentTemperature.isFinite() && it.targetTemperature.isFinite() } &&
        (nozzleIdentity == null || value.extruders.sortedBy { it.index }.map { it.nozzleType to it.nozzleDiameter } == nozzleIdentity)
    private fun validBed(value: BedStatus) = value.key == bedModule?.key && value.workMode in 0..1 &&
        value.zones.map { it.index }.sorted() == listOf(0, 1) && value.zones.all { it.currentTemperature.isFinite() }
    private suspend fun readback(allowUncertain: Boolean = false) {
        try {
            val modules = controller.query(ReadOnlyCommands.modules())
            check(modules.filter { it.status == 2 && it.deviceId in setOf(0, 13) }.singleOrNull() == head &&
                modules.filter { it.status == 2 && it.deviceId == 515 }.singleOrNull() == bedModule) { "Module inventory changed" }
            val fdm = controller.query(ReadOnlyCommands.fdmStatus(checkNotNull(head).key))
            val bed = controller.query(ReadOnlyCommands.bedStatus(checkNotNull(bedModule).key))
            check(validFdm(fdm) && validBed(bed)) { "Invalid or changed FDM/bed identity" }
            update { check(controller.connected && !closed && (allowUncertain || !interrupted)); copy(fdm = fdm, bed = bed, filamentRefill = advanceRefill(fdm)) }
        } catch (failure: Exception) {
            update { copy(fdm = null, bed = null) }
            if (state.value.phase != XyCalibrationPhase.READY) unknown(failure.message ?: "Readback failed")
            throw failure
        }
    }
    private fun printingPhase() = state.value.phase in setOf(XyCalibrationPhase.PRINTING, XyCalibrationPhase.VERIFYING)
    private fun adjustmentPhases(paused: Boolean) = if (paused) PAUSED_ONLY_PHASES else WORKING_OR_PAUSED_PHASES
    private companion object {
        private val PAUSED_ONLY_PHASES = setOf(JobPhase.PAUSED)
        private val WORKING_OR_PAUSED_PHASES = setOf(JobPhase.WORKING, JobPhase.PAUSED)
        private val STOPPABLE_MODES = setOf(
            ControllerMode.PRINTING, ControllerMode.XY_CALIBRATION_PRINTING, ControllerMode.PAUSED,
            ControllerMode.RESUMING, ControllerMode.FINISHING,
        )
        private val CALIBRATION_PRINT_MODES = setOf(
            ControllerMode.STARTING, ControllerMode.PAUSING, ControllerMode.PAUSED,
            ControllerMode.RESUMING, ControllerMode.FINISHING, ControllerMode.STOPPING,
            ControllerMode.XY_CALIBRATION, ControllerMode.XY_CALIBRATION_PRINTING,
        )
        private val VERIFY_PRINT_MODES = setOf(
            ControllerMode.STARTING, ControllerMode.PAUSING, ControllerMode.PAUSED,
            ControllerMode.RESUMING, ControllerMode.FINISHING, ControllerMode.STOPPING,
            ControllerMode.IDLE, ControllerMode.PRINTING,
        )
    }

    private fun printModes(calibration: Boolean) = if (calibration) CALIBRATION_PRINT_MODES else VERIFY_PRINT_MODES
    private fun blocked(code: Int, bans: Set<Int>) = code in bans || code !in (0..5) && code !in (8..14)
    private fun terminal() = state.value.phase in setOf(XyCalibrationPhase.FINISHED, XyCalibrationPhase.CANCELLED)
    private fun unknown(reason: String) = update {
        interrupted = true
        adjustment?.invalidate(reason)
        if (terminal()) copy(error = reason)
        else copy(phase = XyCalibrationPhase.UNKNOWN, fdm = null, bed = null, filamentRefill = null, offsets = adjustment?.state?.value, error = reason)
    }
    private fun guard(modes: Set<ControllerMode> = allowedModes, allowUncertain: Boolean = false,
        bans: Set<Int> = if (allowUncertain) setOf(0, 2, 8) else restrictions) {
        check(!closed && attached && state.value.connected && controller.connected && operation != null) { "XY calibration unavailable" }
        if (!allowUncertain) {
            check(!interrupted) { "XY calibration interrupted" }
            check(state.value.fdm?.let(::validFdm) == true && state.value.bed?.let(::validBed) == true) {
                "Valid FDM and bed observations are required"
            }
        }
        if (bans.isNotEmpty()) check(controller.faults.value?.restrictions?.none { blocked(it, bans) } != false) { "Observed restrictions block calibration" }
        val report = controller.controllerReports.value?.records?.singleOrNull()
        check(report?.mode in modes && (printingPhase() || !report!!.motionQueued)) { "Unexpected controller mode or queued motion" }
    }
    private fun guardJob(action: JobAction) {
        if (action == JobAction.STOP) {
            check(!closed && attached && state.value.connected && controller.connected && operation != null)
            check(controller.controllerReports.value?.records?.singleOrNull()?.mode in STOPPABLE_MODES) { "Controller is not in a stoppable print state" }
            return
        }
        check(printingPhase())
        val calibration = state.value.phase == XyCalibrationPhase.PRINTING
        val mode = when (action) {
            JobAction.START -> if (calibration) ControllerMode.XY_CALIBRATION else ControllerMode.IDLE
            JobAction.PAUSE -> if (calibration) ControllerMode.XY_CALIBRATION_PRINTING else ControllerMode.PRINTING
            JobAction.RESUME -> ControllerMode.PAUSED
            else -> error("Unsupported XY job action")
        }
        guard(setOf(mode))
        if (action != JobAction.PAUSE) check(controller.controllerReports.value?.records?.singleOrNull()?.motionQueued == false) {
            "Wait for queued motion before starting or resuming"
        }
    }
    private suspend fun freshMode(modes: Set<ControllerMode>, allowUncertain: Boolean = false, allowQueued: Boolean = false) {
        controller.nextControllerState()
        synchronized(controller) {
            guard(modes, allowUncertain)
            if (!allowQueued) check(controller.controllerReports.value?.records?.singleOrNull()?.motionQueued == false) {
                "Wait for queued motion to finish"
            }
        }
    }
    private suspend fun immediate(command: ControllerCommand<Unit>, cooling: Boolean = false) {
        val result = controller.immediateCommand(command) {
            synchronized(controller) { guard(allowUncertain = cooling, bans = if (cooling) emptySet() else restrictions); sent = true }
        }
        check(result == 0) { "Controller rejected XY operation ($result)" }
    }
    private suspend fun <T> complete(command: ControllerCommand<T>, allowUncertain: Boolean = false): T {
        val reply = controller.completedCommand(command, { guard(allowUncertain = allowUncertain) }, { sent = true })
        check(reply.result == 0) { "Controller reported XY operation failure (${reply.result})" }
        return checkNotNull(reply.value)
    }
    private fun update(block: XyCalibrationState.() -> XyCalibrationState) = synchronized(controller) { mutableState.value = state.value.block() }
    private suspend fun action(requireConnected: Boolean = true, allowUncertain: Boolean = false, block: suspend () -> Unit) {
        val owner = checkNotNull(currentCoroutineContext()[Job])
        synchronized(controller) {
            check(!closed && operation == null)
            if (requireConnected) check(attached && state.value.connected && controller.connected)
            else check(!attached) { "XY calibration is already attached" }
            if (!allowUncertain) check(!interrupted)
            operation = owner; sent = false
            mutableState.value = state.value.copy(busy = true, error = null)
        }
        try { block() }
        catch (failure: Throwable) {
            if (sent || adjustment?.state?.value?.phase == XyOffsetPhase.UNKNOWN || job.state.value.phase == JobPhase.UNKNOWN) unknown(failure.message ?: "XY operation outcome unknown")
            if ((!requireConnected && attached && controller.connected) || sent && failure is CancellationException)
                withContext(NonCancellable) { controller.abort() }
            update { copy(error = failure.message ?: "XY calibration failed") }
            throw failure
        } finally { update { operation = null; sent = false; copy(busy = false) } }
    }
    /** Release this stage; never stops, exits, cools or closes a healthy shared controller. */
    suspend fun detach() {
        val owner = synchronized(controller) {
            if (closed) return
            closed = true
            operation
        }
        try {
            if (owner != null) {
                owner.cancel(CancellationException("XY calibration closed during operation"))
                withContext(NonCancellable) { controller.abort(); owner.join() }
            }
        } finally { withContext(NonCancellable) {
            observers?.cancelAndJoin()
            observers = null
            if (attached) controller.detach(events)
            attached = false
            job.lost("XY calibration detached")
            update { copy(connected = false, job = this@XyCalibrationSession.job.state.value) }
        } }
    }
}
