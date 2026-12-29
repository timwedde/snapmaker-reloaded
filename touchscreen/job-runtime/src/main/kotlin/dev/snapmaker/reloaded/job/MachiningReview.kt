package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.control.TelemetryReport
import dev.snapmaker.reloaded.control.cncHeadIds
import dev.snapmaker.reloaded.control.onlyHead
import dev.snapmaker.reloaded.controller.AccessoryWorkType
import dev.snapmaker.reloaded.controller.CoordinateSystem
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.jobs.toolheadIdFor
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path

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
    val checkpoint: MachiningCheckpoint? = null,
    val laserStatus: LaserStatus? = null,
) {
    val requiresManualReview get() = metadata.declaredToolheadId == null || metadata.isRotate == null ||
        (rotary != null && metadata.isRotate != true) || head.deviceId == 2

    private fun workOrigin() = coordinates.originOffsets.map { axis ->
        checkpoint?.origin?.getOrNull(axis.axis)?.let { axis.copy(value = it) } ?: axis
    }

    internal fun sameSetup(other: MachiningReview) = identity == other.identity && head == other.head &&
        enclosure == other.enclosure && rotary == other.rotary && workOrigin() == other.workOrigin()

    // enclosure.h orders these differently from snapmaker.h::toolHeadType.
    internal fun requireClosed(status: EnclosureStatus) {
        val type = if (identity.workType == WorkType.CNC) AccessoryWorkType.CNC else AccessoryWorkType.LASER
        check(status.key == enclosure.key && status.status == 2 && !status.doorOpen &&
            status.doorChecks.singleOrNull { it.workType == type.wireValue }?.enabled == true) {
            "Close the enclosure and enable door detection for this tool"
        }
    }

    suspend fun inspectPosition(controller: ControllerSession, expected: CoordinateInfo, boundary: Boolean): MachiningReview {
        check(phase == JobPhase.READY && checkpoint == null)
        val current = controller.inspectMachining(identity, metadata, phase, checkBounds = boundary)
        check(head == current.head && enclosure == current.enclosure && rotary == current.rotary &&
            current.coordinates == expected) { "Machine setup or position changed. Review again" }
        controller.requireNoRecovery()
        controller.requireNoReportedFaults()
        check((current.laserStatus?.targetPower ?: 0.0) == 0.0) { "Turn off laser power first" }
        return current
    }

    fun guardPosition(controller: ControllerSession) {
        check(phase == JobPhase.READY && checkpoint == null)
        guardOutput(controller, ControllerMode.IDLE)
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
        if (head.hasLaserSafetySensor) {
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

private val LASER_SAFETY_SENSOR_IDS = setOf(14, 19, 20, 23)
private val ENCLOSURE_IDS = setOf(5, 16)

// A400 registers 12:a0 only for heads with a security sensor. ID 2 has 12:01 and 12:0a.
internal val ModuleInfo.hasLaserSafetySensor get() = deviceId in LASER_SAFETY_SENSOR_IDS

// JobArtifact strips semicolon comments before streaming. Reject even compact
// G1X1B0 words, since B0 can move an axis whose current angle is nonzero.
internal fun requireFlatCommands(canonical: Path) {
    Files.newInputStream(canonical).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            for (index in 0 until count) {
                val byte = buffer[index].toInt()
                check(byte != 'B'.code && byte != 'b'.code) { "Flat job contains a possible B-axis command" }
            }
        }
    }
}

internal suspend fun ControllerSession.inspectMachining(identity: JobIdentity, metadata: JobMetadata, phase: JobPhase,
    checkBounds: Boolean = true, checkpoint: MachiningCheckpoint? = null): MachiningReview {
    val type = identity.workType
    check(type != WorkType.FDM && WorkType.fromFileName(identity.fileName) == type && metadata.matchesWorkType(type)) {
        "File declarations disagree with the job type"
    }
    val rotate = metadata.isRotate == true
    if (rotate) check((metadata.diameterMm ?: 0.0) > 0) { "Rotary work requires a stock diameter" }
    else check(metadata.bBounds?.let { it.start == 0.0 && it.endInclusive == 0.0 } != false) { "Flat job declares B travel" }
    check(query(ReadOnlyCommands.productInfo()).model == 3) { "Artisan controller required" }
    val modules = query(ReadOnlyCommands.modules())
    if (modules.any { it.deviceId == 517 }) {
        check(modules.single { it.deviceId == 517 }.status == 2 && !query(ReadOnlyCommands.emergencyStopPressed())) {
            "Check the emergency stop button"
        }
    }
    val head = modules.onlyHead()
    check((metadata.declaredToolheadId == null || metadata.declaredToolheadId == head.deviceId) &&
        (metadata.toolhead == null || toolheadIdFor(metadata.toolhead) == head.deviceId) && when (type) {
        WorkType.CNC -> head.deviceId in cncHeadIds
        WorkType.LASER -> head.deviceId == 2 || head.hasLaserSafetySensor
    }) { "File and installed toolhead disagree" }
    if (checkpoint != null) {
        check(metadata.isRotate == false && modules.none { it.deviceId == 6 }) { "Rotary position cannot be verified after power loss" }
        check(head.deviceId == checkpoint.headId && metadata.declaredToolheadId == head.deviceId && head.deviceId != 2) { "Recovery toolhead changed" }
        val inventory = query(FaultNotifications.inventory())
        check(inventory.faults.isEmpty() && inventory.restrictions.isEmpty()) { "Resolve machine faults before recovery" }
    }
    val rotary = modules.filter { it.deviceId == 6 }
    check((!rotate && rotary.isEmpty()) || rotary.singleOrNull()?.status == 2) { "Rotary configuration differs from file" }
    if (!rotate && rotary.isNotEmpty()) {
        check(metadata.xBounds != null && metadata.yBounds != null && metadata.zBounds != null) {
            "Remove the rotary module for flat jobs without complete XYZ bounds"
        }
    }
    val enclosure = checkNotNull(modules.singleOrNull { it.deviceId in ENCLOSURE_IDS }?.takeIf { it.status == 2 }) {
        "One online enclosure is required"
    }
    subscribeControllerState()
    subscribeEnclosureTelemetry()
    if (head.hasLaserSafetySensor) subscribeLaserSafetyTelemetry()
    val door = enclosureReports.value
    val laser = laserSafetyReports.value
    check(withTimeoutOrNull(4000) {
        nextControllerState()
        enclosureReports.first { it != null && it !== door }
        if (head.hasLaserSafetySensor) laserSafetyReports.first { it != null && it !== laser }
        true
    } == true) { "Machine safety reports did not arrive" }

    val observed = System.nanoTime()
    val coordinates = query(ReadOnlyCommands.coordinates())
    check((if (coordinates.homed) coordinates.coordinateSystem == CoordinateSystem.WORK.wireValue else checkpoint != null) &&
        listOf(coordinates.coordinates, coordinates.originOffsets).all { axes -> axes.map { it.axis }.sorted() == (0..4).toList() }) {
        "Home all axes and select work coordinates in Control first"
    }
    val dimensions = query(ReadOnlyCommands.machineDimensions())
    listOf(metadata.xBounds, metadata.yBounds, metadata.zBounds).forEachIndexed { axis, bounds ->
        if (checkBounds && bounds != null) {
            val shift = checkpoint?.origin?.get(axis) ?: coordinates.originOffsets.single { it.axis == axis }.value
            val travel = dimensions.lengths.single { it.axis == axis }.value
            check(bounds.start - shift >= 0 && bounds.endInclusive - shift <= travel) { "Declared job bounds exceed machine travel" }
        }
    }
    var laserStatus: LaserStatus? = null
    if (type == WorkType.CNC) {
        val spindle = query(ReadOnlyCommands.cncStatus(head.key))
        check(spindle.key == head.key && spindle.status == 2 && spindle.runState == 0 && spindle.currentRpm == 0L && spindle.currentPower == 0) {
            "Spindle must be stopped"
        }
    } else {
        if (head.deviceId == 2) {
            requireNoReportedFaults()
        }
        val output = query(MachineInformationCommands.laserStatus(head.key))
        laserStatus = output
        check(output.key == head.key && output.status == 2 && output.currentPower == 0.0 &&
            ((head.deviceId != 2 && checkpoint == null) || output.targetPower == 0.0)) { "Laser output must be off" }
        check(!query(ReadOnlyCommands.laserSafetyLock(head.key)).enabled) { "Laser is locked" }
    }
    val review = MachiningReview(identity, metadata, phase, head, enclosure, rotary.singleOrNull(), coordinates, observed,
        checkpoint = checkpoint, laserStatus = laserStatus)
    review.requireClosed(query(ReadOnlyCommands.enclosureStatus(enclosure.key)))
    review.guard(this)
    return review
}
