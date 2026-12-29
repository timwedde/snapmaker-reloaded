package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.settings.NumberInput

@Composable
internal fun MachiningJogPane(machine: MachiningMachine, content: @Composable ColumnScope.() -> Unit) {
    Row(Modifier.fillMaxSize().padding(18.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(Modifier.width(770.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(14.dp)) {
            MotionSetup(machine)
            MachiningJog(machine, idleMotion)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp), content = content)
    }
}

internal fun laserCalibrationIllustration(headId: Int, rotary: Boolean): Int = if (rotary) when (headId) {
    2 -> R.drawable.stock_laser_rotary_1_6w
    14 -> R.drawable.stock_laser_rotary_10w
    23 -> R.drawable.stock_laser_rotary_2w
    else -> R.drawable.stock_laser_rotary_20w
} else when (headId) {
    14 -> R.drawable.stock_laser_platform_10w
    23 -> R.drawable.stock_laser_platform_2w
    else -> R.drawable.stock_laser_platform_40w
}

@Composable
internal fun LaserCalibration(machine: MachiningMachine) {
    val rotary = machine.rotary != null
    val id = machine.head.deviceId
    val contactAvailable = rotary || id != 2
    var contact by remember(machine) { mutableStateOf(contactAvailable) }
    MachiningJogPane(machine) {
        val label = stringResource(if (rotary) R.string.lsr_center else R.string.lsr_platform)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (contactAvailable) FilterChip(contact, stockClick({ contact = true }), { Text(label) },
                Modifier.heightIn(min = 60.dp), enabled = !machine.busy)
            FilterChip(!contact, stockClick({ contact = false }), { Text(stringResource(R.string.lsr_adjust)) },
                Modifier.heightIn(min = 60.dp), enabled = !machine.busy)
        }
        if (contact) LaserContact(machine, label) else LaserFocus(machine)
        if (id in cameraHeads && !rotary) {
            HorizontalDivider()
            LaserCamera(machine)
        }
    }
}

@Composable
internal fun LaserContact(machine: MachiningMachine, label: String, verified: (() -> Unit)? = null) {
    val head = machine.head
    val initial = machine.snapshot.coordinates
    val rotary = machine.rotary != null
    val field = if (rotary) LaserField.CENTER else LaserField.PLATFORM
    val status = machine.laser()
    val current = status?.let(field::reported)
    var diameter by remember(machine) { mutableStateOf("") }
    var result by remember(machine) { mutableStateOf<FixedPoint?>(null) }
    val height = laserHeight(head.deviceId, initial, rotary, diameter)
    val adjustFocus = !rotary && head.deviceId == 14 && status != null && status.focalLengthWord != 10000
    if (rotary) {
        Text(stringResource(R.string.lsr_mount))
        NumberInput(diameter, { diameter = it; result = null }, stringResource(R.string.lsr_diameter),
            Modifier.fillMaxWidth(), enabled = !machine.busy)
    }
    Image(painterResource(laserCalibrationIllustration(head.deviceId, rotary)), null, Modifier.fillMaxWidth().height(178.dp))
    Text(stringResource(when {
        rotary && head.deviceId in crosslightHeads -> R.string.lsr_card
        rotary -> R.string.lsr_touch
        head.deviceId == 14 -> R.string.lsr_target
        else -> R.string.lsr_lever
    }))
    Text(stringResource(R.string.lsr_value, current?.single()?.let { "${it.units} mm" } ?: "—"))
    Text(stringResource(R.string.lsr_contact, height?.let { "${it.units} mm" } ?: "—"),
        style = MaterialTheme.typography.titleLarge)
    if (adjustFocus) {
        // Stock writes platform and focal length separately. Keep the two outcomes distinct.
        Text(stringResource(R.string.lsr_pair))
        LaserAction(machine, stringResource(R.string.lsr_focus10), stringResource(R.string.lsr_replace,
            stringResource(R.string.lsr_focus), "${FixedPoint(status.focalLengthWord).units} mm", "10 mm"),
            machine.canAdjustLaser()) {
            machine.writeLaserSetting(it, LaserField.FOCUS, LaserField.FOCUS.reported(status), listOf(FixedPoint(10000)))
        }
    } else if (verified != null && height != null && current?.single() == height) {
        LaserAction(machine, stringResource(R.string.machining_setup_verify),
            stringResource(R.string.lsr_contact, "${height.units} mm"), machine.canAdjustLaser()) { wire ->
            val fresh = wire.laserOffStatus(head.key)
            machiningCheck(field.reported(fresh) == current, R.string.lsr_setting_changed)
            machiningCheck(wire.query(ReadOnlyCommands.coordinates()) == initial, R.string.lsr_contact_changed)
            if (!rotary && head.deviceId == 14) machiningCheck(fresh.focalLengthWord == 10000, R.string.lsr_pair)
            machine.guard()
            verified()
        }
    } else {
        LaserAction(machine, stringResource(R.string.lsr_save),
            stringResource(R.string.lsr_replace, label, "${current?.single()?.units} mm", "${height?.units} mm"),
            height != null && current != null && machine.canAdjustLaser() && height != current.single()) {
            result = null
            val value = checkNotNull(height)
            machine.writeLaserSetting(it, field, checkNotNull(current), listOf(value), initial)
            result = value
            if (verified != null) {
                machine.guard()
                verified()
            }
        }
    }
    LaserResult(machine, result?.let { stringResource(R.string.lsr_verified, "${it.units} mm") })
}

@Composable
private fun LaserFocus(machine: MachiningMachine) {
    val head = machine.head
    val rotary = machine.rotary != null
    val initial = machine.snapshot.coordinates
    val status = machine.laser()
    var stock by remember(machine) { mutableStateOf("") }
    var saved by remember(machine) { mutableStateOf<CoordinateInfo?>(null) }
    if (head.deviceId in cameraHeads) {
        Text(stringResource(R.string.lsr_focus) + " · " + (status?.let { "${FixedPoint(it.focalLengthWord).units} mm" } ?: "—"))
        Text(stringResource(R.string.lsr_cached))
    }
    if (head.deviceId == 2) {
        if (rotary || !machine.guardedLaserOutput) {
            Text(stringResource(R.string.lsr_manual))
            LaserResult(machine, null)
        } else ManualFocusSweep(machine)
        return
    }
    NumberInput(stock, { stock = it; saved = null },
        stringResource(if (rotary) R.string.lsr_diameter else R.string.lsr_thickness),
        Modifier.fillMaxWidth(), enabled = !machine.busy)
    val estimate = status?.focusEstimate(head.deviceId, rotary, stock)
    Text(stringResource(R.string.lsr_estimate, estimate?.let { "${it.units} mm" } ?: "—"),
        style = MaterialTheme.typography.titleLarge)
    Text(stringResource(R.string.lsr_origin_note))
    val ready = initial.validFrame() && initial.homed && initial.coordinateSystem == 1
    LaserAction(machine, stringResource(R.string.lsr_origin),
        stringResource(R.string.lsr_origin_confirm, estimate?.units ?: 0.0),
        ready && machine.canAdjustLaser() && estimate != null) { wire ->
        saved = null
        val target = checkNotNull(estimate)
        machiningCheck(wire.laserOffStatus(head.key).focusEstimate(head.deviceId, rotary, stock) == target,
            R.string.lsr_setting_changed)
        machiningCheck(target.units <= wire.query(ReadOnlyCommands.machineDimensions()).length(MotionAxis.Z),
            R.string.lsr_out_of_range)
        val z = FixedPoint.fromUnits(initial.machinePosition(MotionAxis.Z) - target.units)
        saved = machine.originChecked(wire, initial, listOf(AxisPosition(MotionAxis.Z, z)), idleMotion)
    }
    LaserResult(machine, if (saved == initial) stringResource(R.string.lsr_origin_done) else null)
}
