package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import kotlin.math.abs
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.withTimeout

internal val xyz = listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z)
internal val xyzb = xyz + MotionAxis.B
internal val idleMotion = setOf(ControllerMode.IDLE)

internal fun CoordinateInfo.logical(axis: MotionAxis) = coordinates.single { it.axis == axis.wireValue }.value
internal fun CoordinateInfo.shift(axis: MotionAxis) = originOffsets.single { it.axis == axis.wireValue }.value
internal fun CoordinateInfo.machinePosition(axis: MotionAxis) = logical(axis) - shift(axis)
internal fun MachineDimensions.length(axis: MotionAxis) = lengths.single { it.axis == axis.wireValue }.value

internal fun CoordinateInfo.validFrame(): Boolean {
    val expected = (0..4).toList() // A400 publishes X Y Z A B even without rotary hardware.
    return coordinateSystem in 0..1 && listOf(coordinates, originOffsets).all { list ->
        list.map { it.axis }.sorted() == expected && list.all { it.value.isFinite() }
    } && (coordinateSystem == 1 || originOffsets.all { it.value == 0.0 })
}

internal fun validateMotion(initial: CoordinateInfo, targets: List<AxisPosition>, rotary: Boolean,
    dimensions: MachineDimensions? = null) {
    machiningCheck(initial.validFrame() && initial.homed, R.string.mc_home)
    require(targets.isNotEmpty() && targets.distinctBy { it.axis }.size == targets.size)
    for ((axis, target) in targets) {
        require(axis in xyz || (axis == MotionAxis.B && rotary))
        if (dimensions == null) {
            machiningCheck(initial.coordinateSystem == 1, R.string.mc_work)
        } else if (axis == MotionAxis.B) {
            require(abs(target.units - initial.logical(axis)) <= 360.0) { "Rotate at most one revolution" }
        } else {
            require(target.units - initial.shift(axis) in -0.0001..(dimensions.length(axis) + 0.0001)) {
                "$axis target outside machine travel"
            }
        }
    }
}

// G92 changes the coordinate and shift together. A move changes the coordinate alone.
// A400 truncates each reported float independently to thousandths.
internal fun verifyMotion(initial: CoordinateInfo, observed: CoordinateInfo, targets: List<AxisPosition>, origin: Boolean) {
    check(observed.validFrame() && observed.homed && observed.coordinateSystem == initial.coordinateSystem)
    if (!origin) check(observed.offsetAligned == initial.offsetAligned && observed.originOffsets == initial.originOffsets)
    for (axis in xyzb + MotionAxis.A) {
        val target = targets.singleOrNull { it.axis == axis }?.position?.units
        val expected = target ?: initial.logical(axis)
        machiningCheck(abs(observed.logical(axis) - expected) < 0.0011, R.string.mc_axis, axis)
        if (origin) {
            machiningCheck(abs(observed.machinePosition(axis) - initial.machinePosition(axis)) < 0.0021, R.string.mc_shift, axis)
        }
    }
}

private suspend fun MachiningMachine.requireCurrent(wire: ControllerSession, initial: CoordinateInfo, modes: Set<ControllerMode>) {
    withTimeout(3000) { wire.nextControllerState() }
    machiningCheck(wire.query(ReadOnlyCommands.coordinates()) == initial, R.string.mc_position)
    guard(modes)
}

private suspend fun <T> MachiningMachine.complete(wire: ControllerSession, command: ControllerCommand<T>,
    modes: Set<ControllerMode>): T {
    wire.registerCompletion(checkNotNull(command.completion))
    val reply = withTimeout(180_000) { wire.completedCommand(command, guard = { guard(modes) }) }
    machiningCheck(reply.result == 0, R.string.mc_command, reply.result)
    return checkNotNull(reply.value)
}

internal suspend fun MachiningMachine.moveChecked(wire: ControllerSession, initial: CoordinateInfo,
    targets: List<AxisPosition>, modes: Set<ControllerMode>): CoordinateInfo {
    validateMotion(initial, targets, rotary != null, wire.query(ReadOnlyCommands.machineDimensions()))
    requireCurrent(wire, initial, modes)
    val completion = complete(wire, MotionCommands.move(targets, 1800), modes)
    val observed = wire.query(ReadOnlyCommands.coordinates())
    machiningCheck(completion == observed, R.string.mc_completion)
    verifyMotion(initial, observed, targets, origin = false)
    return observed
}

internal suspend fun MachiningMachine.originChecked(wire: ControllerSession, initial: CoordinateInfo,
    targets: List<AxisPosition>, modes: Set<ControllerMode>): CoordinateInfo {
    validateMotion(initial, targets, rotary != null)
    requireCurrent(wire, initial, modes)
    send(wire, MotionCommands.origin(targets), modes)
    return wire.query(ReadOnlyCommands.coordinates()).also { verifyMotion(initial, it, targets, origin = true) }
}

internal suspend fun MachiningMachine.homeChecked(wire: ControllerSession, axis: HomeAxis, modes: Set<ControllerMode>) {
    complete(wire, MotionCommands.home(axis), modes)
    val observed = wire.query(ReadOnlyCommands.coordinates())
    machiningCheck(observed.validFrame() && (axis != HomeAxis.ALL || observed.homed), R.string.mc_homing)
}

internal suspend fun MachiningMachine.frameChecked(wire: ControllerSession, initial: CoordinateInfo, system: CoordinateSystem,
    modes: Set<ControllerMode>) {
    check(initial.validFrame())
    requireCurrent(wire, initial, modes)
    send(wire, MotionCommands.coordinateSystem(system), modes)
    val observed = wire.query(ReadOnlyCommands.coordinates())
    machiningCheck(observed.validFrame() && observed.coordinateSystem == system.wireValue &&
        observed.homed == initial.homed && xyzb.all { abs(initial.machinePosition(it) - observed.machinePosition(it)) < 0.0021 }, R.string.mc_frame)
}
