package dev.snapmaker.reloaded.touchscreen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import dev.snapmaker.reloaded.control.ZCalibrationProcedure
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

@Composable
fun CalibrationMenu(headId: Int?, back: () -> Unit,
    enabled: (String) -> Boolean, select: (String) -> Unit, bedSettings: BedLevelingSettings, updateBedSettings: (BedLevelingSettings) -> Unit,
    zProcedure: ZCalibrationProcedure, updateZProcedure: (ZCalibrationProcedure) -> Unit,
    xySettings: XyCalibrationSettings, updateXySettings: (XyCalibrationSettings) -> Unit) {
    if (headId != 0 && headId != 13) {
        Column {
            StockPageHeader(stringResource(R.string.stock_home_calibration), back)
            Text(stringResource(R.string.calibration_no_head), Modifier.padding(48.dp))
        }
        return
    }
    val dual = headId == 13
    var selection by rememberSaveable(headId) { mutableIntStateOf(0) }
    val selected = if (dual) selection else 0
    val manualBed = !dual || !bedSettings.automatic
    var modeMenu by remember(headId) { mutableStateOf(false) }
    val modeLabel = stringResource(R.string.stock_calibration_mode)
    val entries = listOf("automatic" to R.string.calibration_title,
        "zCalibration" to R.string.z_calibration_title, "xyCalibration" to R.string.xy_title).take(if (dual) 3 else 1)
    val route = if (selected == 0 && manualBed) "manual" else entries[selected].first
    if (modeMenu) when (selected) {
        0 -> BedLevelingSettingsDialog(bedSettings.copy(automatic = !manualBed), allowAutomatic = dual,
            changeMode = { updateBedSettings(bedSettings.copy(automatic = it)) },
            confirm = { grid, temperature -> updateBedSettings(bedSettings.copy(grid = grid, temperature = temperature)); modeMenu = false },
            dismiss = { modeMenu = false })
        1 -> ZCalibrationSettingsDialog(zProcedure,
            select = { updateZProcedure(it); modeMenu = false }, dismiss = { modeMenu = false })
        2 -> XyCalibrationSettingsDialog(xySettings,
            changeMaterial = { updateXySettings(xySettings.copy(material = it)) },
            confirm = { updateXySettings(xySettings.copy(customTargets = it)); modeMenu = false }, dismiss = { modeMenu = false })
    }
    val summary = when (selected) {
        0 -> stringResource(if (manualBed) R.string.z_calibration_manual else R.string.z_calibration_automatic) + " " +
            stringResource(R.string.calibration_grid, bedSettings.grid) + if (manualBed) "" else " ${bedSettings.temperature} ℃"
        1 -> stringResource(when (zProcedure) {
            ZCalibrationProcedure.AUTOMATIC -> R.string.z_calibration_automatic
            ZCalibrationProcedure.MANUAL -> R.string.z_calibration_manual
            ZCalibrationProcedure.SENSOR -> R.string.z_calibration_sensor
        })
        else -> stringResource(R.string.nozzle_settings_material_summary, xySettings.material.label())
    }
    val icons = listOf(R.drawable.stock_cal_bed, R.drawable.stock_cal_z, R.drawable.stock_cal_xy)
    StockSectionLayout(entries.map { stringResource(it.second) }, selected, { selection = it },
        title = stringResource(R.string.stock_home_calibration),
        back = back, icons = icons, contentPadding = PaddingValues(0.dp)) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.align(Alignment.TopEnd).zIndex(1f).padding(top = 42.dp, end = 31.dp)) {
                Surface(onClick = { modeMenu = true }, shape = RoundedCornerShape(50.dp), color = Color(0xFF090909),
                    modifier = Modifier.semantics { contentDescription = modeLabel }) {
                    Row(Modifier.height(68.dp).padding(start = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(summary, fontSize = 28.sp, color = Color(0xFFC9C9C9))
                        Icon(painterResource(R.drawable.stock_calibration_mode), null, Modifier.size(68.dp))
                    }
                }

            }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 171.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(painterResource(listOf(R.drawable.stock_intro_bed, R.drawable.stock_intro_z, R.drawable.stock_intro_xy)[selected]), null, Modifier.size(148.dp), tint = Color(0xFFC9C9C9))
            Spacer(Modifier.height(40.dp))
            Text(stringResource(entries[selected].second), style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center)
            val description = when (route) {
                "automatic" -> R.string.bed_settings_auto_intro
                "manual" -> R.string.bed_settings_manual_intro
                "zCalibration" -> when (zProcedure) {
                    ZCalibrationProcedure.AUTOMATIC -> R.string.stock_controls_z_auto_description
                    ZCalibrationProcedure.MANUAL -> R.string.stock_controls_z_manual_description
                    ZCalibrationProcedure.SENSOR -> R.string.stock_controls_z_sensor_description
                }
                "xyCalibration" -> R.string.xy_help
                else -> error("Unknown calibration route: $route")
            }
            Text(stringResource(description, stringResource(R.string.calibration_grid, bedSettings.grid)), Modifier.padding(top = 18.dp).width(580.dp).heightIn(min = 145.dp),
                fontSize = 20.sp, lineHeight = 29.sp, textAlign = TextAlign.Center, color = Color(0xFFC9C9C9))
            Spacer(Modifier.height(31.dp))
            StockPrimaryButton({ select(route) }, Modifier.width(230.dp).height(92.dp), enabled = enabled(route)) {
                Text(stringResource(R.string.stock_start), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black)
            }
            }
        }
    }
}
