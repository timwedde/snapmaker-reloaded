package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.ModuleReplacementPhase.*
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.moduleName

private enum class ModuleConfirmation(val title: Int, val message: Int, val accept: Int) {
    MOVE(R.string.swap_move_title, R.string.swap_move, R.string.swap_confirm),
    POWER(R.string.swap_power_title, R.string.swap_power, R.string.swap_next),
    RESTART(R.string.swap_restart_title, R.string.swap_restart_help, R.string.swap_restart),
    RETRY(R.string.swap_failed, R.string.swap_retry_help, R.string.fw_retry),
}

@Composable
internal fun ModuleReplacementPanel(service: MachinePrintService, connected: Boolean,
    back: () -> Unit, home: () -> Unit, release: (() -> Unit) -> Unit, retry: () -> Unit, select: (String) -> Unit) {
    val session = service.moduleReplacement
    val state by session.state.collectAsStateWithLifecycle()
    var keep by rememberSaveable { mutableStateOf(true) }
    var confirmation by remember(state.phase, connected) { mutableStateOf<ModuleConfirmation?>(null) }
    val enabled = connected && !state.busy
    fun leave(destination: () -> Unit) {
        if (state.canLeave) {
            if (connected && state.phase != DISCONNECTED) release(destination) else destination()
        }
    }
    BackHandler { leave(back) }
    confirmation?.let { dialog ->
        StockConfirmDialog(
            stringResource(dialog.title),
            stringResource(dialog.message),
            stringResource(dialog.accept),
            onConfirm = {
                confirmation = null
                when (dialog) {
                    ModuleConfirmation.MOVE -> session.moveToPosition()
                    ModuleConfirmation.POWER -> session.enter(keep)
                    ModuleConfirmation.RESTART -> session.confirmRestart()
                    ModuleConfirmation.RETRY -> session.retryRecognition()
                }
            },
            onDismiss = { confirmation = null },
            confirmEnabled = enabled,
        )
    }
    Column(Modifier.fillMaxSize()) {
        val title = stringResource(R.string.stock_module_replace)
        if (state.canLeave) StockPageHeader(title, { leave(back) }, height = 104.dp)
        else {
            val progress = when (state.phase) {
                VERIFY_ENTRY, REPLACE -> "1/3"
                RESTARTING, RECONNECT_REQUIRED -> "2/3"
                REVIEW -> "3/3"
                else -> ""
            }
            Text("$title  $progress", Modifier.padding(32.dp), style = MaterialTheme.typography.headlineMedium)
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        key(state.phase) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(36.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)) content@{
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!connected && !state.busy) {
                    StockPrimaryButton({ service.connectMachine() }) { Text(stringResource(R.string.connection_retry)) }
                    return@content
                }
                when (state.phase) {
                    DISCONNECTED -> if (!state.busy) {
                        StockPrimaryButton(retry) { Text(stringResource(R.string.fw_retry)) }
                    }
                    UNLOAD -> {
                        Text(stringResource(R.string.swap_unload), style = MaterialTheme.typography.headlineSmall)
                        StockPrimaryButton({ session.confirmUnloaded() }, enabled = enabled) { Text(stringResource(R.string.swap_unloaded)) }
                    }
                    READY -> Row(horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                        Image(painterResource(R.drawable.pic_a400_replace_modules_intro_578x434), null,
                            Modifier.weight(1f).aspectRatio(578f / 434f).clip(RoundedCornerShape(18.dp)))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(stringResource(R.string.swap_intro))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.swap_switch), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                                Switch(keep, { keep = it }, enabled = enabled)
                            }
                            Text(stringResource(R.string.swap_switch_help))
                            Text(stringResource(if (state.printing) R.string.swap_cold else R.string.swap_stop))
                            StockSecondaryButton({ confirmation = ModuleConfirmation.MOVE }, enabled = enabled) { Text(stringResource(R.string.swap_park)) }
                            StockPrimaryButton({ confirmation = ModuleConfirmation.POWER }, enabled = enabled) { Text(stringResource(R.string.swap_start)) }
                        }
                    }
                    VERIFY_ENTRY -> {
                        Text(stringResource(R.string.swap_wait))
                        if (enabled) StockPrimaryButton({ session.verifyEntry() }) { Text(stringResource(R.string.fw_retry)) }
                    }
                    REPLACE -> {
                        if (state.keepEnclosure) {
                            Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                                Text(stringResource(R.string.swap_ports), Modifier.weight(1f))
                                Text(stringResource(R.string.swap_protected), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                            }
                        } else Text(stringResource(R.string.swap_all_ports))
                        Text(stringResource(if (state.keepEnclosure) R.string.swap_instructions else R.string.swap_addon))
                        StockPrimaryButton({ confirmation = ModuleConfirmation.RESTART }, enabled = enabled) { Text(stringResource(R.string.swap_next)) }
                    }
                    RESTARTING, RECONNECT_REQUIRED -> {
                        Text(stringResource(R.string.swap_initializing))
                        if (enabled) StockPrimaryButton({ session.reconnectAndVerify() }) { Text(stringResource(R.string.fw_retry)) }
                    }
                    REVIEW -> {
                        Text(stringResource(R.string.swap_review))
                        Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                            InventoryColumn(R.string.swap_removed, state.removed)
                            InventoryColumn(R.string.swap_added, state.added)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            StockSecondaryButton({ confirmation = ModuleConfirmation.RETRY }, enabled = enabled) { Text(stringResource(R.string.swap_failed)) }
                            StockPrimaryButton({ session.confirmInventory() }, enabled = enabled) { Text(stringResource(R.string.swap_confirm)) }
                        }
                    }
                    COMPLETE -> {
                        Text(stringResource(R.string.swap_done), style = MaterialTheme.typography.headlineMedium)
                        val head = state.guideHead
                        if (head != null) {
                            Text(stringResource(R.string.swap_guide_help))
                            val guide = when (head.deviceId) {
                                0 -> "manual"
                                13 -> "setup"
                                else -> "machiningSetup"
                            }
                            StockPrimaryButton({ select(guide) }, enabled = enabled) {
                                Text(stringResource(if (head.deviceId == 0) R.string.swap_calibrate else R.string.swap_guide))
                            }
                        } else {
                            StockPrimaryButton({ leave(home) }, enabled = enabled) { Text(stringResource(R.string.swap_home)) }
                        }
                        StockSecondaryButton({ leave(back) }, enabled = enabled) {
                            Text(stringResource(if (head == null) R.string.stock_module_assistant else R.string.hotend_skip_calibration))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.InventoryColumn(title: Int, modules: List<ModuleInfo>) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
        if (modules.isEmpty()) Text(stringResource(R.string.swap_empty))
        modules.forEach {
            val name = if (it.deviceId == 17) stringResource(R.string.dryer_title) else moduleName(it.deviceId)
            Text("$name  ·  ${it.serialNumber}")
        }
    }
}
