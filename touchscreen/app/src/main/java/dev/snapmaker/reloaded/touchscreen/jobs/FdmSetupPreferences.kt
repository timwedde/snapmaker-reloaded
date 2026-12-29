package dev.snapmaker.reloaded.touchscreen.jobs

import android.annotation.SuppressLint
import android.content.Context
import dev.snapmaker.reloaded.job.FdmSetupKey
import dev.snapmaker.reloaded.job.FdmSetupMilestone
import dev.snapmaker.reloaded.job.FdmSetupProgressStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Independent replacement-app preferences, keyed by the controller and toolhead serials. */
class FdmSetupPreferences(context: Context, private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : FdmSetupProgressStore {
    private val preferences = context.getSharedPreferences("fdm-setup-progress", Context.MODE_PRIVATE)

    override suspend fun read(key: FdmSetupKey): FdmSetupMilestone = withContext(ioDispatcher) {
        val saved = preferences.getString("${key.machineSerial}:${key.headSerial}", null)
        if (saved == null) FdmSetupMilestone.NONE
        else checkNotNull(FdmSetupMilestone.entries.singleOrNull { it.name == saved }) { "Invalid saved setup milestone" }
    }

    @SuppressLint("UseKtx") // Handoff must check commit's Boolean result; KTX edit returns Unit.
    override suspend fun write(key: FdmSetupKey, milestone: FdmSetupMilestone) = withContext(ioDispatcher) {
        check(preferences.edit().putString("${key.machineSerial}:${key.headSerial}", milestone.name).commit()) { "Could not save setup progress" }
    }
}
