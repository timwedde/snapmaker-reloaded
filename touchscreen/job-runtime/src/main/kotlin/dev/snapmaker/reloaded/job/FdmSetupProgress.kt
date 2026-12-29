package dev.snapmaker.reloaded.job

/** Guide history only. Controller offsets, mesh and in-flight operations are never restored here. */
enum class FdmSetupMilestone { NONE, LOADED, Z_AND_BED, COMPLETE }

data class FdmSetupKey(val machineSerial: Long, val headSerial: Long)

interface FdmSetupProgressStore {
    suspend fun read(key: FdmSetupKey): FdmSetupMilestone
    suspend fun write(key: FdmSetupKey, milestone: FdmSetupMilestone)
}
