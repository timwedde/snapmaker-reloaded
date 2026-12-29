package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.job.XyCalibrationState
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import kotlin.math.roundToInt

/** X is a draft. Only the final confirmation commits both offsets to the controller. */
@Composable
internal fun XyCorrectionRuler(state: XyCalibrationState, enabled: Boolean, actions: XyCalibrationActions) {
    var xAxis by rememberSaveable { mutableStateOf(true) }
    var help by rememberSaveable { mutableStateOf(true) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val offsets = state.offsets ?: return
    val axis = if (xAxis) "X" else "Y"
    val index = if (xAxis) offsets.xIndex else offsets.yIndex
    val checkPrint = state.fdm?.extruders?.all { it.nozzleDiameter == 0.4 } == true
    if (help) StockAlertDialog(onDismissRequest = { help = false },
        title = { Text(stringResource(R.string.guide_a400_remove_calibration_models_title)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val pair = state.fdm?.extruders?.sortedBy { it.index }
                if (pair != null && pair.size == 2) XyPatternPreview(Modifier.fillMaxWidth().height(300.dp),
                    pair[0].nozzleDiameter, pair[1].nozzleDiameter)
                Text(stringResource(R.string.guide_a400_remove_calibration_models_content))
            }
        },
        confirmButton = { TextButton({ help = false }) { Text(stringResource(R.string.confirm_adjustment)) } })
    if (confirm) StockAlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(if (xAxis) R.string.guide_calibration_a400_leveling_xy_x_value_confirm_dialog_title
            else R.string.guide_calibration_a400_leveling_xy_y_value_confirm_dialog_title)) },
        text = {
            Column {
                Text(stringResource(R.string.xy_index, axis, index))
                Text(stringResource(if (xAxis) R.string.guide_calibration_a400_leveling_xy_x_value_confirm_dialog_content
                    else R.string.guide_calibration_a400_leveling_xy_y_value_confirm_dialog_content))
                if (!xAxis) Text(stringResource(R.string.xy_apply_help))
            }
        },
        confirmButton = { TextButton({
            confirm = false
            if (xAxis) xAxis = false else actions.applyCorrection()
        }, enabled = enabled) { Text(stringResource(R.string.lsr_save)) } },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } })
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(when {
            xAxis && checkPrint -> R.string.guide_calibration_a400_leveling_xy_content_x
            xAxis -> R.string.guide_calibration_a400_leveling_xy_content_x_4
            checkPrint -> R.string.guide_calibration_a400_leveling_xy_content_y
            else -> R.string.guide_calibration_a400_leveling_xy_content_y_4
        }), style = MaterialTheme.typography.titleLarge)
        Ruler(axis, index, enabled) { next ->
            if (xAxis) actions.selectCorrection(next, offsets.yIndex) else actions.selectCorrection(offsets.xIndex, next)
        }
        Text(stringResource(if (xAxis) R.string.guide_calibration_a400_leveling_x_msg else R.string.guide_calibration_a400_leveling_y_msg))
        Text(stringResource(R.string.xy_corrections_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TextButton({ help = true }) { Text(stringResource(R.string.guide_a400_remove_calibration_models_title)) }
            Spacer(Modifier.weight(1f))
            if (!xAxis) StockSecondaryButton({ xAxis = true }, enabled = enabled) { Text(stringResource(R.string.stock_back)) }
            StockPrimaryButton({ confirm = true }, enabled = enabled) { Text(stringResource(R.string.stock_next)) }
        }
    }
}

/** Stock SlidingRulerView has 21 stops, 47dp apart, with a longer mark every five stops. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Ruler(axis: String, index: Int, enabled: Boolean, select: (Int) -> Unit) {
    val sliderState = remember(axis, index, enabled) {
        SliderState(value = index.toFloat(), steps = 19, trackRange = -10f..10f)
    }
    val draft = sliderState.value.roundToInt()
    Box(Modifier.widthIn(max = 1184.dp).fillMaxWidth().height(327.dp)
        .background(Color(0xFF212121), RoundedCornerShape(12.dp)), contentAlignment = Alignment.TopCenter) {
        Slider(state = sliderState, onValueChange = { sliderState.value = it.roundToInt().toFloat() },
            onValueChangeFinished = { val chosen = sliderState.value.roundToInt(); if (chosen != index) select(chosen) },
            enabled = enabled, modifier = Modifier.widthIn(max = 1068.dp).fillMaxWidth().padding(top = 24.dp),
            thumb = { Image(painterResource(R.drawable.ic_a400_xy_calibration_traveling_scale), null, Modifier.width(128.dp).height(317.dp)) },
            track = {
                Canvas(Modifier.fillMaxWidth().height(300.dp)) {
                    val color = Color(0xFFC9C9C9)
                    val bottom = 164.dp.toPx()
                    for (i in 0..20) {
                        val x = i * size.width / 20
                        val top = if (i % 5 == 0) 4.dp else 47.dp
                        drawLine(color, Offset(x, top.toPx()), Offset(x, bottom), 8.dp.toPx(), StrokeCap.Round)
                    }
                    drawLine(color, Offset(0f, bottom), Offset(size.width, bottom), 8.dp.toPx())
                }
            })
        Text(stringResource(R.string.xy_index, axis, draft), Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp))
    }
}
