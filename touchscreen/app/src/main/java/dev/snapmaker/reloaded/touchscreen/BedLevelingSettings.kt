package dev.snapmaker.reloaded.touchscreen

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.touchscreen.settings.TextKeyboard

private val GRID_OPTIONS = listOf(3, 5, 9)

/** Stock defaults and app-owned persisted choices; opening/editing this panel never controls the machine. */
data class BedLevelingSettings(val automatic: Boolean = true, val grid: Int = 5, val temperature: Int = 70) {
    init { require(grid in listOf(3, 5, 9) && temperature in 0..80) }
    @android.annotation.SuppressLint("UseKtx")
    fun save(context: Context) {
        context.getSharedPreferences("bed-leveling", Context.MODE_PRIVATE).edit()
            .putBoolean("automatic", automatic).putInt("grid", grid).putInt("temperature", temperature).apply()
    }
    companion object {
        fun read(context: Context): BedLevelingSettings {
            val prefs = context.getSharedPreferences("bed-leveling", Context.MODE_PRIVATE)
            return BedLevelingSettings(prefs.getBoolean("automatic", true), prefs.getInt("grid", 5), prefs.getInt("temperature", 70))
        }
    }
}

/** Stock selection screen: mode changes immediately; Cancel discards only grid/temperature drafts. */
@Composable
fun BedLevelingSettingsDialog(settings: BedLevelingSettings, allowAutomatic: Boolean, changeMode: (Boolean) -> Unit,
    confirm: (Int, Int) -> Unit, dismiss: () -> Unit) {
    var grid by remember { mutableIntStateOf(settings.grid) }
    var temperature by remember { mutableIntStateOf(settings.temperature) }
    var gridMenu by remember { mutableStateOf(false) }
    var keyboard by remember { mutableStateOf(false) }
    val autoLabel = stringResource(R.string.z_calibration_automatic)
    val manualLabel = stringResource(R.string.z_calibration_manual)
    val pointsLabel = stringResource(R.string.bed_settings_points)
    val temperatureLabel = stringResource(R.string.stock_bed_temp)
    // Stock combines the dimmed activity, 80% window background and 96% bed panel.
    NozzleSelectionDialog(dismiss, scrim = Color(0xFE131315)) {
        Box(Modifier.weight(1f).fillMaxHeight()) {
            Text(if (settings.automatic) autoLabel else manualLabel, Modifier.offset(45.dp, 39.dp),
                fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Color(0xFF6E6E6E))
            Row(Modifier.offset(48.dp, 162.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Column {
                    Text(pointsLabel, fontSize = 24.sp, color = Color(0xFFC9C9C9))
                    Box(Modifier.padding(top = 6.dp)) {
                        SettingField(pointsLabel, stringResource(R.string.calibration_grid, grid), { gridMenu = true }) {
                            Icon(painterResource(R.drawable.stock_settings_dropdown), null, Modifier.offset(x = 8.dp).size(48.dp))
                        }
                        if (gridMenu) StockPopupSurface(
                            { gridMenu = false },
                            Modifier.width(360.dp),
                            Alignment.TopStart,
                            IntOffset(0, with(LocalDensity.current) { 90.dp.roundToPx() }),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            GRID_OPTIONS.forEach { value ->
                                StockPopupMenuItem(grid == value, { grid = value; gridMenu = false }, height = 108.dp) {
                                    Box(Modifier.width(96.dp).padding(start = 16.dp)) {
                                        if (grid == value) Icon(painterResource(R.drawable.selection_tick), null, Modifier.size(68.dp), tint = Color.Unspecified)
                                    }
                                    Text(stringResource(R.string.calibration_grid, value), fontSize = 28.sp,
                                        color = if (grid == value) MaterialTheme.colorScheme.primary else Color.White)
                                }
                            }
                        }
                    }
                }
                if (settings.automatic) Column {
                    Text(temperatureLabel, fontSize = 24.sp, color = Color(0xFFC9C9C9))
                    Box(Modifier.padding(top = 6.dp)) {
                        SettingField(temperatureLabel, temperature.toString(), { keyboard = true }) {
                            Text("°C", Modifier.padding(end = 8.dp), fontSize = 28.sp, color = Color(0xFF6E6E6E))
                        }
                    }
                }
            }
        }
        CalibrationSelectionPanel(stringResource(R.string.bed_settings_choose), dismiss,
            confirm = { confirm(grid, if (settings.automatic) temperature else settings.temperature) }) {
            (if (allowAutomatic) listOf(true, false) else listOf(false)).forEach { automatic ->
                CalibrationSelectionRow(automatic == settings.automatic, if (automatic) autoLabel else manualLabel,
                    stringResource(if (automatic) R.string.auto_calibration_prepare_help else R.string.bed_settings_manual_description)) {
                    if (automatic != settings.automatic) {
                        if (automatic) temperature = settings.temperature
                        changeMode(automatic)
                    }
                }
            }
        }
    }
    if (keyboard) TextKeyboard(temperatureLabel, temperature.toString(), "", { it.toIntOrNull() != null },
        onDismiss = { keyboard = false }, onDone = { temperature = it.toInt().coerceIn(0, 80); keyboard = false }, numeric = true)
}

@Composable
private fun SettingField(label: String, value: String, click: () -> Unit, suffix: @Composable () -> Unit) {
    Row(Modifier.size(278.dp, 80.dp).background(Color(0xFF2E2E2E), RoundedCornerShape(12.dp))
        .clickable(onClick = click).semantics { contentDescription = label }.padding(start = 32.dp, end = 24.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(value, Modifier.weight(1f), fontSize = 28.sp)
        suffix()
    }
}
