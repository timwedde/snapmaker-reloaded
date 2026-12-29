package dev.snapmaker.reloaded.touchscreen.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AndroidSettingsState(
    val machineName: String = "Snapmaker Artisan",
    val failure: Boolean = false,
)

/** Ordinary application APIs only; no stock preferences, hidden APIs or privileged writes. */
class AndroidSettingsOwner(context: Context) {
    private val appContext = context.applicationContext
    private val mutableState = MutableStateFlow(AndroidSettingsState(
        machineName = MachineName.read(appContext),
    ))
    val state = mutableState.asStateFlow()

    fun setMachineName(value: String) {
        val success = MachineName.save(appContext, value)
        mutableState.value = mutableState.value.copy(machineName = MachineName.read(appContext), failure = !success)
    }

    fun clearFailure() { mutableState.value = mutableState.value.copy(failure = false) }

    val appVersion: String = appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName.orEmpty()
}
