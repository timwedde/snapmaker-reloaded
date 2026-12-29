package dev.snapmaker.reloaded.touchscreen.machining

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

/** One operator preference for flat jobs and manual tool setup. Never persist positions or approvals. */
internal class OriginMode(context: Context) {
    private val preferences = context.getSharedPreferences("machining-setup", Context.MODE_PRIVATE)
    var advanced by mutableStateOf(preferences.getBoolean("advanced-origin", false))
        private set

    fun select(value: Boolean) {
        advanced = value
        preferences.edit { putBoolean("advanced-origin", value) }
    }
}

@Composable
internal fun rememberOriginMode(): OriginMode {
    val context = LocalContext.current.applicationContext
    return remember(context) { OriginMode(context) }
}
