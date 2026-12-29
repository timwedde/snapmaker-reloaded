package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.control.TelemetryReport
import dev.snapmaker.reloaded.controller.AccessoryWorkType
import dev.snapmaker.reloaded.controller.CoordinateSystem
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A read-only operator snapshot. Only the session that issued it can consume it. */
class MachiningReview internal constructor(
    val identity: JobIdentity,
    val metadata: JobMetadata,
    val phase: JobPhase,
    val head: ModuleInfo,
    val enclosure: ModuleInfo,
    val rotary: ModuleInfo?,
    val coordinates: CoordinateInfo,
    internal val observed: Long = System.nanoTime(),
) {
    internal fun sameSetup(other: MachiningReview) = identity == other.identity && head == other.head &&
        enclosure == other.enclosure && rotary == other.rotary && coordinates.originOffsets == other.coordinates.originOffsets

    // enclosure.h orders these differently from snapmaker.h::toolHeadType.
    internal fun requireClosed(status: EnclosureStatus) {
        val type = if (identity.workType == WorkType.CNC) AccessoryWorkType.CNC else AccessoryWorkType.LASER
        check(status.key == enclosure.key && status.status == 2 && !status.doorOpen &&
            status.doorChecks.singleOrNull { it.workType == type.wireValue }?.enabled == true) {
            "Close the enclosure and enable door detection for this tool"
        }
    }

    internal fun guard(controller: ControllerSession) {
        check(System.nanoTime() - observed in 0..3_000_000_000L) { "Machine checks expired" }
        val mode = if (phase == JobPhase.READY) ControllerMode.IDLE else ControllerMode.PAUSED
        guardOutput(controller, mode)
    }

    internal fun guardOutput(controller: ControllerSession, mode: ControllerMode) {
        val report = controller.controllerReports.value.fresh()
        check(report.mode == mode && (mode == ControllerMode.PRINTING || !report.motionQueued)) { "Expected $mode" }
        check(controller.faults.value?.let { it.emergency == null && it.restrictions.isEmpty() && it.faults.isEmpty() } != false) {
            "Resolve machine faults before continuing"
        }
        requireClosed(controller.enclosureReports.value.fresh())
        if (identity.workType == WorkType.LASER) {
            val laser = controller.laserSafetyReports.value.fresh()
            check(laser.key == head.key && laser.state == 0) { "Laser safety check failed" }
        }
    }
}

internal fun <T> TelemetryReport<T>?.fresh(): T {
    check(this != null && System.nanoTime() - receivedAtNanos in 0..2_500_000_000L && records.size == 1) {
        "Missing, ambiguous or stale machine telemetry"
    }
    return records.single()
}

internal fun List<ModuleInfo>.onlyHead(): ModuleInfo {
    val head = singleOrNull { it.deviceId in setOf(0, 1, 2, 13, 14, 15, 19, 20, 23) }
    check(head != null && head.status == 2 && distinctBy { it.key }.size == size) { "Expected one online toolhead with unique module keys" }
    return head
}

internal suspend fun ControllerSession.inspectMachining(identity: JobIdentity, metadata: JobMetadata, phase: JobPhase): MachiningReview {
    val type = identity.workType
    check(type != WorkType.FDM && WorkType.fromFileName(identity.fileName) == type && metadata.matchesWorkType(type)) {
        "File declarations disagree with the job type"
    }
    val rotate = checkNotNull(metadata.isRotate) { "An explicit is_rotate header is required" }
    if (rotate) check((metadata.diameterMm ?: 0.0) > 0) { "Rotary work requires a stock diameter" }
    else check(metadata.bBounds?.let { it.start == 0.0 && it.endInclusive == 0.0 } != false) { "Flat job declares B travel" }
    check(query(ReadOnlyCommands.productInfo()).model == 3) { "Artisan controller required" }
    val modules = query(ReadOnlyCommands.modules())
    val head = modules.onlyHead()
    check(head.deviceId == metadata.declaredToolheadId && when (type) {
        WorkType.CNC -> head.deviceId in setOf(1, 15)
        WorkType.LASER -> head.deviceId in setOf(14, 19, 20, 23)
    }) { "File must identify the exact installed CNC or laser head" }
    val rotary = modules.filter { it.deviceId == 6 }
    check(if (rotate) rotary.singleOrNull()?.status == 2 else rotary.isEmpty()) { "Rotary configuration differs from file" }
    val enclosure = checkNotNull(modules.singleOrNull { it.deviceId in setOf(5, 16) }?.takeIf { it.status == 2 }) {
        "One online enclosure is required"
    }
    subscribeControllerState()
    subscribeEnclosureTelemetry()
    if (type == WorkType.LASER) subscribeLaserSafetyTelemetry()
    val door = enclosureReports.value
    val laser = laserSafetyReports.value
    check(withTimeoutOrNull(4000) {
        nextControllerState()
        enclosureReports.first { it != null && it !== door }
        if (type == WorkType.LASER) laserSafetyReports.first { it != null && it !== laser }
        true
    } == true) { "Machine safety reports did not arrive" }

    val observed = System.nanoTime()
    val coordinates = query(ReadOnlyCommands.coordinates())
    check(coordinates.homed && coordinates.coordinateSystem == CoordinateSystem.WORK.wireValue &&
        listOf(coordinates.coordinates, coordinates.originOffsets).all { axes -> axes.map { it.axis }.sorted() == (0..4).toList() }) {
        "Home all axes and set the work origin in Control first"
    }
    val dimensions = query(ReadOnlyCommands.machineDimensions())
    listOf(metadata.xBounds, metadata.yBounds, metadata.zBounds).forEachIndexed { axis, bounds ->
        if (bounds != null) {
            val shift = coordinates.originOffsets.single { it.axis == axis }.value
            val travel = dimensions.lengths.single { it.axis == axis }.value
            check(bounds.start - shift >= 0 && bounds.endInclusive - shift <= travel) { "Declared job bounds exceed machine travel" }
        }
    }
    val review = MachiningReview(identity, metadata, phase, head, enclosure, rotary.singleOrNull(), coordinates, observed)
    if (type == WorkType.CNC) {
        val spindle = query(ReadOnlyCommands.cncStatus(head.key))
        check(spindle.status == 2 && spindle.runState == 0 && spindle.currentRpm == 0L && spindle.currentPower == 0) {
            "Spindle must be stopped"
        }
    } else {
        val output = query(MachineInformationCommands.laserStatus(head.key))
        check(output.status == 2 && output.currentPower == 0.0) { "Laser output must be off" }
        check(!query(ReadOnlyCommands.laserSafetyLock(head.key)).enabled) { "Laser is locked" }
    }
    review.requireClosed(query(ReadOnlyCommands.enclosureStatus(enclosure.key)))
    review.guard(this)
    return review
}
