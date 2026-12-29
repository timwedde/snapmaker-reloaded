package dev.snapmaker.reloaded.touchscreen.remote

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintViewModel

@Composable
fun rememberLuban(): LubanOwner? {
    val application = LocalContext.current.applicationContext as Application
    val factory = remember(application) { ViewModelProvider.AndroidViewModelFactory(application) }
    val connector: MachinePrintViewModel = viewModel(factory = factory)
    val service by connector.service.collectAsStateWithLifecycle()
    return service?.luban
}
