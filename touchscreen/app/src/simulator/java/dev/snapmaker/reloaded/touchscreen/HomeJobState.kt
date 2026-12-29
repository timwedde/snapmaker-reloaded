package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
fun rememberHomeJob(): HomeJob? {
    val application = LocalContext.current.applicationContext as Application
    val factory = remember(application) { ViewModelProvider.AndroidViewModelFactory(application) }
    val model: DashboardViewModel = viewModel(factory = factory)
    val service by model.service.collectAsStateWithLifecycle()
    val owner = service?.owner ?: return null
    val state by owner.state.collectProjectedWithLifecycle { it.copy(servedThroughLine = null) }
    return HomeJob(owner, state)
}
