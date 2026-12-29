package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.runtime.Immutable
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.machining.SetupStep.*

internal enum class SetupStep { GOGGLES, MATERIAL, BIT, TOOLS, MANUAL_FOCUS, THICKNESS, PLATFORM, CENTER, CAMERA, COMPLETE }

/** Only whole stock milestones survive leaving the guide. Never restore physical confirmations. */
@Immutable
internal data class MachiningSetup(val key: String, val steps: List<SetupStep>) {
    val configurationKey get() = "configuration:" + key.substringBeforeLast(':')

    fun resume(saved: String?, previous: String? = null): SetupStep = when {
        previous != null && previous != key -> steps.first()
        saved == COMPLETE.name -> COMPLETE
        saved == CAMERA.name && CAMERA in steps -> CAMERA
        else -> steps.first()
    }

    companion object {
        fun from(serial: Long, modules: List<ModuleInfo>): MachiningSetup? {
            val head = modules.activeHead() ?: return null
            val rotary = modules.filter { it.deviceId == 6 }
            if (serial <= 0L || head.serialNumber <= 0L || rotary.size > 1 ||
                rotary.any { it.status != 2 || it.serialNumber <= 0L }) return null
            val steps = when {
                head.deviceId in cncHeads -> listOf(GOGGLES, MATERIAL, BIT, TOOLS)
                head.deviceId !in laserHeads -> return null
                rotary.isNotEmpty() -> listOf(CENTER)
                head.deviceId == 2 -> listOf(MANUAL_FOCUS, CAMERA)
                head.deviceId == 14 -> listOf(THICKNESS, CAMERA)
                else -> listOf(PLATFORM)
            }
            return MachiningSetup("$serial:${head.deviceId}:${head.serialNumber}:${rotary.singleOrNull()?.serialNumber}", steps)
        }
    }
}
