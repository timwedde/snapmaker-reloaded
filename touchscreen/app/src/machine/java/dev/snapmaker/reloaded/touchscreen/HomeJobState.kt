package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintViewModel

@Composable
fun rememberHomeJob(): HomeJob? {
    val application = LocalContext.current.applicationContext as Application
    val factory = remember(application) { ViewModelProvider.AndroidViewModelFactory(application) }
    val model: MachinePrintViewModel = viewModel(factory = factory)
    val service by model.service.collectAsStateWithLifecycle()
    val bound = service ?: return null
    val owner = bound.owner
    val state by owner.state.collectProjectedWithLifecycle { it.copy(servedThroughLine = null) }
    val machineState by bound.connection.state.collectProjectedWithLifecycle { it.connection to it.controllerState }
    val busy by owner.busy.collectAsStateWithLifecycle()
    LaunchedEffect(service, machineState.first, machineState.second, state.identity, state.phase, busy) {
        bound.checkHomeRecovery()
    }
    return HomeJob(owner, state)
}
