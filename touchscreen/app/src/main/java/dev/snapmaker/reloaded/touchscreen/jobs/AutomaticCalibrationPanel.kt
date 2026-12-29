package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.Image
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.AutoBedCalibrationPhase
import dev.snapmaker.reloaded.controller.BedCalibrationGrid
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun AutomaticCalibrationPanel(owner: AutoCalibrationOwner, connect: (action: () -> Unit) -> Unit, back: () -> Unit, home: () -> Unit,
    connectionsAllowed: Boolean = true, banner: @Composable () -> Unit = {},
    temperatureFixture: @Composable () -> Unit = {}, probeFixture: @Composable () -> Unit = {}, initialGrid: Int = 5, initialBedTemperature: Int = 70) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    val grid = initialGrid
    val bedTemperature = initialBedTemperature
    var confirmClose by remember { mutableStateOf(false) }
    val available = state.connected && !state.busy
    val ready = available && state.phase == AutoBedCalibrationPhase.READY
    val prepared = state.phase == AutoBedCalibrationPhase.PREPARED
    val active = state.phase in setOf(AutoBedCalibrationPhase.PREPARED, AutoBedCalibrationPhase.PROBING, AutoBedCalibrationPhase.ABORTING,
        AutoBedCalibrationPhase.PROBED, AutoBedCalibrationPhase.FAILED, AutoBedCalibrationPhase.UNKNOWN)
    val selectedGrid = state.grid ?: grid
    val route = remember(selectedGrid) { BedCalibrationGrid(selectedGrid) }
    val target = state.requestedBedTemperature
    val left = state.fdm?.extruders?.singleOrNull { it.index == 0 }
    val thermallyReady = state.temperaturesReady
    if (ready) BedPreparationDialog(state.error, { owner.close(); back() }) { owner.prepare(grid, bedTemperature) }
    if (state.phase == AutoBedCalibrationPhase.FAILED) CalibrationFailure()
    if (confirmClose) StockConfirmDialog(
        stringResource(R.string.auto_calibration_close_title),
        stringResource(R.string.auto_calibration_close_warning),
        stringResource(R.string.calibration_close),
        { confirmClose = false; owner.close() },
        { confirmClose = false },
    )
    if (state.phase == AutoBedCalibrationPhase.SAVED) {
        CalibrationCompleted({ owner.close(); back() }, { owner.close(); home() })
        return
    }
    Column(Modifier.fillMaxSize()) {
        CalibrationHeader(stringResource(R.string.calibration_title),
            stringResource(if (state.phase in setOf(AutoBedCalibrationPhase.READY, AutoBedCalibrationPhase.PREPARED))
                R.string.precision_heating_step else R.string.precision_probing_step), back)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            banner()
            if (!LocalManagedConnection.current) {
                if (!hasSession) StockPrimaryButton({ connect(owner::connect) }, enabled = !state.busy && connectionsAllowed) {
                    Text(stringResource(R.string.calibration_connect))
                } else StockSecondaryButton({ if (state.busy || active) confirmClose = true else owner.close() }) {
                    Text(stringResource(R.string.calibration_close))
                }
            }
            ControllerFaults(state.faults)
            if (state.phase in setOf(AutoBedCalibrationPhase.READY, AutoBedCalibrationPhase.PREPARED)) {
                Spacer(Modifier.height(24.dp))
                Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp), color = Color(0xFF2E2E2E)) {
                    Column(Modifier.widthIn(min = 580.dp).padding(horizontal = 68.dp, vertical = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        Image(painterResource(R.drawable.precision_bed_heating), null, Modifier.size(112.dp))
                        Text(stringResource(when {
                            !prepared -> R.string.auto_calibration_prepare_help
                            thermallyReady -> R.string.auto_calibration_temperatures_ready
                            else -> R.string.precision_heating
                        }),
                            textAlign = TextAlign.Center)
                        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            Text("${stringResource(R.string.precision_nozzle_temp)}${left?.currentTemperature ?: "—"}/${left?.targetTemperature ?: "—"}℃")
                            val zone = state.bed?.zones?.firstOrNull()
                            Text("${stringResource(R.string.precision_bed_temp)}${zone?.currentTemperature ?: "—"}/${target ?: bedTemperature}℃")
                        }
                        if (prepared) {
                            if (target != null && target > 0) temperatureFixture()
                            StockPrimaryButton(owner::startProbing, enabled = available && thermallyReady) {
                                Text(stringResource(R.string.stock_next))
                            }
                        }
                    }
                }
            } else {
                Spacer(Modifier.height(16.dp))
                CalibrationGrid(route, state.reportedPoints, state.activePoint)
                Text(stringResource(R.string.precision_progress, state.coverage, route.totalPoints))
                probeFixture()
                if (state.phase != AutoBedCalibrationPhase.PROBING) {
                    Text(stringResource(when (state.phase) {
                        AutoBedCalibrationPhase.PROBED -> R.string.auto_calibration_probed
                        AutoBedCalibrationPhase.CANCELLED -> R.string.calibration_cancelled
                        AutoBedCalibrationPhase.FAILED -> R.string.calibration_failed
                        AutoBedCalibrationPhase.UNKNOWN -> R.string.calibration_unknown
                        else -> R.string.auto_calibration_aborting
                    }))
                    if (state.phase == AutoBedCalibrationPhase.PROBED) StockPrimaryButton(owner::save, enabled = available) {
                        Text(stringResource(R.string.lsr_save))
                    }
                }
            }
            if (active) StockSecondaryButton(owner::cancel, enabled = available) { Text(stringResource(R.string.calibration_cancel)) }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
