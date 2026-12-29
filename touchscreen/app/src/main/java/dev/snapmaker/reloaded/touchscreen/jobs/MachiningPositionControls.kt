package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.job.MachiningReview
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.settings.NumberInput

@Composable
private fun ConfirmPosition(label: String, message: String, enabled: Boolean, action: () -> Unit) {
    var confirming by remember(message) { mutableStateOf(false) }
    StockPrimaryButton({ confirming = true }, enabled = enabled) { Text(label) }
    if (confirming && enabled) StockAlertDialog(onDismissRequest = { confirming = false },
        title = { Text(label) }, text = { Text(message) },
        confirmButton = { StockPrimaryButton({ confirming = false; action() }) { Text(label) } },
        dismissButton = { StockSecondaryButton({ confirming = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun PositionControls(review: MachiningReview, axes: String, busy: Boolean,
    position: (SetupOperation) -> Unit, zero: Boolean = true) {
    var step by remember { mutableIntStateOf(1000) }
    Text(stringResource(R.string.setup_steps))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for (size in listOf(100, 1000, 10000)) FilterChip(step == size, stockClick({ step = size }),
            enabled = !busy, modifier = Modifier.heightIn(min = 60.dp), label = { Text(FixedPoint(size).units.toString()) })
    }
    for (name in axes) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        val axis = MotionAxis.valueOf(name.toString())
        val unit = if (name == 'B') "°" else "mm"
        for (sign in listOf(-1, 1)) {
            val distance = FixedPoint(step * sign)
            val label = "$name ${if (sign > 0) "+" else ""}${distance.units} $unit"
            StockSecondaryButton({ position(SetupOperation.Jog(axis, distance)) }, enabled = !busy) { Text(label) }
        }
        Text("${review.coordinates.coordinates.single { it.axis == axis.wireValue }.value} $unit")
    }
    if (zero) ConfirmPosition(stringResource(R.string.setup_zero, axes), stringResource(R.string.setup_zero_detail, axes), !busy) {
        position(SetupOperation.Zero(axes))
    }
}

@Composable
internal fun BoundaryControls(review: MachiningReview, busy: Boolean, position: (SetupOperation) -> Unit) {
    val cnc = review.identity.workType == WorkType.CNC
    if (cnc) {
        Text(stringResource(R.string.setup_clearance))
        PositionControls(review, "Z", busy, position, zero = false)
    }
    val rotary = review.metadata.isRotate == true
    val available = rotary == (review.rotary != null) && review.metadata.boundaryPath() != null
    if (!available) Text(stringResource(R.string.setup_no_boundary))
    val height = review.coordinates.coordinates.single { it.axis == 2 }.value
    ConfirmPosition(stringResource(R.string.setup_run),
        stringResource(R.string.setup_trace, if (rotary) "B/Y" else "X/Y", height),
        !busy && available && (!cnc || height > 0)) { position(SetupOperation.Boundary) }
}

@Composable
internal fun FocusControls(review: MachiningReview, method: FocusMethod, busy: Boolean, position: (SetupOperation) -> Unit) {
    var material by remember(method) { mutableStateOf(if (method == FocusMethod.DIAMETER)
        review.metadata.diameterMm.toString() else "") }
    val touchLift = method == FocusMethod.TOUCH && review.head.deviceId == 14
    when (method) {
        FocusMethod.AUTO -> {
            val context = LocalContext.current.applicationContext
            ConfirmPosition(stringResource(R.string.setup_measure), stringResource(R.string.setup_measure_detail),
                !busy && review.rotary == null) {
                position(SetupOperation.Measure(context) { material = FixedPoint.fromUnits(it).units.toString() })
            }
            if (material.isEmpty()) return
        }
        FocusMethod.DIAMETER -> Unit
        FocusMethod.THICKNESS -> NumberInput(material, { material = it }, stringResource(R.string.lsr_thickness),
            Modifier.fillMaxWidth(), enabled = !busy)
        else -> {
            PositionControls(review, "Z", busy, position, zero = !touchLift)
            if (!touchLift) return
        }
    }
    if (!touchLift) Text(stringResource(R.string.setup_material, material))
    val target = review.focusTarget(method, material)
    if (target == null) Text(stringResource(R.string.setup_calibrate))
    else ConfirmPosition(stringResource(R.string.setup_focus_move), stringResource(R.string.setup_focus_confirm, target.units), !busy) {
        position(SetupOperation.Focus(method, material, target))
    }
}
