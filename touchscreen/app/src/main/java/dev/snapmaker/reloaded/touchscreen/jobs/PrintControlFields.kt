package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.job.FilamentRefillGuidance
import dev.snapmaker.reloaded.job.FilamentRefillStep
import dev.snapmaker.reloaded.touchscreen.R
import kotlin.math.roundToInt

@Composable
internal fun AdjustmentEditor(label: String?, current: List<Int>, range: IntRange, unit: String,
    enabled: Boolean, confirm: (Int) -> Unit) {
    var draft by remember(current, range) { mutableIntStateOf(current.first().coerceIn(range)) }
    if (label != null) Text(label, style = MaterialTheme.typography.titleMedium)
    val readback = current.distinct().joinToString("$unit / ") + unit
    Text(stringResource(R.string.adjustment_confirmed, readback),
        Modifier.padding(top = if (label == null) 56.dp else 0.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 24.sp)
    Row(Modifier.fillMaxWidth().padding(top = if (label == null) 4.dp else 60.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(28.dp)) {
        Slider(value = draft.toFloat(), onValueChange = { draft = it.roundToInt() }, enabled = enabled,
            modifier = Modifier.weight(1f).height(80.dp), valueRange = range.first.toFloat()..range.last.toFloat())
        Text("$draft$unit", style = MaterialTheme.typography.headlineMedium)
    }
    if (current.any { it != draft }) Row(Modifier.fillMaxWidth().padding(top = if (label == null) 298.dp else 80.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally)) {
        StockSecondaryButton(onClick = { draft = current.first().coerceIn(range) }, modifier = Modifier.width(230.dp).height(92.dp),
            enabled = enabled) { Text(stringResource(R.string.cancel)) }
        StockPrimaryButton(onClick = { confirm(draft) }, modifier = Modifier.width(230.dp).height(92.dp),
            enabled = enabled) { Text(stringResource(R.string.confirm_adjustment)) }
    }
}

@Composable
internal fun FilamentRefillControls(guide: FilamentRefillGuidance?, enabled: Boolean, paused: Boolean,
    prepare: () -> Unit, load: () -> Unit,
    fixtures: @Composable (FilamentRefillGuidance, Boolean, Boolean) -> Unit = { _, _, _ -> }) {
    Text(stringResource(R.string.filament_load_help))
    OutlinedButton(stockClick(prepare), enabled = enabled && paused) {
        Text(stringResource(R.string.filament_prepare))
    }
    if (!paused) Text(stringResource(R.string.filament_load_requires_pause))
    if (guide == null) Text(stringResource(R.string.filament_prepare_required))
    else {
        val nozzle = guide.nozzle
        Text(stringResource(if (nozzle.index == 0) R.string.filament_active_left else R.string.filament_active_right))
        Text(stringResource(R.string.filament_load_temperature, nozzle.currentTemperature, nozzle.targetTemperature))
        if (!guide.warm) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(R.string.filament_load_cold))
        } else if (guide.step == FilamentRefillStep.REMOVE || guide.step == FilamentRefillStep.INSERT) {
            val remove = guide.step == FilamentRefillStep.REMOVE
            val dual = guide.extruderCount == 2
            Image(painterResource(when {
                remove && dual -> R.drawable.print_double_extruder_pluck_ilament_644x362
                remove -> R.drawable.print_pluck_ilament_644x362
                dual -> R.drawable.print_double_extruder_insert_ilament_1065x388
                else -> R.drawable.print_insert_ilament_644x362
            }), null, Modifier.fillMaxWidth().height(212.dp))
        } else if (guide.step == FilamentRefillStep.READY) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(stringResource(when (if (guide.warm) guide.step else FilamentRefillStep.HEATING) {
            FilamentRefillStep.HEATING -> R.string.filament_guide_heating
            FilamentRefillStep.REMOVE -> R.string.filament_guide_remove
            FilamentRefillStep.INSERT -> R.string.filament_guide_insert
            FilamentRefillStep.READY -> R.string.filament_guide_ready
            FilamentRefillStep.COMPLETE -> R.string.filament_load_completed
        }))
        Button(stockClick(load), enabled = enabled && paused && guide.canLoad) {
            Text(stringResource(R.string.filament_load))
        }
        fixtures(guide, enabled, paused)
    }
}
