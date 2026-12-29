package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.machine.DashboardState
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintService
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintViewModel

@Composable
internal fun rememberFactoryReset(state: DashboardState): (suspend () -> Int)? {
    val application = LocalContext.current.applicationContext as Application
    val binding: MachinePrintViewModel = viewModel(factory = remember(application) {
        ViewModelProvider.AndroidViewModelFactory(application)
    })
    val service by binding.service.collectAsStateWithLifecycle()
    val bound = service ?: return null
    val snapshot = state.snapshot ?: return null
    if (snapshot.product.model != 3 || !snapshot.modules.isFdmMachine() || !bound.availableForReset()) return null
    val wire = runCatching { bound.connection.borrow().controller }.getOrNull() ?: return null
    return { bound.factoryReset(wire) }
}

private fun MachinePrintService.availableForReset() = connection.connected && canChangeWorkflow &&
    !owner.hasRecord.value && !owner.busy.value && !owner.recoveryMode.value &&
    owner.state.value.phase == JobPhase.EMPTY && !owner.state.value.connected &&
    !luban.busy.value && luban.server.state.value.client == null &&
    (application as ArtisanApplication).emergency.state.value.observation == null

/** Called under the service routing mutex. Never replace or reconnect an existing owner. */
internal suspend fun performFactoryReset(service: MachinePrintService, expected: ControllerSession,
    unclaimed: () -> Boolean): Int {
    val inventory = service.connection.state.value.snapshot?.modules ?: return R.string.reset_blocked
    return resetFdm(expected, inventory) {
        unclaimed() && service.availableForReset() && service.connection.borrow().controller === expected &&
            service.connection.state.value.snapshot?.modules == inventory
    }.also { service.connection.refresh() }
}
