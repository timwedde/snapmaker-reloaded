package dev.snapmaker.reloaded.touchscreen.updates

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintService
import kotlinx.coroutines.withTimeoutOrNull

internal fun MachinePrintService.updateUnclaimed(): Boolean {
    val remote = luban.server.state.value
    return !owner.busy.value && !owner.hasRecord.value && !owner.recoveryMode.value &&
        owner.state.value.phase == JobPhase.EMPTY && !owner.state.value.connected &&
        !luban.busy.value && !remote.busy && !remote.hasClient &&
        (application as ArtisanApplication).emergency.state.value.observation == null
}

private fun ControllerStateReport?.idle() = this?.mode == ControllerMode.IDLE && !motionQueued

/** Check live hardware after the download, while new workflow admission is locked. */
internal suspend fun ControllerSession.updatePreflight(expected: ProductInfo) {
    requireIdleHardware(expected)
    faults.value?.let { check(it.emergency == null && it.faults.isEmpty() && it.restrictions.isEmpty()) }
}

internal suspend fun ControllerSession.requireIdleHardware(expected: ProductInfo, laserOwner: Int? = null) {
    check(expected.model == 3 && expected.hardwareVersion != 255)
    check(query(ReadOnlyCommands.productInfo()) == expected)
    check(withTimeoutOrNull(2500) { nextControllerState() }.idle())
    val modules = query(ReadOnlyCommands.modules())
    if (laserOwner != null) check(modules.count { it.deviceId == laserOwner } == 1)
    for (module in modules) {
        check(module.status == 2)
        when (module.deviceId) {
            0, 13 -> check(query(ReadOnlyCommands.fdmStatus(module.key)).extruders.all { it.targetTemperature == 0.0 })
            515 -> check(query(ReadOnlyCommands.bedStatus(module.key)).zones.all { it.targetTemperature == 0 })
            1, 15 -> check(query(ReadOnlyCommands.cncStatus(module.key)).let { it.currentRpm == 0L && it.currentPower == 0 })
            2, 14, 19, 20, 23 -> check(query(MachineInformationCommands.laserStatus(module.key)).currentPower == 0.0)
            17 -> check(query(ReadOnlyCommands.dryerStatus(module.key)).readings.heating == 0)
            517 -> check(!query(ReadOnlyCommands.emergencyStopPressed()))
        }
    }
    check(withTimeoutOrNull(2500) { nextControllerState() }.idle())
}
