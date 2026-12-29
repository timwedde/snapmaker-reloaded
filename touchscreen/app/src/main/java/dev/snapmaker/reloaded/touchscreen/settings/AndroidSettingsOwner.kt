package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Activity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AndroidSettingsState(
    val machineName: String = "Snapmaker Artisan",
    val failure: Boolean = false,
)

/** Ordinary application APIs only; no stock preferences, hidden APIs or privileged writes. */
class AndroidSettingsOwner(private val activity: Activity) {
    private val mutableState = MutableStateFlow(AndroidSettingsState(
        machineName = MachineName.read(activity),
    ))
    val state = mutableState.asStateFlow()

    fun setMachineName(value: String) {
        val success = MachineName.save(activity, value)
        mutableState.value = mutableState.value.copy(machineName = MachineName.read(activity), failure = !success)
    }

    fun clearFailure() { mutableState.value = mutableState.value.copy(failure = false) }

    val appVersion: String = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
}
