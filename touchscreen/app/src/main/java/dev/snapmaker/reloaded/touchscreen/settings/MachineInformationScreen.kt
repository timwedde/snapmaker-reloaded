package dev.snapmaker.reloaded.touchscreen.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.machine.DashboardSnapshot
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.MachineConnection
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import java.text.DecimalFormat

private val LASER_CAM_IDS = setOf(2, 14)
private val LASER_FIRE_IDS = setOf(19, 20)
private val FOUR_COL_IDS = setOf(13, 5, 16, 7, 516)
private val SHORT_CARD_IDS = setOf(5, 16, 7, 516, 6)

/** Stock module cards, with explicit unknowns for fields the controller cannot report. */
@Composable
fun MachineInformationScreen(snapshot: DashboardSnapshot?, connection: MachineConnection?, back: () -> Unit) {
    DisposableEffect(connection) {
        connection?.showMachineInformation(true)
        onDispose { connection?.showMachineInformation(false) }
    }
    val unknown = stringResource(R.string.machine_information_unknown)
    val format = remember { DecimalFormat("0.###") }
    fun number(value: Double?, unit: String) = value?.let { format.format(it) + unit } ?: unknown
    val onLabel = stringResource(R.string.info_all_on)
    val offLabel = stringResource(R.string.info_all_off)
    fun enabled(value: Boolean?) = when (value) { true -> onLabel; false -> offLabel; null -> unknown }
    fun pwm(value: Int?) = value?.let { "$it (PWM)" } ?: unknown
    Column(Modifier.fillMaxSize()) {
        StockPageHeader(stringResource(R.string.machine_information_title), back)
        Column(Modifier.fillMaxSize().settingsScroll(6).padding(start = 48.dp, end = 48.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)) {
            if (snapshot == null) Text(stringResource(R.string.machine_information_disconnected), color = Color(0xFFC9C9C9), fontSize = 28.sp)
            else {
                val ordered = remember(snapshot.modules) {
                    snapshot.modules.sortedWith(compareBy<ModuleInfo> { moduleOrder(it) }.thenBy { it.subIndex }).filter { moduleOrder(it) < 100 }
                }
                ordered.forEach { module ->
                    val live = module.status == 2
                    val fdm = snapshot.fdm.singleOrNull { it.key == module.key }?.takeIf { live }
                    fun extruder(index: Int) = fdm?.extruders?.singleOrNull { it.index == index }
                    fun fan(index: Int) = fdm?.fans?.singleOrNull { it.index == index }?.speed
                    val title = moduleTitle(module)
                    val rows: List<List<Pair<Int, String>>> = when (module.deviceId) {
                        13 -> listOf(listOf(
                            R.string.stock_left_temp to number(extruder(0)?.currentTemperature, "℃"),
                            R.string.stock_right_temp to number(extruder(1)?.currentTemperature, "℃"),
                            R.string.info_a400_machine_info_filament_detect_l_title to enabled(extruder(0)?.filamentStatus?.let { it == 0 }),
                            R.string.info_a400_machine_info_filament_detect_r_title to enabled(extruder(1)?.filamentStatus?.let { it == 0 })),
                            listOf(R.string.info_a400_machine_info_left_part_cooling_fan_title to pwm(fan(0)),
                                R.string.info_a400_machine_info_right_part_cooling_fan_title to pwm(fan(1)),
                                R.string.info_a400_machine_info_heat_dissipation_fan to pwm(fan(2))))
                        0 -> listOf(listOf(R.string.file_detail_nozzle_temp to number(extruder(0)?.currentTemperature, "℃"),
                            R.string.info_a400_machine_info_filament_detect_title to enabled(snapshot.filamentDetectionEnabled[module.key]?.takeIf { live })),
                            listOf(R.string.stock_print_fan to pwm(fan(0)),
                                R.string.info_a400_machine_info_heat_dissipation_fan to pwm(fan(1))))
                        1, 15 -> listOf(listOf(R.string.info_a400_machine_info_spindle_speed_title to pwm(snapshot.cnc.singleOrNull { it.key == module.key && live }?.currentPower)))
                        5, 16 -> {
                            val status = snapshot.enclosures.singleOrNull { it.key == module.key && live }
                            listOf(listOf(R.string.info_all_led_strip_title to pwm(status?.lightLevel),
                                R.string.stock_enclosure_fan to pwm(status?.fanSpeed),
                                R.string.info_all_enclosure_door_title to (status?.doorOpen?.let { stringResource(if (it) R.string.info_all_open else R.string.info_all_closed) } ?: unknown)))
                        }
                        7 -> {
                            val status = snapshot.purifiers.singleOrNull { it.key == module.key && live }
                            listOf(listOf(R.string.info_all_fan_speed to pwm(status?.fanGear),
                                R.string.info_all_cover to unknown,
                                R.string.info_all_filter_detection_title to enabled(status?.filterPresent)))
                        }
                        17 -> {
                            val status = snapshot.dryers.singleOrNull { it.key == module.key && live }?.readings
                            listOf(listOf(R.string.info_all_temperature_title to (status?.chamberTemperature?.let { "$it℃" } ?: unknown),
                                R.string.info_all_rh_title to (status?.humidity?.let { "$it%" } ?: unknown)),
                                listOf(R.string.info_a400_machine_info_heat_circulation_fan_title to unknown,
                                    R.string.dryer_heating to enabled(status?.heating?.let { it == 1 })))
                        }
                        516 -> listOf(listOf(R.string.info_all_limit_switch_title to enabled(snapshot.linear.singleOrNull { it.key == module.key && live }?.endstop)))
                        6 -> emptyList()
                        else -> {
                            val status = snapshot.lasers.singleOrNull { it.key == module.key && live }
                            val safety = snapshot.laserSafety.singleOrNull { it.key == module.key && live }
                            val second = mutableListOf(R.string.info_a400_machine_info_laser_emitter_temp_title to number(safety?.temperature, "℃"))
                            if (module.deviceId in LASER_CAM_IDS) second += R.string.info_a400_machine_info_camera_connection_title to unknown
                            if (module.deviceId in LASER_FIRE_IDS) second += R.string.info_a400_machine_info_fire_sensor_title to (snapshot.fireSensitivity[module.key]?.takeIf { live && it != 65535 }?.toString() ?: unknown)
                            listOf(listOf(R.string.info_a400_machine_info_laser_power_title to number(status?.currentPower, " (PWM)"),
                                R.string.info_a400_machine_info_orientation_detect_title to unknown), second)
                        }
                    }
                    MachineInformationCard(title, rows,
                        columns = if (module.deviceId in FOUR_COL_IDS) 4 else 2,
                        tall = module.deviceId !in SHORT_CARD_IDS)
                }
            }
        }
    }
}

private fun moduleOrder(module: ModuleInfo) = when (module.deviceId) {
    13 -> 0; 0 -> 1; 2 -> 2; 14 -> 3; 19 -> 4; 20 -> 5; 23 -> 6; 17 -> 7; 1, 15 -> 8
    5, 16 -> 9; 7 -> 10; 6 -> 11; 516 -> when (module.subIndex) { 0 -> 12; 1 -> 13; 4 -> 14; 2 -> 15; 5 -> 16; else -> 100 }; else -> 100
}

@Composable
private fun moduleTitle(module: ModuleInfo): String = stringResource(when (module.deviceId) {
    13 -> R.string.info_a400_settings_machine_info_dual_extrusion_module_title
    0 -> R.string.info_a400_settings_machine_info_single_extrusion_module_title
    2 -> R.string.info_a400_settings_machine_info_1600mw_laser_module_title
    14 -> R.string.info_a400_settings_machine_info_10w_laser_module_title
    19 -> R.string.info_a400_settings_machine_info_20w_laser_module_title
    20 -> R.string.info_a400_settings_machine_info_40w_laser_module_title
    23 -> R.string.info_a400_settings_machine_info_2w_laser_module_title
    17 -> R.string.dryer_title
    1, 15 -> R.string.info_a400_settings_machine_info_200w_cnc_module_title
    5, 16 -> R.string.enclosure_status
    7 -> R.string.stock_purifier
    6 -> R.string.info_all_rotary_module
    else -> when (module.subIndex) {
        0 -> R.string.stock_module_axis_x
        1 -> R.string.stock_module_axis_y1
        4 -> R.string.stock_module_axis_y2
        2 -> R.string.stock_module_axis_z1
        else -> R.string.stock_module_axis_z2
    }
})

@Composable
private fun MachineInformationCard(title: String, rows: List<List<Pair<Int, String>>>, columns: Int, tall: Boolean) {
    Surface(Modifier.fillMaxWidth().height(if (tall) 348.dp else 240.dp),
        shape = RoundedCornerShape(16.dp), color = Color(0xFF212121), border = BorderStroke(2.dp, Color(0xFF2E2E2E))) {
        Column(Modifier.padding(vertical = 48.dp)) {
            Row(Modifier.padding(start = 48.dp).height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(12.dp).border(4.dp, Color(0xFF62C864), CircleShape))
                Spacer(Modifier.width(16.dp))
                Text(title, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(24.dp))
            rows.forEachIndexed { index, row ->
                if (index > 0) Spacer(Modifier.height(32.dp))
                Row(Modifier.fillMaxWidth().padding(horizontal = 76.dp)) {
                    repeat(columns) { column ->
                        Column(Modifier.weight(1f)) {
                            row.getOrNull(column)?.let { (label, value) ->
                                Box(Modifier.height(32.dp), contentAlignment = Alignment.CenterStart) {
                                    Text(stringResource(label), color = Color(0xFF6E6E6E), fontSize = 20.sp, lineHeight = 24.sp)
                                }
                                Box(Modifier.height(44.dp), contentAlignment = Alignment.CenterStart) {
                                    Text(value, color = Color(0xFFC9C9C9), fontSize = 28.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
