package dev.snapmaker.reloaded.touchscreen

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.touchscreen.jobs.EmergencyStopAlarm
import dev.snapmaker.reloaded.protocol.MachineFault

private val FIRE_OWNERS = setOf(19, 20, 23)
private val FDM_OWNERS = setOf(0, 13)
private val BLOCKED_FDM_CODES = setOf(12, 17, 18)

internal fun MachineFault.isFlame() = owner in FIRE_OWNERS && code == 6

internal enum class FlameRestart { READY, RUNNING, BLOCKED, UNVERIFIED, RECONNECTED, VERIFIED }
internal class FlameRecovery(val phase: FlameRestart, val restart: (FaultObservation) -> Unit, val dismiss: () -> Unit)

@Composable
internal fun ControllerAlerts(observation: FaultObservation?, recovery: FlameRecovery? = null) {
    val active = observation?.faults.orEmpty()
    val acknowledged = remember { mutableStateListOf<MachineFault>() }
    LaunchedEffect(active) { acknowledged.retainAll(active.toSet()) }
    // ErrorController gives a flame report its own looping alarm. Presentation severity
    // is distinct from the native level byte, which only reflects selected restrictions.
    val fire = active.firstOrNull { it.isFlame() }
    EmergencyStopAlarm(fire != null)
    if (recovery != null && recovery.phase != FlameRestart.READY) {
        StockAlertDialog(onDismissRequest = {}, text = {
            Text(stringResource(when (recovery.phase) {
                FlameRestart.BLOCKED -> R.string.flame_blocked
                FlameRestart.UNVERIFIED -> R.string.flame_unverified
                FlameRestart.RECONNECTED -> R.string.flame_reconnected
                FlameRestart.VERIFIED -> R.string.flame_verified
                else -> R.string.flame_running
            }))
        }, confirmButton = {
            if (recovery.phase == FlameRestart.RUNNING) Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            } else TextButton(stockClick(recovery.dismiss)) { Text(stringResource(R.string.settings_dismiss)) }
        })
        return
    }
    var minimized by remember(fire) { mutableStateOf(false) }
    if (fire != null && minimized) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Button(stockClick({ minimized = false }), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB52020))) {
                Text(stringResource(R.string.a400_error_tool_head_laser_visible_flames_detected_title))
            }
        }
        return
    }
    val fault = fire ?: active.firstOrNull {
        it !in acknowledged && it.owner != 517 && !(it.owner in FDM_OWNERS && it.code == 11)
    } ?: return
    val copy = fault.copyForDisplay()
    val blocked = fire != null || fault.owner in FDM_OWNERS && fault.code in BLOCKED_FDM_CODES
    key(fault) {
        var guide by remember { mutableStateOf(false) }
        var confirming by remember(observation) { mutableStateOf(false) }
        if (confirming && recovery != null && observation != null) {
            StockAlertDialog(onDismissRequest = { confirming = false },
                title = { Text(stringResource(R.string.flame_restart)) },
                text = { Text(stringResource(R.string.flame_check)) },
                dismissButton = { TextButton(stockClick({ confirming = false })) { Text(stringResource(R.string.cancel)) } },
                confirmButton = { TextButton(stockClick({
                    confirming = false
                    recovery.restart(observation)
                })) { Text(stringResource(R.string.flame_confirm)) } })
        } else if (guide) {
            FaultGuide(fault, observation?.restrictions.orEmpty()) { guide = false }
        } else StockAlertDialog(onDismissRequest = {},
            title = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    Image(painterResource(if (blocked) R.drawable.ic_pic_a400_error_68x68 else R.drawable.pic_a400_warning_68x68),
                        null, Modifier.size(68.dp))
                    Text(stringResource(copy?.title ?: R.string.a400_dialog_general_error_warning_title))
                }
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(R.string.a400_dialog_error_code_desc) + "${fault.owner}-${fault.code}")
                    Text(stringResource(copy?.guidance ?: R.string.fr_unknown))
                    if (fire != null) TextButton(stockClick({ minimized = true })) {
                        Text(stringResource(R.string.flame_controls))
                    }
                }
            },
            dismissButton = {
                TextButton(stockClick({ guide = true })) { Text(stringResource(R.string.fr_guide)) }
            },
            confirmButton = {
                if (fire != null) TextButton(stockClick({ confirming = true }), enabled = recovery != null) {
                    Text(stringResource(R.string.flame_restart), color = Color(0xFFFF4B4B))
                } else TextButton(stockClick({ acknowledged.add(fault) })) {
                    Text(stringResource(R.string.confirm_adjustment), color = if (blocked) Color(0xFFFF4B4B) else Color.White)
                }
            })
    }
}

@Composable
internal fun EmergencyNoticeDialog(pressed: Boolean?, openGuidance: () -> Unit) {
    StockFullscreenDialog({}) {
        Surface(color = Color.Black.copy(alpha = 0.8f), modifier = Modifier.fillMaxSize()) {
            Box(contentAlignment = Alignment.Center) {
                Surface(Modifier.width(780.dp), shape = RoundedCornerShape(24.dp), color = Color(0xFF212121)) {
                    Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.height(20.dp))
                        Image(painterResource(R.drawable.ic_pic_a400_error_112x112), null, Modifier.size(112.dp))
                        Text(stringResource(R.string.emergency_title), Modifier.padding(top = 48.dp),
                            fontSize = 32.sp, fontWeight = FontWeight.Bold)
                        Text(stringResource(when (pressed) {
                            true -> R.string.emergency_pressed
                            false -> R.string.emergency_released
                            null -> R.string.emergency_reported
                        }), Modifier.padding(horizontal = 64.dp, vertical = 24.dp), textAlign = TextAlign.Center,
                            color = Color(0xFFC9C9C9), fontSize = 24.sp, lineHeight = 34.sp)
                        if (pressed == true) Spacer(Modifier.height(56.dp))
                        else {
                            Spacer(Modifier.height(24.dp))
                            HorizontalDivider()
                            TextButton(openGuidance, Modifier.fillMaxWidth().height(80.dp)) {
                                Text(stringResource(R.string.emergency_open_guidance), fontSize = 28.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
