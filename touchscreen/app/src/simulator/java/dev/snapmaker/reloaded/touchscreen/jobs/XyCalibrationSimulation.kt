package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.job.XyCalibrationPhase
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Simulator fixtures stay outside the shared workflow and use its action serialization. */
class XyCalibrationSimulation(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private var peer: SimulatedJobController? = null
    fun createTransport(): ByteTransport =
        SimulatedJobController(subscriptionScope = scope).also {
            it.simulateHomed(false)
            peer = it
        }

    fun simulateTemperaturesReady(owner: XyCalibrationOwner) = owner.perform { core ->
        val targets = checkNotNull(core.state.value.targets)
        check(core.state.value.phase == XyCalibrationPhase.HEATING)
        checkNotNull(peer).apply {
            simulateNozzleTemperature(0, targets.left.toDouble())
            simulateNozzleTemperature(1, targets.right.toDouble())
            simulateBedTemperature(0, targets.bed.toDouble())
            simulateBedTemperature(1, core.state.value.bed!!.zones.single { it.index == 1 }.targetTemperature.toDouble())
        }
        core.refresh()
    }

    fun simulateRefillTemperature(owner: XyCalibrationOwner) = owner.perform { core ->
        simulateXyRefillTemperature(checkNotNull(peer), core.state.value)
        core.refresh()
    }

    fun simulateFilamentPresence(owner: XyCalibrationOwner, present: Boolean) = owner.perform { core ->
        simulateXyFilament(checkNotNull(peer), core.state.value, present)
        core.refresh()
    }

    fun stepPrint(owner: XyCalibrationOwner) = owner.perform { core ->
        advanceSimulatedXyPrint(checkNotNull(peer), core, ioDispatcher)
    }

    fun finishSimulatedPrint(owner: XyCalibrationOwner) = owner.perform { core ->
        do { advanceSimulatedXyPrint(checkNotNull(peer), core, ioDispatcher) }
        while (!checkNotNull(peer).state.value.completed)
    }
}
