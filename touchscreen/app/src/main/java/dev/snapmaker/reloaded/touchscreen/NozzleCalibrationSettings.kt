package dev.snapmaker.reloaded.touchscreen

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.control.ZCalibrationProcedure
import dev.snapmaker.reloaded.job.XyHeatingTargets
import dev.snapmaker.reloaded.touchscreen.settings.TextKeyboard

@android.annotation.SuppressLint("UseKtx")
fun saveZCalibrationProcedure(context: Context, procedure: ZCalibrationProcedure) {
    context.getSharedPreferences("nozzle-calibration", Context.MODE_PRIVATE).edit().putString("z-procedure", procedure.name).apply()
}

fun readZCalibrationProcedure(context: Context): ZCalibrationProcedure = ZCalibrationProcedure.valueOf(
    context.getSharedPreferences("nozzle-calibration", Context.MODE_PRIVATE).getString("z-procedure", ZCalibrationProcedure.SENSOR.name)!!)

enum class XyCalibrationMaterial { PLA, PETG, ABS, CUSTOM }

@Composable
internal fun XyCalibrationMaterial.label() =
    if (this == XyCalibrationMaterial.CUSTOM) stringResource(R.string.nozzle_settings_custom) else name

@Immutable
data class XyCalibrationSettings(val material: XyCalibrationMaterial = XyCalibrationMaterial.PLA,
    val customTargets: XyHeatingTargets = XyHeatingTargets.PLA) {
    val targets: XyHeatingTargets get() = when (material) {
        XyCalibrationMaterial.PLA -> XyHeatingTargets.PLA
        XyCalibrationMaterial.PETG -> XyHeatingTargets.PETG
        XyCalibrationMaterial.ABS -> XyHeatingTargets.ABS
        XyCalibrationMaterial.CUSTOM -> customTargets
    }
    @android.annotation.SuppressLint("UseKtx")
    fun save(context: Context) {
        context.getSharedPreferences("nozzle-calibration", Context.MODE_PRIVATE).edit().putString("xy-material", material.name)
            .putInt("xy-left", customTargets.left).putInt("xy-right", customTargets.right).putInt("xy-bed", customTargets.bed).apply()
    }
    companion object {
        fun read(context: Context): XyCalibrationSettings {
            val prefs = context.getSharedPreferences("nozzle-calibration", Context.MODE_PRIVATE)
            return XyCalibrationSettings(XyCalibrationMaterial.valueOf(prefs.getString("xy-material", XyCalibrationMaterial.PLA.name)!!),
                XyHeatingTargets(prefs.getInt("xy-left", 210), prefs.getInt("xy-right", 210), prefs.getInt("xy-bed", 60)))
        }
    }
}

/** Stock Z selector applies the choice immediately and closes, without controlling the machine. */
@Composable
fun ZCalibrationSettingsDialog(procedure: ZCalibrationProcedure, select: (ZCalibrationProcedure) -> Unit, dismiss: () -> Unit) {
    NozzleSelectionDialog(dismiss, zMode = true) {
        Spacer(Modifier.weight(1f).fillMaxHeight().clickable(onClick = dismiss))
        CalibrationSelectionPanel(stringResource(R.string.bed_settings_choose), dismiss) {
            ZCalibrationProcedure.entries.forEach { value ->
                CalibrationSelectionRow(value == procedure, stringResource(when (value) {
                    ZCalibrationProcedure.AUTOMATIC -> R.string.z_calibration_automatic
                    ZCalibrationProcedure.MANUAL -> R.string.z_calibration_manual
                    ZCalibrationProcedure.SENSOR -> R.string.z_calibration_sensor
                }), stringResource(when (value) {
                    ZCalibrationProcedure.AUTOMATIC -> R.string.nozzle_settings_z_auto
                    ZCalibrationProcedure.MANUAL -> R.string.nozzle_settings_z_manual
                    ZCalibrationProcedure.SENSOR -> R.string.nozzle_settings_z_sensor
                })) { select(value) }
            }
        }
    }
}

/** Standby temperature editors are hidden in stock XML; the native 150°C standby remains unchanged. */
@Composable
fun XyCalibrationSettingsDialog(settings: XyCalibrationSettings, changeMaterial: (XyCalibrationMaterial) -> Unit,
    confirm: (XyHeatingTargets) -> Unit, dismiss: () -> Unit) {
    var custom by remember(settings.material) { mutableStateOf(settings.customTargets) }
    var editing by remember { mutableIntStateOf(-1) }
    val customMode = settings.material == XyCalibrationMaterial.CUSTOM
    val targets = if (customMode) custom else settings.targets
    val label = if (customMode) stringResource(R.string.nozzle_settings_custom_title) else settings.material.name
    val titles = listOf(stringResource(R.string.nozzle_settings_left), stringResource(R.string.nozzle_settings_right),
        stringResource(R.string.stock_bed_temp))
    NozzleSelectionDialog(dismiss) {
        Box(Modifier.weight(1f).fillMaxHeight()) {
            Text(label, Modifier.offset(45.dp, 39.dp), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Color(0xFF6E6E6E))
            listOf(targets.left, targets.right, targets.bed).forEachIndexed { index, value ->
                Column(Modifier.offset(if (index == 1) 350.dp else 48.dp, if (index == 2) 332.dp else 162.dp).width(278.dp)) {
                    Text(titles[index], fontSize = 24.sp, color = Color(0xFFC9C9C9))
                    Row(Modifier.padding(top = 6.dp).size(278.dp, 80.dp).background(if (customMode) Color(0xFF2E2E2E) else Color(0xFF212121), RoundedCornerShape(12.dp))
                        .clickable(enabled = customMode) { editing = index }.semantics { contentDescription = titles[index] }
                        .padding(horizontal = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(value.toString(), Modifier.weight(1f), fontSize = 28.sp, color = if (customMode) Color.White else Color(0xFF6E6E6E))
                        Text("°C", fontSize = 28.sp, color = Color(0xFF6E6E6E))
                    }
                }
            }
        }
        CalibrationSelectionPanel(stringResource(R.string.nozzle_settings_choose_material), dismiss,
            confirm = { confirm(if (customMode) custom else settings.customTargets) }) {
            XyCalibrationMaterial.entries.forEach { value ->
                CalibrationSelectionRow(value == settings.material, value.label()) { changeMaterial(value) }
            }
        }
    }
    if (editing >= 0) {
        val value = when (editing) { 0 -> custom.left; 1 -> custom.right; else -> custom.bed }
        val range = if (editing == 2) 0..80 else 170..300
        TextKeyboard(titles[editing], value.toString(), "", { it.toIntOrNull() in range }, onDismiss = { editing = -1 },
            onDone = {
                val number = it.toInt()
                custom = when (editing) { 0 -> custom.copy(left = number); 1 -> custom.copy(right = number); else -> custom.copy(bed = number) }
                editing = -1
            }, numeric = true)
    }
}

// Effective scrims measured over the stock sidebar and content. Z layers a black
// overlay over the tinted window, while XY uses a 96% panel over a dimmed window.
@Composable
internal fun NozzleSelectionDialog(dismiss: () -> Unit, zMode: Boolean = false,
    scrim: Color = if (zMode) Color(0xEF0D0D0F) else Color(0xFB121214),
    content: @Composable RowScope.() -> Unit) {
    StockFullscreenDialog(dismiss) {
        Row(Modifier.fillMaxSize().background(scrim), content = content)
    }
}

@Composable
internal fun CalibrationSelectionPanel(title: String, dismiss: () -> Unit, confirm: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.width(581.dp).fillMaxHeight().background(Color(0xFF090909))) {
        Row(Modifier.fillMaxWidth().height(132.dp).padding(start = 48.dp, end = 25.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), fontSize = 34.sp, fontWeight = FontWeight.Bold)
            IconButton(dismiss, Modifier.size(68.dp)) {
                Icon(painterResource(R.drawable.precision_ic_close), stringResource(R.string.files_close), Modifier.size(68.dp))
            }
        }
        HorizontalDivider(thickness = 2.dp, color = Color(0xFF212121))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
        if (confirm != null) {
            Row(Modifier.padding(start = 48.dp, end = 48.dp, bottom = 48.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                StockSecondaryButton(dismiss, Modifier.weight(1f).height(92.dp)) {
                    Text(stringResource(R.string.cancel), fontWeight = FontWeight.Bold)
                }
                StockPrimaryButton(confirm, Modifier.weight(1f).height(92.dp)) {
                    Text(stringResource(R.string.confirm_adjustment), fontWeight = FontWeight.Black)
                }
            }
        }
    }
}

@Composable
internal fun CalibrationSelectionRow(selected: Boolean, title: String, description: String? = null, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 108.dp).height(IntrinsicSize.Min)
        .background(if (selected) Color(0xFF212121) else Color.Transparent)
        .selectable(selected, role = Role.RadioButton, onClick = click)) {
        if (selected) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(StockBlueGradient))
        } else Spacer(Modifier.width(4.dp))
        Box(Modifier.width(68.dp).padding(top = 20.dp), contentAlignment = Alignment.Center) {
            if (selected) Icon(painterResource(R.drawable.selection_tick), null, Modifier.size(68.dp), tint = Color.Unspecified)
        }
        Column(Modifier.weight(1f).padding(top = 32.dp, end = 56.dp, bottom = if (description == null) 20.dp else 32.dp)) {
            Text(title, fontSize = 28.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary else Color.White)
            if (description != null) Text(description, Modifier.padding(top = 6.dp), fontSize = 24.sp,
                style = LocalTextStyle.current.copy(lineBreak = LineBreak.Paragraph), lineHeight = 28.sp, color = Color(0xFF6E6E6E))
        }
    }
}
