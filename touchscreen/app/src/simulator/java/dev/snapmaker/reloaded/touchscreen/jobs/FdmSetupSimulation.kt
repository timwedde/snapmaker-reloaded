package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.job.FdmSetupStage
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Cold, unhomed fixture machine; synthetic input never proves physical setup quality. */
class FdmSetupSimulation(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private var peer: SimulatedJobController? = null

    fun createTransport(): ByteTransport =
        SimulatedJobController(subscriptionScope = scope, coldBootAmbientCelsius = 25.0).also {
            it.simulateZProbeReturn(0, 20.0)
            it.simulateZProbeReturn(1, 21.5)
            it.simulateFilamentPresence(0, false)
            it.simulateFilamentPresence(1, false)
            peer = it
        }

    fun simulateTargets(owner: FdmSetupOwner) = owner.perform {
        val (fdm, bedStatus) = when (state.value.stage) {
            FdmSetupStage.LOADING -> loading.state.value.fdm to loading.state.value.bed
            FdmSetupStage.BED -> bed.state.value.fdm to bed.state.value.bed
            FdmSetupStage.XY -> xy.state.value.fdm to xy.state.value.bed
            else -> error("This setup stage has no heating fixture")
        }
        val controller = checkNotNull(peer)
        checkNotNull(fdm).extruders.forEach { controller.simulateNozzleTemperature(it.index, it.targetTemperature) }
        checkNotNull(bedStatus).zones.forEach { controller.simulateBedTemperature(it.index, it.targetTemperature.toDouble()) }
        when (state.value.stage) {
            FdmSetupStage.LOADING -> loading.refresh()
            FdmSetupStage.BED -> bed.refresh()
            FdmSetupStage.XY -> xy.refresh()
            else -> Unit
        }
    }

    fun simulateFilamentPresent(owner: FdmSetupOwner) = owner.perform {
        val nozzle = checkNotNull(loading.state.value.selected)
        checkNotNull(peer).simulateFilamentPresence(nozzle.wireValue, true)
        loading.refresh()
    }

    /** Probe-abort completion remains available while the serialized cancel action waits. */
    fun advanceProbe(owner: FdmSetupOwner) {
        val core = owner.session.value ?: return
        if (!core.state.value.connected || core.state.value.stage != FdmSetupStage.BED) return
        val controller = peer ?: return
        val native = controller.autoBedCalibrationState()
        if (!native.running || owner.busy.value && !native.abortRequested) return
        controller.advanceAutoBedProbe(20.0)
    }

    fun simulateRefillTemperature(owner: FdmSetupOwner) = owner.perform {
        simulateXyRefillTemperature(checkNotNull(peer), xy.state.value)
        xy.refresh()
    }

    fun simulateXyFilamentPresence(owner: FdmSetupOwner, present: Boolean) = owner.perform {
        simulateXyFilament(checkNotNull(peer), xy.state.value, present)
        xy.refresh()
    }

    fun stepPrint(owner: FdmSetupOwner) = owner.perform {
        advanceSimulatedXyPrint(checkNotNull(peer), xy, ioDispatcher)
    }

    fun finishSimulatedPrint(owner: FdmSetupOwner) = owner.perform {
        do { advanceSimulatedXyPrint(checkNotNull(peer), xy, ioDispatcher) }
        while (!checkNotNull(peer).state.value.completed)
    }
}
