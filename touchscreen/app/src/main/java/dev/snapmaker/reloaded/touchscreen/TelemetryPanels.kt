package dev.snapmaker.reloaded.touchscreen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.protocol.*
import java.util.Locale

@Composable
internal fun ControllerPanel(product: ProductInfo, state: ControllerStateReport?) {
    Panel(stringResource(R.string.controller)) {
        Text(product.firmwareVersion, style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.product_details, product.model, product.hardwareVersion, product.productSerialNumber))
        Text(if (state == null) stringResource(R.string.controller_state_unreported)
            else stringResource(R.string.controller_state_reported, state.mode?.let { controllerModeName(it) }
                ?: stringResource(R.string.controller_state_unknown, state.rawState)))
        state?.let { Text(stringResource(if (it.motionQueued) R.string.planner_queue_present else R.string.planner_queue_empty)) }
        Text(stringResource(R.string.telemetry_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun CoordinatesPanel(coordinates: CoordinateInfo) {
    Panel(stringResource(R.string.coordinates)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            coordinates.coordinates.forEach { axis ->
                Column(Modifier.weight(1f)) {
                    Text(axisName(axis.axis), color = MaterialTheme.colorScheme.onSurface)
                    Text(format(axis.value), style = MaterialTheme.typography.headlineMedium)
                    Text(if (axis.axis in 3..5) "°" else "mm", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Text(stringResource(if (coordinates.homed) R.string.homed else R.string.not_homed))
        Text(stringResource(R.string.coordinate_system, coordinates.coordinateSystem))
    }
}

@Composable
internal fun TemperaturesPanel(fdm: List<FdmStatus>, beds: List<BedStatus>) {
    Panel(stringResource(R.string.temperatures)) {
        if (fdm.isEmpty() && beds.isEmpty()) Text(stringResource(R.string.no_temperature_modules))
        fdm.forEach { head -> head.extruders.forEach { extruder ->
            Reading(stringResource(R.string.extruder_label, head.key, extruder.index),
                stringResource(R.string.temperature_value, format(extruder.currentTemperature), format(extruder.targetTemperature)))
        } }
        beds.forEach { bed -> bed.zones.forEach { zone ->
            Reading(stringResource(R.string.bed_label, bed.key, zone.index),
                stringResource(R.string.temperature_value, format(zone.currentTemperature), zone.targetTemperature.toString()))
        } }
    }
}

@Composable
internal fun CncPanel(heads: List<CncStatus>) {
    Panel(stringResource(R.string.cnc_status)) {
        heads.forEach { head ->
            Reading(stringResource(R.string.module_key, head.key), stringResource(R.string.cnc_rpm, head.currentRpm, head.targetRpm))
            Reading(stringResource(R.string.power), stringResource(R.string.percent_pair, head.currentPower, head.targetPower))
            Reading(stringResource(R.string.run_state), head.runState.toString())
        }
    }
}

@Composable
internal fun EnclosuresPanel(enclosures: List<EnclosureStatus>) {
    Panel(stringResource(R.string.enclosure_status)) {
        enclosures.forEach { enclosure ->
            Reading(stringResource(R.string.module_key, enclosure.key), stringResource(if (enclosure.doorOpen) R.string.door_open else R.string.door_closed))
            Reading(stringResource(R.string.enclosure_light), stringResource(R.string.percent, enclosure.lightLevel))
            Reading(stringResource(R.string.fan_speed), stringResource(R.string.percent, enclosure.fanSpeed))
        }
    }
}

@Composable
internal fun PurifiersPanel(purifiers: List<PurifierStatus>) {
    Panel(stringResource(R.string.purifier_status)) {
        purifiers.forEach { purifier ->
            Reading(stringResource(R.string.module_key, purifier.key), stringResource(if (purifier.fanWorking) R.string.fan_running else R.string.fan_stopped))
            Reading(stringResource(R.string.filter), stringResource(if (purifier.filterPresent) R.string.filter_present else R.string.filter_absent))
            Reading(stringResource(R.string.filter_lifetime), purifier.filterLifetimeLevel.toString())
        }
    }
}

@Composable
internal fun LaserLocksPanel(locks: Map<Int, LaserSafetyLock>) {
    Panel(stringResource(R.string.laser_lock)) {
        locks.forEach { (key, lock) -> Reading(stringResource(R.string.module_key, key),
            stringResource(if (lock.enabled) R.string.locked else R.string.unlocked)) }
        Text(stringResource(R.string.laser_lock_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ModulesPanel(modules: List<ModuleInfo>) {
    Panel(stringResource(R.string.modules, modules.size)) {
        modules.forEach { module ->
            Reading(moduleName(module.deviceId), stringResource(R.string.module_details, module.key, module.status, module.firmwareVersion))
        }
    }
}

@Composable
internal fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp)).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        content()
    }
}

@Composable
private fun Reading(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.weight(1f))
        Text(value, Modifier.weight(1f), fontWeight = FontWeight.Medium)
    }
}

private fun format(value: Double) = String.format(Locale.getDefault(), "%.2f", value)
private fun axisName(axis: Int) = when (axis) { 0 -> "X"; 1 -> "Y"; 2 -> "Z"; 3 -> "A"; 4 -> "B"; 5 -> "C"; 6 -> "X2"; else -> "#$axis" }

@Composable
internal fun moduleName(deviceId: Int): String = stringResource(when (deviceId) {
    0 -> R.string.module_fdm_single
    1, 15 -> R.string.module_cnc
    2 -> R.string.module_laser_1_6
    5, 16 -> R.string.enclosure_status
    6 -> R.string.module_rotary
    7 -> R.string.purifier_status
    8, 517 -> R.string.module_emergency
    13 -> R.string.module_fdm_dual
    14 -> R.string.module_laser_10
    19 -> R.string.module_laser_20
    20 -> R.string.module_laser_40
    23 -> R.string.module_laser_2
    24 -> R.string.module_remote
    515 -> R.string.module_bed
    516 -> R.string.module_axes
    else -> R.string.module_key
}, deviceId)

@Composable
private fun controllerModeName(mode: ControllerMode): String = stringResource(when (mode) {
    ControllerMode.IDLE -> R.string.controller_mode_idle
    ControllerMode.STARTING -> R.string.controller_mode_starting
    ControllerMode.PRINTING -> R.string.controller_mode_printing
    ControllerMode.PAUSING -> R.string.controller_mode_pausing
    ControllerMode.PAUSED -> R.string.controller_mode_paused
    ControllerMode.STOPPING -> R.string.controller_mode_stopping
    ControllerMode.STOPPED -> R.string.cnc_off
    ControllerMode.FINISHING -> R.string.controller_mode_finishing
    ControllerMode.COMPLETED -> R.string.controller_mode_completed
    ControllerMode.RECOVERING -> R.string.controller_mode_recovering
    ControllerMode.RESUMING -> R.string.controller_mode_resuming
    ControllerMode.EMERGENCY_STOP -> R.string.module_emergency
    ControllerMode.POWER_LOSS -> R.string.controller_mode_power_loss
    ControllerMode.REPLACING_PARTS -> R.string.controller_mode_replacing_parts
    ControllerMode.XY_CALIBRATION -> R.string.controller_mode_xy_calibration
    ControllerMode.XY_CALIBRATION_PRINTING -> R.string.controller_mode_xy_calibration_printing
    ControllerMode.AUTO_BED_LEVELING -> R.string.controller_mode_auto_bed_leveling
    ControllerMode.MANUAL_BED_LEVELING -> R.string.controller_mode_manual_bed_leveling
    ControllerMode.AUTO_BED_DETECTION -> R.string.controller_mode_auto_bed_detection
    ControllerMode.MANUAL_BED_DETECTION -> R.string.controller_mode_manual_bed_detection
    ControllerMode.PROBE_CALIBRATION -> R.string.controller_mode_probe_calibration
    ControllerMode.THICKNESS_DETECTION -> R.string.controller_mode_thickness_detection
    ControllerMode.PLATFORM_DETECTION -> R.string.controller_mode_platform_detection
    ControllerMode.CAMERA_CAPTURE -> R.string.controller_mode_camera_capture
    ControllerMode.FOCAL_LENGTH_DETECTION -> R.string.controller_mode_focal_length_detection
    ControllerMode.ROTARY_CENTER_DETECTION -> R.string.controller_mode_rotary_center_detection
    ControllerMode.LASER_CALIBRATION_PRINTING -> R.string.controller_mode_laser_calibration_printing
    ControllerMode.CNC_CALIBRATION -> R.string.controller_mode_cnc_calibration
    ControllerMode.APP_UPGRADE -> R.string.controller_mode_app_upgrade
    ControllerMode.FIRMWARE_UPGRADE -> R.string.controller_mode_firmware_upgrade
})
