package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/** Shared by local calibration, print preparation and confirmed Luban measurements. */
internal class CameraMotion(val wire: ControllerSession, val head: ModuleInfo, private val admitted: () -> Unit) {
    private lateinit var enclosure: ModuleInfo
    private lateinit var dimensions: MachineDimensions

    fun guard() {
        admitted()
        wire.faults.value?.let { check(it.emergency == null && it.restrictions.isEmpty() && it.faults.isEmpty()) }
        val now = System.nanoTime()
        val state = checkNotNull(wire.controllerReports.value)
        check(now - state.receivedAtNanos in 0..2_500_000_000L &&
            state.records.single().let { it.mode == ControllerMode.IDLE && !it.motionQueued })
        val door = checkNotNull(wire.enclosureReports.value)
        check(now - door.receivedAtNanos in 0..2_500_000_000L && door.records.single().let {
            it.permitsLaser(enclosure.key)
        }) { "Close the enclosure and enable laser door detection" }
        if (head.deviceId == 14) {
            val laser = checkNotNull(wire.laserSafetyReports.value)
            check(now - laser.receivedAtNanos in 0..2_500_000_000L &&
                laser.records.single().let { it.key == head.key && it.state == 0 }) { "Laser safety check failed" }
        }
    }

    suspend fun prepare() {
        check(head.deviceId in cameraHeads && wire.query(ReadOnlyCommands.productInfo()).model == 3)
        val modules = wire.query(ReadOnlyCommands.modules())
        check(modules.activeHead() == head && modules.none { it.deviceId == 6 })
        enclosure = modules.single { it.deviceId in setOf(5, 16) }.also { check(it.status == 2) }
        if (modules.any { it.deviceId == 517 }) check(modules.single { it.deviceId == 517 }.status == 2 &&
            !wire.query(ReadOnlyCommands.emergencyStopPressed()))
        val faults = wire.query(FaultNotifications.inventory())
        check(faults.faults.isEmpty() && faults.restrictions.isEmpty())
        wire.requireNoRecovery()
        wire.laserOffStatus(head.key)
        dimensions = wire.query(ReadOnlyCommands.machineDimensions())
        wire.subscribeControllerState()
        wire.subscribeEnclosureTelemetry()
        if (head.deviceId == 14) wire.subscribeLaserSafetyTelemetry()
        withTimeout(4500) {
            val door = wire.enclosureReports.value
            val laser = wire.laserSafetyReports.value
            wire.nextControllerState()
            wire.enclosureReports.first { it != null && it !== door }
            if (head.deviceId == 14) wire.laserSafetyReports.first { it != null && it !== laser }
        }
        guard()
    }

    val centerX get() = dimensions.length(MotionAxis.X) / 2
    val centerY get() = dimensions.length(MotionAxis.Y) / 2

    private suspend fun <T> complete(command: ControllerCommand<T>): T {
        wire.registerCompletion(checkNotNull(command.completion))
        val reply = withTimeout(180_000) { wire.completedCommand(command, guard = ::guard) }
        check(reply.result == 0) { "Camera motion rejected (${reply.result})" }
        withTimeout(3000) { wire.nextControllerState() }
        guard()
        return checkNotNull(reply.value)
    }

    suspend fun position(x: Double, y: Double, z: Double, speed: Int) {
        require(speed in 1..65535)
        val coords = listOf(x, y, z)
        require(xyz.indices.all { coords[it] in 0.0..dimensions.length(xyz[it]) })
        var current = wire.query(ReadOnlyCommands.coordinates())
        check(current.validFrame())
        if (!current.homed) {
            complete(MotionCommands.home(HomeAxis.ALL))
            current = wire.query(ReadOnlyCommands.coordinates())
        }
        check(current.homed && current.validFrame())
        // Keep the work origin intact. Raise Z before crossing the platform, descend last.
        suspend fun move(axes: List<MotionAxis>) {
            val target = axes.map { AxisPosition(it, FixedPoint.fromUnits(coords[it.wireValue] + current.shift(it))) }
            validateMotion(current, target, false, dimensions)
            check(wire.query(ReadOnlyCommands.coordinates()) == current)
            val completion = complete(MotionCommands.move(target, speed))
            val observed = wire.query(ReadOnlyCommands.coordinates())
            check(completion == observed)
            verifyMotion(current, observed, target, origin = false)
            current = observed
        }
        if (current.machinePosition(MotionAxis.Z) < z) move(listOf(MotionAxis.Z))
        if (current.machinePosition(MotionAxis.X) != x || current.machinePosition(MotionAxis.Y) != y)
            move(listOf(MotionAxis.X, MotionAxis.Y))
        if (current.machinePosition(MotionAxis.Z) > z) move(listOf(MotionAxis.Z))
    }

    suspend fun withLight(level: Int, capture: suspend () -> CameraPhoto): CameraPhoto {
        val old = wire.query(ReadOnlyCommands.enclosureStatus(enclosure.key)).lightLevel
        require(old in 0..100)
        if (old == level) return capture()
        try {
            check(wire.immediateCommand(EnclosureCommands.light(enclosure.key, level)) { guard() } == 0)
            return capture()
        } finally {
            withContext(NonCancellable) {
                if (wire.connected) check(wire.immediateCommand(EnclosureCommands.light(enclosure.key, old)) == 0)
            }
        }
    }
}
