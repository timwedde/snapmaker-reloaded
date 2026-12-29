package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.settings.TextKeyboard
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun LaserPassword(serial: String, dismiss: () -> Unit, submit: (String) -> Unit) {
    TextKeyboard(stringResource(R.string.lsr_unlock), "", stringResource(R.string.lsr_password),
        valid = { laserPasswordMatches(serial, it) }, onDismiss = dismiss, onDone = submit,
        password = true, maxLength = 4)
}

@Composable
internal fun rememberLaserOperator(machine: MachiningMachine? = null): AtomicBoolean? {
    var visible by remember(machine) { mutableStateOf<AtomicBoolean?>(null) }
    LifecycleResumeEffect(machine) {
        val token = AtomicBoolean(true)
        visible = token
        onPauseOrDispose {
            token.set(false)
            visible = null
            machine?.stopSpindleOnExit()
        }
    }
    return visible
}

internal data class LaserIdentity(val product: ProductInfo, val head: ModuleInfo)

@Composable
internal fun LaserUnlockPrompt(model: DashboardViewModel, allowed: Boolean) {
    val observed by model.state.collectProjectedWithLifecycle { state ->
        val snapshot = state.snapshot
        val head = snapshot?.modules?.activeHead()
        val identity = if (snapshot != null && head != null && head.deviceId in aimingHeads &&
            state.connection == ConnectionState.CONNECTED) LaserIdentity(snapshot.product, head) else null
        identity to (identity != null && snapshot?.laserLocks?.get(identity.head.key)?.enabled == true &&
            state.controllerState?.mode == ControllerMode.IDLE && state.faults?.faults.isNullOrEmpty())
    }
    val identity = observed.first
    var dismissed by remember(identity) { mutableStateOf(false) }
    if (!allowed || dismissed || identity == null || !observed.second) return
    val unlock = rememberStartupUnlock() ?: return
    val visible = rememberLaserOperator() ?: return
    var submitting by remember(identity) { mutableStateOf(false) }
    var failed by remember(identity) { mutableStateOf(false) }
    key(identity, visible) {
        val scope = rememberCoroutineScope()
        if (failed) {
            StockConfirmDialog(stringResource(R.string.lsr_unlock), stringResource(R.string.lsr_unlock_failed),
                stringResource(R.string.lsr_unlock), { failed = false }, { dismissed = true }, useStockButtons = true)
        } else if (!submitting) {
            LaserPassword(identity.product.productSerialNumber, { dismissed = true }) { password ->
                submitting = true
                scope.launch {
                    try {
                        unlock(identity, password, visible)
                        dismissed = true
                    } catch (failure: Exception) {
                        ensureActive()
                        failed = true
                    } finally {
                        submitting = false
                    }
                }
            }
        }
    }
}
