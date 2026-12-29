package dev.snapmaker.reloaded.touchscreen

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.MachineFault

/** Received events are not a complete initial fault inventory or hardware permission. */
@Composable
fun ControllerFaults(observation: FaultObservation?) {
    if (observation == null || (observation.faults.isEmpty() && observation.restrictions.isEmpty())) return
    var selected by remember(observation.faults) { mutableStateOf<MachineFault?>(null) }
    Panel(stringResource(R.string.reported_faults)) {
        observation.faults.forEach { fault ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    fault.copyForDisplay()?.let { Text(stringResource(it.title), style = MaterialTheme.typography.titleMedium) }
                    Text(stringResource(R.string.reported_fault_details, fault.owner, fault.code, fault.level),
                        color = MaterialTheme.colorScheme.error)
                }
                TextButton(stockClick({ selected = fault })) { Text(stringResource(R.string.fr_guide)) }
            }
        }
        if (observation.restrictions.isNotEmpty()) {
            Text(stringResource(R.string.restriction_codes, observation.restrictions.joinToString(", ")))
            RestrictionList(observation.restrictions)
        }
        Text(stringResource(R.string.reported_fault_scope))
    }
    selected?.let { FaultGuide(it, observation.restrictions) { selected = null } }
}

@Composable
private fun RestrictionList(indices: List<Int>) {
    val labels = stringArrayResource(R.array.fr_restrictions_by_index)
    val unknown = stringResource(R.string.fr_unrecognized)
    Text(indices.joinToString("  ·  ") { "$it  ${labels.getOrNull(it) ?: unknown}" })
}

private fun MachineFault.illustration() = when (owner) {
    0, 13 -> when (code) {
        10 -> R.drawable.hotend_replacement_intro
        11 -> R.drawable.fault_pic_warning_filament_runout_120x120
        else -> R.drawable.stock_home_fdm
    }
    1, 15 -> R.drawable.ic_a400_home_cnc_pic
    2, 14 -> R.drawable.ic_a400_home_laser_pic
    19 -> R.drawable.ic_a400_home_laser_20w_pic
    20 -> R.drawable.ic_a400_home_laser_40w_pic
    23 -> R.drawable.ic_a400_home_laser_2w_pic
    5, 16 -> R.drawable.stock_enclosure_pic_enclosure_1064x944
    6 -> R.drawable.fault_pic_dialog_cnc_rotary_set_origin_remind_240x160
    7 -> R.drawable.stock_idle_pic_air_purifier_772x582
    17 -> R.drawable.stock_idle_ic_control_filament_dryer_normal
    515 -> R.drawable.stock_intro_bed
    2050 -> if (code == 9) R.drawable.fault_pic_warning_power_outage_120x120 else R.drawable.ic_pic_a400_error_112x112
    else -> R.drawable.ic_pic_a400_error_112x112
}

@Composable
internal fun FaultGuide(fault: MachineFault, restrictions: List<Int>, back: () -> Unit) {
    val copy = fault.copyForDisplay()
    StockFullscreenDialog(back) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                StockPageHeader(stringResource(R.string.fr_guide), back)
                Row(Modifier.fillMaxSize().padding(horizontal = 54.dp, vertical = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(46.dp)) {
                    Image(painterResource(fault.illustration()), null,
                        Modifier.width(390.dp).height(340.dp).align(Alignment.CenterVertically))
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Text(stringResource(copy?.title ?: R.string.a400_dialog_general_error_warning_title),
                            style = MaterialTheme.typography.headlineMedium)
                        Text(stringResource(R.string.reported_fault_details, fault.owner, fault.code, fault.level),
                            color = MaterialTheme.colorScheme.error)
                        Text(stringResource(copy?.guidance ?: R.string.fr_unknown), style = MaterialTheme.typography.titleLarge)
                        if (restrictions.isNotEmpty()) {
                            HorizontalDivider()
                            Text(stringResource(R.string.fr_restrictions), style = MaterialTheme.typography.titleMedium)
                            RestrictionList(restrictions)
                        }
                        Text(stringResource(R.string.reported_fault_scope), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
