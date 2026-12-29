package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.settings.NumberInput
import java.math.BigDecimal

/** Stock Maintenance parameter list. Editing stays a draft until the explicit Apply action. */
@Composable
fun CalibrationParametersPanel(owner: MaintenanceOwner, connect: (() -> Unit) -> Unit, back: () -> Unit,
    connectionsAllowed: Boolean = true) {
    val state by owner.state.collectAsStateWithLifecycle()
    val session by owner.hasSession.collectAsStateWithLifecycle()
    LaunchedEffect(owner, state.connected) { if (state.connected) owner.observeSettings(offsets = true) }
    val idle = state.connected && !state.busy && state.controller?.mode == ControllerMode.IDLE && state.controller?.motionQueued == false
    Column(Modifier.fillMaxSize()) {
        StockPageHeader(stringResource(R.string.maintenance_offsets_tab), back)
        if (!LocalManagedConnection.current) {
            if (session) StockSecondaryButton(owner::close) { Text(stringResource(R.string.maintenance_close)) }
            else StockPrimaryButton({ connect(owner::connect) }, enabled = !state.busy && connectionsAllowed) { Text(stringResource(R.string.maintenance_connect)) }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        ControllerFaults(state.faults)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 48.dp, end = 28.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp)) {
            val dual = state.head?.deviceId == 13
            (if (dual) Extruder.entries else listOf(Extruder.LEFT)).forEach { extruder ->
                ParameterRow(stringResource(if (extruder == Extruder.LEFT) R.string.stock_print_left_z else R.string.stock_print_right_z),
                    stringResource(if (extruder == Extruder.LEFT) R.string.maintenance_offsets_left else R.string.maintenance_offsets_right),
                    state.offsets?.liveZ?.get(extruder), -500..500, idle) { owner.setLiveZOffset(extruder, it) }
            }
            if (dual) listOf(MotionAxis.X, MotionAxis.Y).forEach { axis ->
                ParameterRow(stringResource(if (axis == MotionAxis.X) R.string.parameters_x else R.string.parameters_y), axis.name,
                    state.offsets?.rightNozzle?.get(axis), if (axis == MotionAxis.X) 24200..27800 else -1800..1800,
                    idle) { owner.setRightNozzleOffset(axis, it) }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun ParameterRow(title: String, label: String, confirmed: FixedPoint?, range: IntRange,
    idle: Boolean, apply: (FixedPoint) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable(confirmed?.milliunits) { mutableStateOf(confirmed?.let { BigDecimal.valueOf(it.milliunits.toLong(), 3).toPlainString() }.orEmpty()) }
    val parsed = draft.toBigDecimalOrNull()?.let { value ->
        runCatching { FixedPoint(value.movePointRight(3).intValueExact()) }.getOrNull()?.takeIf { it.milliunits in range }
    }
    Row(Modifier.fillMaxWidth().height(68.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 28.sp)
        Spacer(Modifier.weight(1f))
        Text(confirmed?.let { (it.milliunits / 1000.0).toString() } ?: "—", fontSize = 24.sp, color = Color(0xFF6E6E6E))
        IconButton({ editing = true }, Modifier.size(68.dp), enabled = idle && confirmed != null) {
            Icon(painterResource(R.drawable.stock_settings_edit), title, Modifier.size(68.dp), tint = Color(0xFF6E6E6E))
        }
    }
    if (editing) StockAlertDialog(onDismissRequest = { editing = false }, title = { Text(title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.maintenance_offsets_confirmed, label, confirmed?.let { BigDecimal.valueOf(it.milliunits.toLong(), 3).toPlainString() } ?: "—"))
            NumberInput(draft, { draft = it }, stringResource(R.string.maintenance_offsets_draft, label), enabled = idle)
            if (range.first < 0) {
                val sign = stringResource(R.string.maintenance_offsets_sign_description, label)
                TextButton({ draft = if (draft.startsWith("-")) draft.drop(1) else "-$draft" },
                    Modifier.semantics { contentDescription = sign }, enabled = idle) { Text(stringResource(R.string.maintenance_offsets_change_sign)) }
            }
            Text("${range.first / 1000.0} … ${range.last / 1000.0} mm", color = if (parsed == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = {
        StockPrimaryButton({ parsed?.let(apply); editing = false }, enabled = idle && parsed != null && parsed != confirmed) {
            Text(stringResource(R.string.maintenance_offsets_apply, label))
        }
    }, dismissButton = { StockSecondaryButton({ editing = false }) { Text(stringResource(R.string.cancel)) } })
}
