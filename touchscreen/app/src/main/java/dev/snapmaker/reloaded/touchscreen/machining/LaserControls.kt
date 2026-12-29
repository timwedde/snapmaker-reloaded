package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R

internal fun MachiningMachine.laser() = snapshot.lasers.singleOrNull { it.key == head.key && it.status == 2 }
internal fun MachiningMachine.canAdjustLaser() = idle && !busy && laser()?.outputZero() == true

internal suspend fun ControllerSession.laserOffStatus(key: Int): LaserStatus =
    query(MachineInformationCommands.laserStatus(key)).also { machiningCheck(it.outputZero(), R.string.lsr_zero_unverified) }

internal suspend fun <T : Any> ControllerSession.laserRead(query: ControllerQuery<ControllerReply<T>>): T {
    val reply = query.decodeResponse(request(query.commandSet, query.commandId, query.payload))
    machiningCheck(reply.result == 0, R.string.lsr_query_failed, reply.result)
    return checkNotNull(reply.value)
}

@Composable
internal fun LaserAction(machine: MachiningMachine, label: String, detail: String,
    enabled: Boolean, action: suspend (ControllerSession) -> Unit) {
    var confirming by remember(machine.head, machine.rotary, detail, enabled, machine.snapshot.coordinates) {
        mutableStateOf(false)
    }
    StockPrimaryButton({ confirming = true }, enabled = enabled) { Text(label) }
    if (confirming && enabled) StockConfirmDialog(label, detail, stringResource(R.string.confirm_adjustment),
        { confirming = false; machine.perform { action(it) } }, { confirming = false }, useStockButtons = true)
}

@Composable
internal fun LaserResult(machine: MachiningMachine, result: String?) {
    when {
        machine.busy -> LinearProgressIndicator()
        machine.error != null -> Text(machine.errorText().orEmpty(), color = MaterialTheme.colorScheme.error)
        result != null -> Text(result, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun LaserControls(machine: MachiningMachine) {
    val head = machine.head
    val key = head.key
    val status = machine.laser()
    val safety = machine.snapshot.laserSafety.singleOrNull { it.key == key }
    val lock = machine.snapshot.laserLocks[key]?.enabled
    val cross = head.deviceId in crosslightHeads
    var result by remember(head, machine.mode) { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.lsr_power), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
            StockSecondaryButton({
                result = 0
                machine.perform(stopping = true) { wire ->
                    machine.send(wire, LaserCommands.power(key, FixedPoint(0)), stopping = true)
                    wire.laserOffStatus(key)
                    result = R.string.lsr_zero
                }
            }) { Text(stringResource(R.string.lsr_stop), color = MaterialTheme.colorScheme.error) }
        }
        Text(if (status == null) "—" else stringResource(R.string.lsr_report, status.currentPower, status.targetPower),
            style = MaterialTheme.typography.headlineSmall)
        if (safety != null) Text(stringResource(R.string.lsr_angles,
            safety.temperature, safety.pitch, safety.roll, safety.state))
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            val state = when (lock) {
                true -> stringResource(R.string.locked)
                false -> stringResource(R.string.unlocked)
                null -> "—"
            }
            Text(stringResource(R.string.laser_lock) + " · " + state, Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge)
            LaserAction(machine, stringResource(R.string.lsr_lock), stringResource(R.string.lsr_lock_info),
                machine.canAdjustLaser() && lock == false) { wire ->
                result = 0
                wire.laserOffStatus(key)
                machine.send(wire, LaserCommands.softwareLock(key, true))
                machiningCheck(wire.query(ReadOnlyCommands.laserSafetyLock(key)).enabled, R.string.lsr_lock_unverified)
                result = R.string.locked
            }
        }
        Text(stringResource(R.string.laser_lock_help))
        if (cross || head.deviceId == 14) {
            HorizontalDivider()
            Text(stringResource(if (cross) R.string.lsr_cross else R.string.lsr_light),
                style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                if (cross) StockSecondaryButton({
                    result = 0
                    machine.perform { wire ->
                        result = if (wire.laserRead(LaserCommands.readCrosslight(key))) R.string.lsr_cross_on
                            else R.string.lsr_cross_off
                    }
                }, enabled = machine.idle && !machine.busy) { Text(stringResource(R.string.lsr_read)) }
                StockSecondaryButton({
                    result = 0
                    machine.perform(stopping = true) { wire ->
                        machine.send(wire, if (cross) LaserCommands.crosslight(key, false)
                            else LaserCommands.focusAssistLight(key, false), stopping = true)
                        if (cross) machiningCheck(!wire.laserRead(LaserCommands.readCrosslight(key)), R.string.lsr_cross_unverified)
                        result = if (cross) R.string.lsr_cross_off else R.string.lsr_light_ack
                    }
                }, enabled = !machine.busy) { Text(stringResource(R.string.lsr_off)) }
                LaserAction(machine, stringResource(R.string.lsr_on),
                    stringResource(if (cross) R.string.lsr_cross_notice else R.string.lsr_light_notice),
                    machine.canAdjustLaser()) { wire ->
                    result = 0
                    wire.laserOffStatus(key)
                    machine.send(wire, if (cross) LaserCommands.crosslight(key, true)
                        else LaserCommands.focusAssistLight(key, true))
                    if (cross) machiningCheck(wire.laserRead(LaserCommands.readCrosslight(key)), R.string.lsr_cross_unverified)
                    result = if (cross) R.string.lsr_cross_on else R.string.lsr_light_ack
                }
            }
        }
        LaserResult(machine, if (result != 0) stringResource(result) else null)
    }
}
