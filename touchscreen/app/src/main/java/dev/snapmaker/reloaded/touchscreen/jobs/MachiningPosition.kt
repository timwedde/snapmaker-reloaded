package dev.snapmaker.reloaded.touchscreen.jobs

import android.content.Context
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.job.MachiningReview
import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.touchscreen.machining.*
import kotlinx.coroutines.withTimeout

internal sealed interface SetupOperation {
    data class Jog(val axis: MotionAxis, val delta: FixedPoint) : SetupOperation
    data class Zero(val axes: String) : SetupOperation
    data object Boundary : SetupOperation
    data class Focus(val method: FocusMethod, val material: String, val target: FixedPoint) : SetupOperation
    class Measure(val context: Context, val measured: (Double) -> Unit) : SetupOperation
}

// MachineController.goToBoundaryVertex traverses five vertices then returns to work zero.
// ModelBoundary.getBoundaryPoint traces one full turn for rotary spans of 360° or more.
internal fun JobMetadata.boundaryPath(): List<List<AxisPosition>>? {
    val rotary = isRotate ?: return null
    val horizontal = if (rotary) MotionAxis.B else MotionAxis.X
    val span = (if (rotary) bBounds else xBounds) ?: return null
    val y = yBounds ?: return null
    if (listOf(span, y).any { it.isEmpty() || !(it.endInclusive - it.start).isFinite() }) return null
    val x = if (rotary && span.endInclusive - span.start >= 360) 0.0..360.0 else span
    if (listOf(x.start, x.endInclusive, y.start, y.endInclusive).any { it * 1000 !in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() }) return null
    fun point(a: Double, b: Double) = listOf(AxisPosition(horizontal, FixedPoint.fromUnits(a)),
        AxisPosition(MotionAxis.Y, FixedPoint.fromUnits(b)))
    return listOf(point(x.start, y.start), point(x.endInclusive, y.start), point(x.endInclusive, y.endInclusive),
        point(x.start, y.endInclusive), point(x.start, y.start), point(0.0, 0.0))
}

internal fun MachiningReview.focusTarget(method: FocusMethod, material: String): FixedPoint? {
    val rotary = metadata.isRotate == true
    if (method !in focusMethods(head.deviceId, rotary)) return null
    val laser = laserStatus ?: return null
    return when (method) {
        FocusMethod.THICKNESS, FocusMethod.AUTO, FocusMethod.DIAMETER ->
            laser.focusEstimate(head.deviceId, rotary, material)
        FocusMethod.TOUCH -> if (head.deviceId == 14 && laser.focalLengthWord in 1..65000)
            FixedPoint.fromUnits(coordinates.machinePosition(MotionAxis.Z) + FixedPoint(laser.focalLengthWord).units)
            else null
        else -> null
    }
}

internal suspend fun MachiningReview.position(wire: ControllerSession, operation: SetupOperation,
    guard: () -> Unit): CoordinateInfo {
    val rotaryJob = metadata.isRotate == true
    val boundary = operation == SetupOperation.Boundary
    val fresh = inspectPosition(wire, coordinates, boundary)
    guard()
    val dimensions = wire.query(ReadOnlyCommands.machineDimensions())
    var current = coordinates

    suspend fun apply(targets: List<AxisPosition>, origin: Boolean = false) {
        validateMotion(current, targets, rotaryJob, if (origin) null else dimensions)
        check(wire.query(ReadOnlyCommands.coordinates()) == current) { "Position changed. Review again" }
        val completion = if (origin) {
            check(wire.immediateCommand(MotionCommands.origin(targets)) { guard() } == 0) { "Work origin rejected" }
            null
        } else {
            val command = MotionCommands.move(targets, 1800)
            wire.registerCompletion(checkNotNull(command.completion))
            val reply = withTimeout(180_000) { wire.completedCommand(command, guard) }
            check(reply.result == 0) { "Positioning failed (${reply.result})" }
            checkNotNull(reply.value)
        }
        val observed = wire.query(ReadOnlyCommands.coordinates())
        check(origin || completion == observed) { "Motion completion and position disagree" }
        verifyMotion(current, observed, targets, origin)
        current = observed
    }

    when (operation) {
        is SetupOperation.Jog -> {
            require(operation.delta.milliunits in setOf(-10000, -1000, -100, 100, 1000, 10000))
            val target = current.logical(operation.axis) + operation.delta.units
            apply(listOf(AxisPosition(operation.axis, FixedPoint.fromUnits(target))))
        }
        is SetupOperation.Zero -> apply(operation.axes.map { AxisPosition(MotionAxis.valueOf(it.toString()), FixedPoint(0)) }, true)
        SetupOperation.Boundary -> {
            check(rotaryJob == (rotary != null)) { "Check the installed rotary module before tracing" }
            if (identity.workType == WorkType.CNC) check(current.logical(MotionAxis.Z) > 0) { "Raise the bit above work zero first" }
            val path = checkNotNull(metadata.boundaryPath()) { "Boundary limits unavailable" }
            // Validate every destination, including the return, before issuing the first command.
            path.forEach { validateMotion(current, it, rotaryJob, dimensions) }
            for ((index, targets) in path.withIndex()) {
                if (index > 0) inspectPosition(wire, current, boundary = true)
                apply(targets)
            }
        }
        is SetupOperation.Focus -> {
            check(fresh.focusTarget(operation.method, operation.material) == operation.target) { "Laser calibration changed" }
            val z = operation.target.units
            check(z in 0.0..dimensions.length(MotionAxis.Z)) { "Focus outside Z travel" }
            val target = FixedPoint.fromUnits(z + current.shift(MotionAxis.Z))
            apply(listOf(AxisPosition(MotionAxis.Z, target)))
            inspectPosition(wire, current, boundary = false)
            apply(listOf(AxisPosition(MotionAxis.Z, FixedPoint(0))), origin = true)
        }
        is SetupOperation.Measure -> {
            check(head.deviceId == 14 && rotary == null && !rotaryJob)
            val measured = measureThickness(operation.context, wire, head, guard = guard)
            current = wire.query(ReadOnlyCommands.coordinates())
            operation.measured(measured)
        }
    }
    return current
}
