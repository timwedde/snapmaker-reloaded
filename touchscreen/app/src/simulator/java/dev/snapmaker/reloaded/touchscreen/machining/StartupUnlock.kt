package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.DashboardViewModel
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun rememberStartupUnlock(): (suspend (LaserIdentity, String, AtomicBoolean) -> Unit)? {
    val model: DashboardViewModel = viewModel()
    val service by model.service.collectAsStateWithLifecycle()
    val machine = service?.machining?.collectAsStateWithLifecycle()?.value ?: return null
    return { expected, password, visible ->
        check(machine.idle && LaserIdentity(machine.snapshot.product, machine.head) == expected)
        machine.unlockAtStartup(password, visible)
        model.refresh()
    }
}
