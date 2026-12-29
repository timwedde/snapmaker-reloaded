package dev.snapmaker.reloaded.touchscreen.settings

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun WifiSettingsPanel(owner: WifiSettingsOwner = viewModel(), welcome: Boolean = false) {
    val state by owner.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), owner::permissionResult)
    LaunchedEffect(state.permissionRequired) {
        if (state.permissionRequired) permission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    DisposableEffect(owner, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> when (event) {
            Lifecycle.Event.ON_RESUME -> owner.start()
            Lifecycle.Event.ON_PAUSE -> owner.stop()
            else -> Unit
        } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); owner.stop() }
    }
    Column {
        val wifiLabel = stringResource(R.string.settings_wifi)
        if (!welcome || state.enabled == false) StockSettingsHeader(wifiLabel, startPadding = 68.dp, dividerBelow = true) {
            StockSettingsSwitch(wifiLabel, state.enabled == true,
                enabled = state.enabled != null && !state.permissionRequired, onChange = owner::setEnabled)
        }
        if (state.permissionRequired) Text(stringResource(R.string.settings_wifi_permission), Modifier.padding(48.dp))
        if (state.enabled == false) Text(stringResource(R.string.settings_wifi_off), Modifier.padding(48.dp))
        state.failure?.let { failure -> Text(stringResource(when (failure) {
            WifiFailure.WRONG_PASSWORD -> R.string.settings_wifi_wrong_password
            WifiFailure.TIMEOUT -> R.string.settings_wifi_timeout
            WifiFailure.FAILED -> R.string.settings_wifi_failed
        }), Modifier.padding(48.dp), color = MaterialTheme.colorScheme.error) }
        if (state.failure != null && state.enabled == true && !state.permissionRequired) {
            dev.snapmaker.reloaded.touchscreen.StockSecondaryButton({
                state.retry?.let(owner::select) ?: owner.scan()
            }, Modifier.padding(start = 48.dp)) { Text(stringResource(R.string.fw_retry)) }
        }
        val connected = state.accessPoints.firstOrNull { it.ssid == state.connected }
        connected?.let { NetworkRow(it, true, false, welcome) { owner.select(it) } }
        if (!welcome && state.enabled == true) {
            Box(Modifier.fillMaxWidth().height(if (connected == null) 114.dp else 82.dp)) {
                Row(Modifier.align(Alignment.BottomStart).padding(start = 68.dp, bottom = 36.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.welcome_network), color = Color(0xFF6E6E6E), fontSize = 20.sp)
                    if (state.scanning) Box(Modifier.padding(start = 24.dp).size(45.dp, 28.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.requiredSize(45.dp), color = Color.White,
                            trackColor = Color(0x33FFFFFF), strokeWidth = 4.dp)
                    }
                }
                Box(Modifier.align(Alignment.BottomStart)) { StockSettingsDivider(68.dp) }
            }
        }
        state.accessPoints.filter { it.ssid != connected?.ssid }.forEach { ap ->
            NetworkRow(ap, false, ap.ssid == state.connecting, welcome) { owner.select(ap) }
        }
    }
    state.selected?.takeIf { it.encrypted }?.let { ap ->
        TextKeyboard(title = ap.ssid, initial = owner.passwordForSelection(), password = true, maxLength = 63,
            help = stringResource(R.string.settings_wifi_password_length), valid = { it.length in 8..63 },
            onDismiss = owner::dismissSelection, onDone = owner::connect)
    }
}

@Composable
private fun NetworkRow(ap: WifiAccessPoint, connected: Boolean, connecting: Boolean, welcome: Boolean, select: () -> Unit) {
    Surface(onClick = select, enabled = !connected && !connecting, color = Color.Transparent) {
        Row(Modifier.fillMaxWidth().height(if (welcome) 81.dp else 100.dp).padding(end = if (welcome) 58.dp else 48.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(68.dp), contentAlignment = Alignment.Center) {
                if (connected) Icon(painterResource(if (welcome) R.drawable.ic_green_suc_126x126 else R.drawable.stock_settings_blue_tick),
                    null, Modifier.fillMaxSize(), tint = Color.Unspecified)
                if (connecting) CircularProgressIndicator(Modifier.size(if (welcome) 44.dp else 52.dp),
                    color = if (welcome) Color(0xFFC4C5CC) else Color.White, strokeWidth = 4.dp)
            }
            Text(ap.ssid, Modifier.weight(1f).then(if (welcome) Modifier.padding(start = 7.dp, end = 10.dp) else Modifier),
                fontSize = 28.sp, color = if (connected && !welcome) Color.White else Color(0xFFC9C9C9),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(painterResource(if (ap.encrypted) R.drawable.stock_wifi_lock else R.drawable.stock_wifi_open),
                stringResource(if (ap.encrypted) R.string.settings_wifi_encrypted else R.string.settings_wifi_open),
                Modifier.size(68.dp), tint = Color.Unspecified)
            if (welcome) Spacer(Modifier.width(5.dp))
            Icon(painterResource(when {
                ap.signal >= -75 -> R.drawable.stock_settings_signal_good
                ap.signal >= -85 -> R.drawable.stock_settings_signal_fair
                else -> R.drawable.stock_settings_signal_poor
            }), stringResource(when {
                ap.signal >= -75 -> R.string.settings_wifi_signal_good
                ap.signal >= -85 -> R.string.settings_wifi_signal_fair
                else -> R.string.settings_wifi_signal_poor
            }), Modifier.size(68.dp), tint = Color.Unspecified)
        }
    }
}
