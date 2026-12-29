package dev.snapmaker.reloaded.touchscreen.settings

import androidx.compose.runtime.Composable
import dev.snapmaker.reloaded.machine.DashboardState

@Composable
internal fun rememberFactoryReset(state: DashboardState): (suspend () -> Int)? = null
