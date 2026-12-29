package dev.snapmaker.reloaded.touchscreen.machining

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintViewModel
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun rememberStartupUnlock(): (suspend (LaserIdentity, String, AtomicBoolean) -> Unit)? {
    val application = LocalContext.current.applicationContext as Application
    val model: MachinePrintViewModel = viewModel(factory = remember(application) {
        ViewModelProvider.AndroidViewModelFactory(application)
    })
    val service by model.service.collectAsStateWithLifecycle()
    val bound = service ?: return null
    val busy by bound.owner.busy.collectAsStateWithLifecycle()
    val retained by bound.owner.hasRecord.collectAsStateWithLifecycle()
    val remote by bound.luban.server.state.collectAsStateWithLifecycle()
    if (busy || retained || remote.hasClient || remote.busy) return null
    return bound::unlockAtStartup
}
