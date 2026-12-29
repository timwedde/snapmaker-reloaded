package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.CncCommands
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.jobs.ControlDial
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean

private suspend fun MachiningMachine.stopCnc(wire: ControllerSession) {
    send(wire, CncCommands.enabled(head.key, false), stopping = true)
    withTimeout(10_000) {
        while (!wire.query(ReadOnlyCommands.cncStatus(head.key)).stopped()) delay(250)
    }
    spindleStopped()
}

internal suspend fun MachiningMachine.stageTarget(wire: ControllerSession, expected: CncStatus, target: Int) {
    val spindle = CncSpindle.forDevice(head.deviceId)
    val query = ReadOnlyCommands.cncStatus(head.key)
    check(spindle.accepts(target) && expected.stopped() && wire.query(query) == expected)
    if (expected.controlMode != spindle.mode.wireValue) {
        check(spindle == CncSpindle.HIGH_POWER && expected.controlMode == 0)
        send(wire, CncCommands.mode(head.key, spindle.mode))
        // The 200 W module reports the new mode in hp_cnc_callback_update_info, after the ACK.
        withTimeout(3_000) {
            while (true) {
                val current = wire.query(query)
                check(current.stopped())
                if (current.controlMode == spindle.mode.wireValue) break
                check(current.controlMode == expected.controlMode)
                delay(150)
            }
        }
    }
    send(wire, spindle.setTarget(head.key, target))
    val updated = wire.query(query)
    machiningCheck(updated.stopped() && updated.controlMode == spindle.mode.wireValue &&
        spindle.target(updated) == target.toLong(), R.string.mc_target)
}

internal suspend fun MachiningMachine.startCnc(wire: ControllerSession, target: Int, enclosureKey: Int,
    visible: AtomicBoolean) {
    val spindle = CncSpindle.forDevice(head.deviceId)
    val query = ReadOnlyCommands.cncStatus(head.key)
    val door = wire.query(ReadOnlyCommands.enclosureStatus(enclosureKey))
    check(spindle.canStart(head.key, target, wire.query(query), door) && visible.get())
    monitorSpindle(wire) { stopCnc(it) }
    try {
        check(visible.get())
        send(wire, CncCommands.enabled(head.key, true))
        val observed = wire.query(query)
        check(visible.get() && observed.status == 2 && observed.runState == 1 &&
            observed.controlMode == spindle.mode.wireValue && spindle.target(observed) == target.toLong())
    } catch (failure: Throwable) {
        // An ACK timeout can leave the spindle enabled.
        withContext(NonCancellable) { stopCnc(wire) }
        throw failure
    }
}

@Composable
internal fun CncConfirm(title: String, description: String, close: () -> Unit, confirm: () -> Unit) {
    StockConfirmDialog(title, description, stringResource(R.string.confirm_adjustment), { close(); confirm() }, close, useStockButtons = true)
}

@Composable
internal fun CncControls(machine: MachiningMachine) {
    val head = machine.head
    val spindle = CncSpindle.forDevice(head.deviceId)
    var session by remember(machine) { mutableStateOf<AtomicBoolean?>(null) }
    LifecycleResumeEffect(machine) {
        val token = AtomicBoolean(true)
        session = token
        onPauseOrDispose {
            token.set(false)
            session = null
            machine.stopSpindleOnExit()
        }
    }
    val visible = session
    val status = machine.snapshot.cnc.singleOrNull { it.key == head.key }
    val enclosure = machine.snapshot.enclosures.singleOrNull()
    val settings = spindle.settings
    val reported = status?.let(spindle::target)
    var target by remember(head, reported) {
        mutableIntStateOf(reported?.takeIf { it in 0..18000 && spindle.accepts(it.toInt()) }?.toInt() ?: settings.first)
    }
    val unit = if (spindle == CncSpindle.HIGH_POWER) "RPM" else "%"
    val editable = visible != null && machine.idle && !machine.busy && status?.stopped() == true
    val staged = status?.controlMode == spindle.mode.wireValue && reported == target.toLong()
    val ready = editable && spindle.canStart(head.key, target, status, enclosure)
    var confirming by remember(visible, target, ready, enclosure?.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.cnc_status), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
            StockSecondaryButton({ machine.perform(stopping = true) { machine.stopCnc(it) } },
                enabled = machine.busy || machine.spindleArmed || status?.stopped() != true) {
                Text(stringResource(R.string.cnc_stop), color = MaterialTheme.colorScheme.error)
            }
        }
        if (machine.busy) LinearProgressIndicator()
        machine.errorText()?.let { Text(it, color = MaterialTheme.colorScheme.error, maxLines = 2) }
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            StockSecondaryButton({ target -= settings.step }, enabled = editable && target > settings.first) { Text("−") }
            Box(Modifier.sizeIn(maxWidth = 570.dp, maxHeight = 570.dp).aspectRatio(1f),
                contentAlignment = Alignment.Center) {
                val current = status?.takeIf { it.runState == 1 && it.status == 2 }?.let {
                    if (spindle == CncSpindle.HIGH_POWER) it.currentRpm.toDouble() else it.currentPower.toDouble()
                }
                ControlDial(stringResource(R.string.cnc_status), settings.first, settings.last, settings.step, 21,
                    target, target, current, editable, settings.first.toString(), settings.last.toString(),
                    change = { target = it })
                Column(Modifier.fillMaxWidth(.65f), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(when {
                        status?.stopped() == true && !machine.spindleArmed && !machine.busy -> R.string.cnc_off
                        status?.runState == 1 && status.status == 2 -> R.string.cnc_on
                        else -> R.string.cnc_unverified
                    }), style = MaterialTheme.typography.titleLarge)
                    Text("$target $unit", style = MaterialTheme.typography.displaySmall)
                    if (status != null) {
                        Text(stringResource(R.string.cnc_actual, status.currentRpm, status.currentPower))
                        Text(stringResource(R.string.cnc_requested, status.targetRpm, status.targetPower))
                    }
                }
            }
            StockSecondaryButton({ target += settings.step }, enabled = editable && target < settings.last) { Text("+") }
        }
        if (editable && staged && target > 0 && !ready) Text(stringResource(R.string.cnc_door))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            StockSecondaryButton({
                val requested = target
                if (status != null) machine.perform { machine.stageTarget(it, status, requested) }
            }, enabled = editable && !staged) { Text(stringResource(R.string.cnc_stage)) }
            StockPrimaryButton({ confirming = true }, enabled = ready) { Text(stringResource(R.string.cnc_start)) }
        }
    }
    if (confirming && ready && enclosure != null) {
        val confirmed = target
        CncConfirm(stringResource(R.string.cnc_start), stringResource(R.string.cnc_warning, "$confirmed $unit"),
            { confirming = false }) {
            machine.perform { machine.startCnc(it, confirmed, enclosure.key, visible) }
        }
    }
}
