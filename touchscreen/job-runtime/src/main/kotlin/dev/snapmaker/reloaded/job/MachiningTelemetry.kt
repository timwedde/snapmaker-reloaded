package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.control.onlyHead
import dev.snapmaker.reloaded.controller.CncCommands
import dev.snapmaker.reloaded.controller.CncControlMode
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.protocol.*

enum class MachiningAdjustment { SPEED, SPINDLE }

class MachiningTelemetry internal constructor(
    internal val setup: MachiningReview,
    val phase: JobPhase,
    val coordinates: CoordinateInfo,
    val workSpeed: Int,
    val cnc: CncStatus?,
    val laser: LaserStatus?,
    val laserSafety: LaserSafetyStatus?,
    private val observed: Long,
) {
    val head get() = setup.head
    val fresh get() = System.nanoTime() - observed in 0..2_500_000_000L

    // 11:02/03 only update a running output in its current mode. Laser 12:02
    // calls set_output directly, so it cannot be used as a target-only adjustment.
    val targetRange: IntRange? get() = when {
        phase != JobPhase.WORKING || cnc == null || cnc.runState != 1 -> null
        head.deviceId == 15 && cnc.controlMode == CncControlMode.RPM.wireValue &&
            cnc.currentRpm > 0 && cnc.targetRpm in 8000L..18000L -> 8000..18000
        head.deviceId == 1 && cnc.controlMode == CncControlMode.POWER.wireValue &&
            cnc.currentPower in 1..100 && cnc.targetPower in 1..100 -> 1..100
        else -> null
    }

    internal val spindleTarget get() = if (head.deviceId == 15) cnc?.targetRpm else cnc?.targetPower?.toLong()

    internal fun spindleCommand(value: Int): dev.snapmaker.reloaded.controller.ControllerCommand<Unit> {
        require(value in checkNotNull(targetRange) { "Spindle is not running in the expected mode" })
        return if (head.deviceId == 15) CncCommands.rpm(head.key, value) else CncCommands.power(head.key, value)
    }
}

internal fun JobPhase.machiningMode() = when (this) {
    JobPhase.WORKING -> ControllerMode.PRINTING
    JobPhase.PAUSED -> ControllerMode.PAUSED
    else -> error("Machining telemetry requires a working or paused job")
}

internal suspend fun ControllerSession.readMachining(setup: MachiningReview, phase: JobPhase): MachiningTelemetry {
    val observed = System.nanoTime()
    val modules = query(ReadOnlyCommands.modules())
    check(modules.onlyHead() == setup.head && setup.enclosure in modules &&
        modules.filter { it.deviceId == 6 } == listOfNotNull(setup.rotary)) { "Machine setup changed" }
    val key = setup.head.key
    val coordinates = query(ReadOnlyCommands.coordinates())
    check(coordinates.coordinates.map { it.axis }.sorted() == (0..4).toList()) { "Invalid coordinate report" }
    val kind = PrintAdjustment.FEEDRATE
    val speed = JobTuningWire.decodeReply(request(JobWire.COMMAND_SET, kind.getCommand, JobTuningWire.get(key, kind)), key)
    val percent = checkNotNull(speed.values?.singleOrNull()) { "Missing work speed (${speed.result})" }
    val cnc = if (setup.identity.workType == WorkType.CNC) query(ReadOnlyCommands.cncStatus(key)) else null
    val laser = if (cnc == null) query(MachineInformationCommands.laserStatus(key)) else null
    val safety = if (setup.head.hasLaserSafetySensor) laserSafetyReports.value.fresh() else null
    check((cnc?.status ?: laser?.status) == 2 && (safety == null || safety.key == key))
    check(controllerReports.value.fresh().mode == phase.machiningMode()) { "Controller mode changed" }
    return MachiningTelemetry(setup, phase, coordinates, percent, cnc, laser, safety, observed).also { check(it.fresh) }
}
