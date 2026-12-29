package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal val aimingHeads = setOf(2, 14, 19, 20)

internal fun laserPasswordMatches(serial: String, input: String) =
    serial.length >= 4 && serial.takeLast(4).none(Char::isWhitespace) &&
        serial.takeLast(4).equals(input, ignoreCase = true)

internal fun EnclosureStatus.permitsLaser(expectedKey: Int) =
    key == expectedKey && status == 2 && !doorOpen &&
        doorChecks.singleOrNull { it.workType == AccessoryWorkType.LASER.wireValue }?.enabled == true

internal fun MachiningMachine.laserGuard(wire: ControllerSession, visible: AtomicBoolean) {
    machiningCheck(visible.get() && head.deviceId in aimingHeads, R.string.mc_head)
    val enclosure = modules.singleOrNull { it.deviceId == 5 || it.deviceId == 16 }
    val door = wire.enclosureReports.value
    val now = System.nanoTime()
    machiningCheck(enclosure?.status == 2 && door != null && now - door.receivedAtNanos in 0..2_000_000_000L &&
        door.records.singleOrNull()?.permitsLaser(enclosure.key) == true, R.string.lsr_door_required)
    // The original 1.6 W head has no 12:A0 subscription.
    if (head.deviceId != 2) {
        val safety = wire.laserSafetyReports.value
        machiningCheck(safety != null && now - safety.receivedAtNanos in 0..2_000_000_000L &&
            safety.records.singleOrNull()?.let { it.key == head.key && it.state == 0 } == true, R.string.lsr_safety_missing)
    }
}

internal suspend fun MachiningMachine.checkLaser(wire: ControllerSession, visible: AtomicBoolean, locked: Boolean) {
    guard()
    laserGuard(wire, visible)
    val enclosure = modules.single { it.deviceId == 5 || it.deviceId == 16 }
    machiningCheck(wire.query(ReadOnlyCommands.enclosureStatus(enclosure.key)).permitsLaser(enclosure.key),
        R.string.lsr_door_required)
    val inventory = wire.query(FaultNotifications.inventory())
    machiningCheck(inventory.faults.isEmpty() && inventory.restrictions.isEmpty(), R.string.mc_faults)
    wire.laserOffStatus(head.key)
    machiningCheck(wire.query(ReadOnlyCommands.laserSafetyLock(head.key)).enabled == locked, R.string.lsr_lock_unverified)
}

internal suspend fun MachiningMachine.unlockLaser(wire: ControllerSession, password: String, visible: AtomicBoolean) {
    machiningCheck(laserPasswordMatches(snapshot.product.productSerialNumber, password), R.string.lsr_password)
    checkLaser(wire, visible, locked = true)
    send(wire, LaserCommands.softwareLock(head.key, false), beforeWrite = { laserGuard(wire, visible) })
    machiningCheck(!wire.query(ReadOnlyCommands.laserSafetyLock(head.key)).enabled, R.string.lsr_lock_unverified)
}

internal suspend fun MachiningMachine.stopLaser(wire: ControllerSession) {
    send(wire, LaserCommands.power(head.key, FixedPoint(0)), stopping = true)
    wire.laserOffStatus(head.key)
    spindleStopped()
}

internal suspend fun MachiningMachine.aimLaser(wire: ControllerSession, visible: AtomicBoolean) {
    // The original 1.6 W module has no configurable weak-power CAN function.
    val level = if (head.deviceId == 2) FixedPoint(500) else LaserField.INDICATOR.read(wire, head.key).single()
    machiningCheck(level.milliunits in LaserField.INDICATOR.range(head.deviceId), R.string.lsr_level_invalid)
    checkLaser(wire, visible, locked = false)
    monitorLaser(wire, visible)
    try {
        send(wire, LaserCommands.power(head.key, level))
        val status = wire.query(MachineInformationCommands.laserStatus(head.key))
        guard()
        machiningCheck(status.status == 2 && status.currentPower == level.units &&
            status.targetPower == status.currentPower, R.string.lsr_level_invalid)
    } catch (failure: Throwable) {
        // A missing acknowledgement can still mean the controller applied the power.
        withContext(NonCancellable) { stopLaser(wire) }
        throw failure
    }
}
