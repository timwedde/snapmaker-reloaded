package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.HotendReplacementPhase
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Explicit fixture inputs for temperature and the next synthetic controller connection. */
class HotendReplacementSimulation(private val scope: CoroutineScope) {
    private var peer: SimulatedJobController? = null
    private val mutableNextHotendIds = MutableStateFlow(listOf(0, 0))
    val nextHotendIds = mutableNextHotendIds.asStateFlow()

    fun createTransport(): ByteTransport =
        SimulatedJobController(subscriptionScope = scope, hotendIds = nextHotendIds.value,
            coldBootAmbientCelsius = 25.0).also {
            it.simulateHomed(false)
            peer = it
        }

    fun selectNextHotend(owner: HotendReplacementOwner, extruder: Extruder, rawId: Int) {
        val state = owner.state.value
        if (state.busy || !state.connected || state.phase != HotendReplacementPhase.REPLACE_HOTEND) return
        require(rawId in setOf(0, 1, 2, 4))
        mutableNextHotendIds.update { ids -> ids.toMutableList().also { it[extruder.wireValue] = rawId } }
    }

    fun simulateHeated(owner: HotendReplacementOwner) = owner.perform { core ->
        val state = core.state.value
        check(state.phase == HotendReplacementPhase.HEATING)
        checkNotNull(peer).simulateNozzleTemperature(0, state.leftTemperature.toDouble())
        checkNotNull(peer).simulateNozzleTemperature(1, state.rightTemperature.toDouble())
        core.refresh()
    }

    fun simulateCooled(owner: HotendReplacementOwner) = owner.perform { core ->
        check(core.state.value.phase == HotendReplacementPhase.COOLING)
        checkNotNull(peer).simulateNozzleTemperature(0, 45.0)
        checkNotNull(peer).simulateNozzleTemperature(1, 45.0)
        core.refresh()
    }
}
