package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.touchscreen.updates.updateUnclaimed
import dev.snapmaker.reloaded.machine.DashboardState
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintService
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintViewModel
import kotlinx.coroutines.*

@Composable
internal fun rememberFactoryReset(state: DashboardState): (suspend () -> Int)? {
    val application = LocalContext.current.applicationContext as Application
    val binding: MachinePrintViewModel = viewModel(factory = remember(application) {
        ViewModelProvider.AndroidViewModelFactory(application)
    })
    val service by binding.service.collectAsStateWithLifecycle()
    val bound = service ?: return null
    val snapshot = state.snapshot ?: return null
    if (snapshot.product.model != 3 || !snapshot.modules.supportsReset() || !bound.availableForReset()) return null
    val wire = runCatching { bound.connection.borrow().controller }.getOrNull() ?: return null
    return { bound.factoryReset(wire) }
}

private fun MachinePrintService.availableForReset() = connection.connected && canChangeWorkflow &&
    updateUnclaimed()

/** Called under the service routing mutex. Never replace or reconnect an existing owner. */
internal suspend fun performFactoryReset(service: MachinePrintService, expected: ControllerSession,
    unclaimed: () -> Boolean): Int {
    val inventory = service.connection.state.value.snapshot?.modules ?: return R.string.reset_blocked
    fun admitted() = unclaimed() && service.availableForReset() &&
        service.connection.borrow().controller === expected && service.connection.state.value.snapshot?.modules == inventory
    if (!admitted() || service.checkSelfPermission("android.permission.NETWORK_SETTINGS") != PackageManager.PERMISSION_GRANTED)
        return R.string.reset_blocked
    val remote = service.luban.server
    val running = remote.state.value.address != null
    try {
        remote.stop()
        val result = resetController(expected, inventory, ::admitted)
        if (result != R.string.reset_ack) return result
        // Complete local persistence even if the settings screen goes away after the ACK.
        return withContext(NonCancellable + Dispatchers.IO) {
            try {
                resetTouchscreen(service.application as ArtisanApplication)
                R.string.reset_restart_failed
            } catch (_: Exception) {
                R.string.reset_partial
            }
        }
    } finally {
        service.connection.refresh()
        if (running && service.connection.connected && unclaimed()) service.luban.start()
    }
}
