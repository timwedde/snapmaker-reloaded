package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.EmergencyStopPhase
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.CoroutineScope

/** Button input and restart rediscovery fixtures; no power isolation or physical safety model. */
class EmergencyStopSimulation(private val scope: CoroutineScope) {
    private var peer: SimulatedJobController? = null
    private var pressed = true
    private var restarted = false

    fun createTransport(): ByteTransport {
        if (peer?.replacementState()?.restartRequested == true) restarted = true
        return SimulatedJobController(subscriptionScope = scope, emergencyButtonPressed = pressed).also {
            it.simulateControllerState(if (restarted && !pressed) ControllerMode.IDLE.code else ControllerMode.EMERGENCY_STOP.code)
            peer = it
        }
    }

    fun setPressed(owner: EmergencyStopOwner, value: Boolean) = owner.perform { core ->
        check(core.state.value.connected && core.state.value.phase == EmergencyStopPhase.OBSERVING)
        checkNotNull(peer).simulateEmergencyButton(value)
        pressed = value
        core.refresh()
    }
}
