package dev.snapmaker.reloaded.touchscreen.settings

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.job.JobWire
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.*

// The native callback iterates every module. Reject unknown, mixed and offline inventories.
internal fun List<ModuleInfo>.isFdmMachine() =
    all { it.status == 2 && it.deviceId in setOf(0, 3, 4, 5, 7, 8, 11, 12, 13, 16, 17, 18, 515, 516, 517, 2050) } &&
        distinctBy { it.key }.size == size && count { it.deviceId == 0 || it.deviceId == 13 } == 1 &&
        count { it.deviceId == 515 } == 1 && count { it.deviceId == 517 } <= 1

private fun ControllerStateReport.idle() = mode == ControllerMode.IDLE && !motionQueued

internal suspend fun resetFdm(wire: ControllerSession, inventory: List<ModuleInfo>, admitted: () -> Boolean): Int {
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
        check(inventory.isFdmMachine())
        wire.attach(events)
        try {
            check(wire.query(ReadOnlyCommands.productInfo()).model == 3)
            check(wire.query(ReadOnlyCommands.modules()) == inventory)
            val head = inventory.single { it.deviceId == 0 || it.deviceId == 13 }
            val bed = inventory.single { it.deviceId == 515 }
            val fdm = wire.query(ReadOnlyCommands.fdmStatus(head.key))
            check(fdm.key == head.key && fdm.status == 2 && fdm.extruders.all { it.targetTemperature == 0.0 })
            check(fdm.extruders.map { it.index }.sorted() == if (head.deviceId == 13) listOf(0, 1) else listOf(0))
            val plate = wire.query(ReadOnlyCommands.bedStatus(bed.key))
            check(plate.key == bed.key && plate.zones.map { it.index }.sorted() == listOf(0, 1) &&
                plate.zones.all { it.targetTemperature == 0 })
            if (inventory.any { it.deviceId == 517 }) check(!wire.query(ReadOnlyCommands.emergencyStopPressed()))
            val recovery = JobWire.recoveryInfo()
            check(JobWire.decodeRecoveryInfo(wire.request(recovery.commandSet, recovery.commandId, recovery.payload)).result == 208)
            check(withTimeoutOrNull(2000) { wire.nextControllerState() }?.idle() == true)
            check(wire.query(ReadOnlyCommands.modules()) == inventory)
            // A400 SettingsMaintenanceViewModel -> requestMachineFactoryReset(0).
            // hmi_cb_do_factory_reset saves settings before returning the module result.
            val ack = wire.request(1, 0x13, byteArrayOf(0)) {
                guard()
                dispatched = true
            }
            return if (ack.contentEquals(byteArrayOf(0))) R.string.reset_ack else R.string.reset_uncertain
        } finally {
            withContext(NonCancellable) { wire.detach(events) }
        }
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        return if (dispatched) R.string.reset_uncertain else R.string.reset_blocked
    }
}
