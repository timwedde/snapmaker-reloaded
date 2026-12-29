package dev.snapmaker.reloaded.touchscreen.settings

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.job.JobWire
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.machining.*
import kotlinx.coroutines.*

// The native callback iterates every module. Reject unknown, mixed and offline inventories.
private val resetModules = machiningHeads + setOf(0, 3, 4, 5, 6, 7, 8, 9, 11, 12, 13, 16, 17, 18, 515, 516, 517, 2050)

internal fun List<ModuleInfo>.supportsReset(): Boolean {
    val head = activeHead() ?: return false
    return all { it.status == 2 && it.deviceId in resetModules } && distinctBy { it.key }.size == size &&
        count { it.deviceId == 515 } in (if (head.deviceId in machiningHeads) 0..1 else 1..1) &&
        count { it.deviceId == 517 } <= 1
}

private suspend fun ControllerSession.requireOutputsOff(inventory: List<ModuleInfo>) {
    for (module in inventory) {
        val key = module.key
        when (module.deviceId) {
            0, 13 -> {
                val fdm = query(ReadOnlyCommands.fdmStatus(key))
                check(fdm.key == key && fdm.status == 2 && fdm.extruders.all { it.targetTemperature == 0.0 })
                check(fdm.extruders.map { it.index }.sorted() == if (module.deviceId == 13) listOf(0, 1) else listOf(0))
            }
            in cncHeads -> check(query(ReadOnlyCommands.cncStatus(key)).stopped())
            in laserHeads -> check(query(MachineInformationCommands.laserStatus(key)).outputZero())
            17 -> check(query(ReadOnlyCommands.dryerStatus(key)).let {
                it.status == 2 && it.readings.heating == 0 && it.readings.heaterPower == 0
            })
            515 -> {
                val plate = query(ReadOnlyCommands.bedStatus(key))
                check(plate.key == key && plate.zones.map { it.index }.sorted() == listOf(0, 1) &&
                    plate.zones.all { it.targetTemperature == 0 })
            }
            517 -> check(!query(ReadOnlyCommands.emergencyStopPressed()))
        }
    }
}

private fun ControllerStateReport.idle() = mode == ControllerMode.IDLE && !motionQueued

internal suspend fun resetController(wire: ControllerSession, inventory: List<ModuleInfo>, admitted: () -> Boolean): Int {
    var dispatched = false
    var interrupted = false
    val events = ControllerSession.Events(onControllerState = { if (!it.idle()) interrupted = true },
        onFaults = { interrupted = true })
    fun guard() = synchronized(wire) {
        check(admitted() && wire.connected && !interrupted)
        val report = checkNotNull(wire.controllerReports.value)
        check(report.records.single().idle() && System.nanoTime() - report.receivedAtNanos < 2_000_000_000L)
        wire.faults.value?.let { check(it.emergency == null && it.faults.isEmpty() && it.restrictions.isEmpty()) }
    }
    try {
        guard()
        check(inventory.supportsReset())
        wire.attach(events)
        try {
            check(wire.query(ReadOnlyCommands.productInfo()).model == 3)
            check(wire.query(ReadOnlyCommands.modules()) == inventory)
            val recovery = JobWire.recoveryInfo()
            check(JobWire.decodeRecoveryInfo(wire.request(recovery.commandSet, recovery.commandId, recovery.payload)).result == 208)
            wire.requireOutputsOff(inventory)
            val faults = wire.query(FaultNotifications.inventory())
            check(faults.faults.isEmpty() && faults.restrictions.isEmpty())
            check(withTimeoutOrNull(2000) { wire.nextControllerState() }?.idle() == true)
            check(wire.query(ReadOnlyCommands.modules()) == inventory)
            // A400 SettingsMaintenanceViewModel -> requestMachineFactoryReset(0).
            // hmi_cb_do_factory_reset saves settings before returning the module result.
            val ack = wire.request(1, 0x13, byteArrayOf(0)) {
                guard()
                dispatched = true
            }
            check(ack.contentEquals(byteArrayOf(0)))
            guard()
            return R.string.reset_ack
        } finally {
            withContext(NonCancellable) { wire.detach(events) }
        }
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        return if (dispatched) R.string.reset_uncertain else R.string.reset_blocked
    }
}
