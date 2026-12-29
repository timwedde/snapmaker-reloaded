package dev.snapmaker.reloaded.touchscreen.remote

import dev.snapmaker.reloaded.touchscreen.StockAlertDialog as AlertDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import dev.snapmaker.reloaded.touchscreen.StockPopupMenuItem
import dev.snapmaker.reloaded.touchscreen.StockPopupSurface
import dev.snapmaker.reloaded.touchscreen.stockClick
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.touchscreen.settings.StockSettingsHeader
import dev.snapmaker.reloaded.touchscreen.settings.StockSettingsDivider
import dev.snapmaker.reloaded.touchscreen.settings.StockSettingsSwitch
import androidx.compose.ui.window.DialogProperties
import dev.snapmaker.reloaded.remote.RemoteClientName
import dev.snapmaker.reloaded.remote.RemoteSettings
import dev.snapmaker.reloaded.remote.RemoteVerification
import dev.snapmaker.reloaded.touchscreen.R

/** Stock settings presentation; the caller owns persistence and live policy updates. */
@Composable
fun RemoteSettingsPanel(settings: RemoteSettings, onChange: (RemoteSettings) -> Unit, enabled: Boolean = true) {
    Column(Modifier.fillMaxWidth()) {
        StockSettingsHeader(stringResource(R.string.remote_settings_title))
        RemoteToggle(stringResource(R.string.remote_allow_connection), stringResource(R.string.stock_remote_allow_help), settings.enabled, enabled) {
            onChange(settings.copy(enabled = it))
        }
        RemoteToggle(stringResource(R.string.remote_safe_mode), stringResource(R.string.remote_safe_mode_help), settings.safeMode, enabled) {
            onChange(settings.copy(safeMode = it))
        }
        val label = stringResource(R.string.remote_verification)
        var expanded by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(start = 48.dp, end = 48.dp, top = 28.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), fontSize = 28.sp, color = Color(0xFFC9C9C9))
            Box {
                Surface(onClick = stockClick({ expanded = true }), enabled = enabled, shape = CircleShape,
                    border = BorderStroke(2.dp, Color(0xFF6E6E6E)), color = Color.Transparent,
                    modifier = Modifier.height(68.dp).semantics { contentDescription = label }) {
                    Row(Modifier.padding(start = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(verificationLabel(settings.verification), fontSize = 28.sp, color = Color.White)
                        Icon(painterResource(R.drawable.stock_settings_dropdown), null, Modifier.size(68.dp), tint = Color.Unspecified)
                    }
                }
                if (expanded && enabled) {
                    // A400 opens the menu alongside the selector, aligned to its top edge.
                    StockPopupSurface(
                        { expanded = false },
                        Modifier.width(360.dp),
                        Alignment.TopStart,
                        IntOffset(with(LocalDensity.current) { (-370).dp.roundToPx() }, 0),
                    ) {
                        RemoteVerification.entries.forEach { mode ->
                            val selected = mode == settings.verification
                            StockPopupMenuItem(selected, stockClick({
                                expanded = false
                                if (!selected) onChange(settings.copy(verification = mode))
                            }), height = 108.dp) {
                                Box(Modifier.width(96.dp), contentAlignment = Alignment.Center) {
                                    if (selected) Icon(painterResource(R.drawable.stock_settings_blue_tick),
                                        null, Modifier.size(48.dp), tint = Color.Unspecified)
                                }
                                Text(verificationLabel(mode), maxLines = 1, autoSize = TextAutoSize.StepBased(21.sp, 28.sp),
                                    color = if (selected) Color(0xFF1A41F5) else Color.White)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Retains the prompt identity in both answers, so an obsolete button cannot approve a new peer. */
@Composable
fun RemoteConnectionPanels(state: RemoteServerState, approval: RemoteApprovalRequest?,
    onApproval: (RemoteApprovalRequest, Boolean) -> Unit, onDisconnect: () -> Unit) {
    if (approval != null) {
        AlertDialog(onDismissRequest = { onApproval(approval, false) },
            title = { Text(stringResource(if (approval.laserPrompt == null) R.string.remote_verification else R.string.remote_laser_title)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(approval.laserPrompt ?: stringResource(R.string.remote_approval_help))
                RemoteClientDetails(approval.client)
            } },
            dismissButton = { TextButton(onClick = { onApproval(approval, false) }) {
                Text(stringResource(R.string.remote_refuse))
            } },
            confirmButton = { TextButton(onClick = { onApproval(approval, true) }) {
                Text(stringResource(if (approval.laserPrompt == null) R.string.connect else R.string.confirm_adjustment))
            } })
    } else if (state.hasClient && state.client != null && state.safeMode) {
        AlertDialog(onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text(stringResource(R.string.remote_connected)) },
            text = { RemoteClientDetails(state.client) },
            confirmButton = { TextButton(onClick = onDisconnect, enabled = !state.busy) {
                Text(stringResource(R.string.disconnect))
            } })
    }
}

@Composable
private fun RemoteClientDetails(client: RemoteClientName) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.remote_device, client.device))
        Text(stringResource(R.string.remote_client, client.client))
    }
}

@Composable
private fun RemoteToggle(label: String, help: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Box(Modifier.fillMaxWidth().height(160.dp)) {
        Column(Modifier.padding(start = 48.dp, top = 40.dp, end = 172.dp)) {
            Text(label, fontSize = 28.sp, color = Color(0xFFC9C9C9))
            Spacer(Modifier.height(12.dp))
            Text(help, fontSize = 24.sp, lineHeight = 28.sp, color = Color(0xFF6E6E6E))
        }
        Box(Modifier.align(Alignment.CenterEnd).padding(end = 48.dp)) {
            StockSettingsSwitch(label, checked, enabled, onChange)
        }
        Box(Modifier.align(Alignment.BottomStart)) { StockSettingsDivider(40.dp) }
    }
}

@Composable
private fun verificationLabel(mode: RemoteVerification): String = stringResource(when (mode) {
    RemoteVerification.REMEMBER_CLIENTS -> R.string.remote_verify_first_time
    RemoteVerification.EVERY_CONNECTION -> R.string.remote_verify_always
})

@Composable
internal fun HomeLubanButton(owner: LubanOwner) {
    val state by owner.server.state.collectAsStateWithLifecycle()
    val client = state.client ?: return
    if (!state.hasClient || state.safeMode) return
    var open by remember(client) { mutableStateOf(false) }
    IconButton(dev.snapmaker.reloaded.touchscreen.stockClick({ open = true }), Modifier.size(68.dp)) {
        Icon(painterResource(R.drawable.home_luban), stringResource(R.string.remote_connected),
            Modifier.size(68.dp), tint = Color.Unspecified)
    }
    if (open) AlertDialog(onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.remote_connected)) },
        text = { RemoteClientDetails(client) },
        dismissButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { TextButton({ owner.disconnect(); open = false }, enabled = !state.busy) {
            Text(stringResource(R.string.disconnect))
        } })
}
