package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FdmFan
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.job.JobSession
import dev.snapmaker.reloaded.job.PrintAdjustment
import dev.snapmaker.reloaded.protocol.BedStatus
import dev.snapmaker.reloaded.protocol.FdmExtruderReport
import dev.snapmaker.reloaded.protocol.FdmFanReport
import dev.snapmaker.reloaded.protocol.FdmStatus
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val ACCESSORY_DEVICE_IDS = setOf(5, 16, 7)

/** Live FDM tuning writes, verified readback, and streamed telemetry projection for [PrintOwner]. */
internal class PrintTuningController(
    private val currentSession: () -> JobSession?,
    private val tuningAllowed: () -> Boolean,
    private val onAccessoryPresent: (Boolean) -> Unit,
    private val onNozzleSlots: (Int) -> Unit,
    private val runSettingsAction: (suspend () -> Unit) -> Unit,
) {
    private val telemetryState = PrintTelemetryState()
    val values = telemetryState.values
    val unavailable = telemetryState.unavailable

    var snapshot: PrintTuningState?
        get() = telemetryState.snapshot
        set(value) { telemetryState.snapshot = value }

    fun updateNozzles(reports: List<FdmExtruderReport>) = telemetryState.nozzles(reports)
    fun updateBed(reports: List<BedStatus>) = telemetryState.bed(reports)
    fun updateFans(reports: List<FdmFanReport>) = telemetryState.fans(reports)

    fun refresh() = runSettingsAction { readTuning() }

    fun setWorkSpeed(percent: Int) = setTuning(PrintAdjustment.FEEDRATE, null, percent)
    fun setFlow(extruder: Int, percent: Int) = setTuning(PrintAdjustment.FLOW, extruder, percent)

    fun setNozzleTemperature(extruder: Int, celsius: Int) = changeAdjustment(
        validate = { require(extruder in 0 until it.extruders && celsius in it.nozzleRange) },
        write = { job, previous ->
            check(job.setNozzleTemperature(previous.moduleKey, Extruder.entries[extruder], celsius) == 0) {
                "Controller rejected nozzle temperature adjustment"
            }
        },
        refresh = { job, current -> current.copy(fdm = readVerifiedFdm(job, current.moduleKey, current.extruders)) },
        confirmed = { it.fdm.extruders.single { nozzle -> nozzle.index == extruder }.targetTemperature == celsius.toDouble() },
    )

    fun setBedTemperature(celsius: Int) = changeAdjustment(
        validate = { require(celsius in 0..110) },
        write = { job, previous ->
            check(job.setBedTemperature(previous.bed.key, celsius) == 0) { "Controller rejected bed temperature adjustment" }
        },
        refresh = { job, current -> current.copy(bed = readVerifiedBed(job, current.bed.key)) },
        // Whole-bed heating is capped at 80°C by the source controller; show that actual result.
        confirmed = {
            it.bed.zones.single { zone -> zone.index == 0 }.targetTemperature ==
                if (it.bed.workMode == 1) celsius.coerceAtMost(80) else celsius
        },
    )

    fun setPartCooling(percent: Int) = changeAdjustment(
        validate = { require(percent in 0..100) },
        write = { job, previous ->
            repeat(previous.extruders) { index ->
                check(job.setFan(previous.moduleKey, FdmFan.entries[index], percent * 255 / 100) == 0) {
                    "Controller rejected part cooling adjustment for fan $index"
                }
            }
        },
        refresh = { job, current -> current.copy(fdm = readVerifiedFdm(job, current.moduleKey, current.extruders)) },
        confirmed = { actual ->
            (0 until actual.extruders).all { index ->
                actual.fdm.fans.single { it.index == index }.speed == percent * 255 / 100
            }
        },
    )

    fun setLiveZOffset(extruder: Int, milliunits: Int) = changeAdjustment(
        validate = { require(extruder in 0 until it.extruders && milliunits in -500..500) },
        write = { job, previous ->
            val result = job.setLiveZOffset(previous.moduleKey, Extruder.entries[extruder], FixedPoint(milliunits))
            check(result == 0) { "Controller rejected live Z offset ($result)" }
        },
        refresh = { job, current -> current.copy(liveZ = readVerifiedLiveZ(job, current.moduleKey, current.extruders)) },
        confirmed = { actual ->
            // Native stores a float, then truncates float × 1000 for the query.
            val expected = ((milliunits.toFloat() / 1000f) * 1000f).toInt()
            FixedPoint.fromUnits(actual.liveZ.single { it.extruder == extruder }.millimeters).milliunits == expected
        },
    )

    fun setFilamentDetection(enabled: Boolean) = changeAdjustment(
        validate = {},
        write = { job, previous ->
            val result = job.setFilamentDetection(previous.moduleKey, enabled)
            check(result == 0) { "Controller rejected filament detection setting ($result)" }
        },
        refresh = { job, current -> current.copy(filamentDetectionEnabled = job.readFilamentDetection(current.moduleKey)) },
        confirmed = { it.filamentDetectionEnabled == enabled },
    )

    private suspend fun readVerifiedPercent(job: JobSession, kind: PrintAdjustment, moduleKey: Int, extruders: Int): List<Int> {
        val label = if (kind == PrintAdjustment.FEEDRATE) "work speed" else "flow"
        val reply = job.readPercent(kind, moduleKey)
        check(reply.result == 0) { "Controller rejected $label query (${reply.result})" }
        val values = requireNotNull(reply.values)
        check(values.size >= extruders) { "Controller returned incomplete adjustment values" }
        return values
    }

    private suspend fun readVerifiedFdm(job: JobSession, moduleKey: Int, extruders: Int): FdmStatus {
        val fdm = job.query(ReadOnlyCommands.fdmStatus(moduleKey))
        check((0 until extruders).all { index -> fdm.extruders.any { it.index == index } && fdm.fans.any { it.index == index } }) {
            "Controller returned incomplete nozzle or fan values"
        }
        return fdm
    }

    private suspend fun readVerifiedBed(job: JobSession, bedKey: Int): BedStatus {
        val bed = job.query(ReadOnlyCommands.bedStatus(bedKey))
        check(bed.zones.any { it.index == 0 } && bed.workMode in 0..1) { "Controller returned incomplete bed values" }
        return bed
    }

    private suspend fun readVerifiedLiveZ(job: JobSession, moduleKey: Int, extruders: Int) = run {
        val offsets = job.readLiveZOffsets(moduleKey)
        check(offsets.result == 0) { "Controller rejected live Z offset query (${offsets.result})" }
        val liveZ = requireNotNull(offsets.value)
        check((0 until extruders).all { index -> liveZ.any { it.extruder == index } }) { "Controller returned incomplete Z offsets" }
        liveZ
    }

    private suspend fun readTuning(): PrintTuningState = try {
        check(tuningAllowed()) { "Adjustments require a working or paused connected job" }
        val job = requireNotNull(currentSession())
        val modules = job.query(ReadOnlyCommands.modules())
        onAccessoryPresent(modules.any { it.deviceId in ACCESSORY_DEVICE_IDS })
        val head = modules.single { it.status == 2 && it.deviceId in FDM_HEAD_IDS }
        val count = if (head.deviceId == 13) 2 else 1
        onNozzleSlots(count)
        job.subscribePrintTelemetry()
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val speed = readVerifiedPercent(job, PrintAdjustment.FEEDRATE, head.key, count)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val flow = readVerifiedPercent(job, PrintAdjustment.FLOW, head.key, count)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val fdm = readVerifiedFdm(job, head.key, count)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val bedModule = modules.single { it.status == 2 && it.deviceId == 515 }
        val bed = readVerifiedBed(job, bedModule.key)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val liveZ = readVerifiedLiveZ(job, head.key, count)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val sensorEnabled = job.readFilamentDetection(head.key)
        val values = PrintTuningState(head.key, count, speed, flow, fdm, bed, liveZ, sensorEnabled)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        telemetryState.snapshot = values
        values
    } catch (failure: Throwable) {
        telemetryState.snapshot = null
        throw failure
    }

    private fun changeAdjustment(
        validate: (PrintTuningState) -> Unit,
        write: suspend (JobSession, PrintTuningState) -> Unit,
        refresh: suspend (JobSession, PrintTuningState) -> PrintTuningState,
        confirmed: (PrintTuningState) -> Boolean,
    ) = runSettingsAction {
        check(tuningAllowed()) { "Adjustments require a working or paused connected job" }
        val previous = checkNotNull(values.value) { "Read controller adjustments before changing them" }
        validate(previous)
        var failure: Exception? = null
        val job = requireNotNull(currentSession())
        try { write(job, previous) }
        catch (error: Exception) { currentCoroutineContext().ensureActive(); failure = error }
        // Partial dual-extruder writes also need readback; never present a draft as confirmed.
        if (tuningAllowed()) {
            val actual = try {
                refresh(job, previous).also {
                    check(tuningAllowed()) { "Job changed while reading adjustments" }
                    telemetryState.snapshot = it
                }
            } catch (readFailure: Throwable) {
                telemetryState.snapshot = null
                throw readFailure
            }
            if (failure == null) check(confirmed(actual)) { "Controller adjustment readback differs from the requested value" }
        } else if (failure == null) error("Job changed before adjustment readback")
        failure?.let { throw it }
    }

    private fun setTuning(kind: PrintAdjustment, extruder: Int?, percent: Int) = changeAdjustment(
        validate = {
            require(percent in kind.operatorRange)
            require(extruder == null || extruder in 0 until it.extruders)
        },
        write = { job, previous ->
            val targets = if (extruder == null) 0 until previous.extruders else extruder..extruder
            for (target in targets) {
                val result = job.setPercent(kind, previous.moduleKey, target, percent)
                check(result == 0) { "Controller rejected ${kind.name.lowercase()} adjustment for extruder $target ($result)" }
            }
        },
        refresh = { job, current ->
            val values = readVerifiedPercent(job, kind, current.moduleKey, current.extruders)
            if (kind == PrintAdjustment.FEEDRATE) current.copy(feedrate = values) else current.copy(flow = values)
        },
        confirmed = { actual ->
            val values = if (kind == PrintAdjustment.FEEDRATE) actual.feedrate else actual.flow
            val targets = if (extruder == null) 0 until actual.extruders else extruder..extruder
            targets.all { values[it] == percent }
        },
    )
}
