package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.StockSound
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.snapmaker.reloaded.controller.BedCalibrationGrid
import dev.snapmaker.reloaded.touchscreen.StockBlueGradient

private val GRID_SHAPE = RoundedCornerShape(12.dp)

/** Stock ChessboardView geometry: 32dp margins, 4dp lines, 12dp pieces. */
@Composable
internal fun CalibrationGrid(route: BedCalibrationGrid, visited: Set<Int>, currentPoint: Int?) {
    val line = MaterialTheme.colorScheme.background
    Canvas(Modifier.size(479.dp).background(MaterialTheme.colorScheme.surface, GRID_SHAPE)) {
        val inset = 38.dp.toPx()
        val spacing = (size.width - 2 * inset) / (route.grid - 1)
        val lineStroke = 4.dp.toPx()
        val activeGlowRadius = 16.dp.toPx()
        val activeDotRadius = 8.dp.toPx()
        val dotRadius = 6.dp.toPx()
        repeat(route.grid) { index ->
            val position = inset + index * spacing
            drawLine(line, Offset(inset, position), Offset(size.width - inset, position), lineStroke)
            drawLine(line, Offset(position, inset), Offset(position, size.height - inset), lineStroke)
        }
        repeat(route.totalPoints) { index ->
            val point = index + 1
            val location = route.location(point)
            val center = Offset(inset + location.column * spacing, inset + location.row * spacing)
            if (point == currentPoint) {
                drawCircle(Color(0xE62E2E2E), activeGlowRadius, center)
                drawCircle(StockBlueGradient, activeDotRadius, center)
            } else drawCircle(if (point in visited) Color(0xFF6E6E6E) else line, dotRadius, center)
        }
    }
}

@Composable
internal fun CalibrationHeader(title: String, subtitle: String, back: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(132.dp)) {
        IconButton(back, Modifier.padding(start = 32.dp, top = 32.dp).size(68.dp)) {
            Icon(painterResource(R.drawable.precision_ic_close), stringResource(R.string.stock_back), Modifier.size(68.dp), tint = Color.Unspecified)
        }
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(subtitle, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = MaterialTheme.colorScheme.surfaceVariant)
    }
}

@Composable
internal fun CalibrationCompleted(back: () -> Unit, home: () -> Unit, zOffset: Boolean = false,
    details: @Composable ColumnScope.() -> Unit = {}) {
    val sounds = (LocalContext.current.applicationContext as? ArtisanApplication)?.sounds
    var announced by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!announced) {
            sounds?.play(StockSound.PROCEDURE_COMPLETE)
            announced = true
        }
    }
    Column(Modifier.fillMaxSize().padding(top = 207.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Image(painterResource(R.drawable.precision_pic_a400_complete_clap), null, Modifier.size(148.dp))
        Spacer(Modifier.height(36.dp))
        Text(stringResource(R.string.precision_completed), style = MaterialTheme.typography.headlineLarge)
        Spacer(Modifier.height(18.dp))
        Text(stringResource(if (zOffset) R.string.z_calibration_acceptance_help else R.string.precision_completed_detail),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        details()
        Spacer(Modifier.height(100.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            dev.snapmaker.reloaded.touchscreen.StockSecondaryButton(home, Modifier.size(230.dp, 92.dp)) { Text(stringResource(R.string.stock_print_home)) }
            StockPrimaryButton(back, Modifier.size(306.dp, 92.dp)) { Text(stringResource(R.string.precision_continue)) }
        }
    }
}

@Composable
internal fun BedPreparationDialog(error: String?, cancel: () -> Unit, begin: () -> Unit) {
    dev.snapmaker.reloaded.touchscreen.StockAlertDialog(onDismissRequest = cancel,
        title = { Text(stringResource(R.string.guide_calibration_a400_procedure_start_confirm_dialog_title,
            stringResource(R.string.calibration_title))) },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Image(painterResource(R.drawable.print_clean), null, Modifier.size(112.dp))
                Column {
                    Text(stringResource(R.string.stock_start_clean))
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = { TextButton(begin) { Text(stringResource(R.string.stock_next)) } },
        dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun CalibrationFailure() {
    var dismissed by rememberSaveable { mutableStateOf(false) }
    if (!dismissed) dev.snapmaker.reloaded.touchscreen.StockAlertDialog(onDismissRequest = { dismissed = true },
        title = { Text(stringResource(R.string.a400_error_tool_head_dual_extruder_calibration_failed_title)) },
        text = { Text(stringResource(R.string.guide_calibration_failed_content)) },
        confirmButton = { TextButton({ dismissed = true }) { Text(stringResource(R.string.confirm_adjustment)) } })
}
