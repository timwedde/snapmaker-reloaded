package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.ControllerStateReport
import dev.snapmaker.reloaded.protocol.SacpFrame
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** A workflow borrows the app's connection; standalone runtimes own their connection. */
class ControllerLease private constructor(val controller: ControllerSession, val ownsConnection: Boolean) {
    private var events: ControllerSession.Events? = null
    private var connected: () -> Unit = {}
    private var attached = false

    fun callbacks(onConnected: () -> Unit = {}, onLost: (String) -> Unit = {},
        onFrame: suspend (SacpFrame) -> Unit = {}, retireSequences: (Int, Int) -> Unit = { _, _ -> },
        onFaults: (FaultObservation) -> Unit = {}, onControllerState: (ControllerStateReport) -> Unit = {}) {
        check(!attached)
        connected = onConnected
        events = ControllerSession.Events(onLost, onFrame, retireSequences, onFaults, onControllerState)
    }

    suspend fun connect() {
        if (ownsConnection) controller.connect()
        check(controller.connected) { "Connect the machine using the main connection control first" }
        events?.let { controller.attach(it); attached = true }
        // Initial state must be serialized with reports and loss notifications. A collector
        // applying its first (empty) sample can otherwise overwrite connected = true.
        synchronized(controller) {
            check(controller.connected) { "Controller disconnected during workflow attachment" }
            connected()
            controller.faults.value?.let { events?.onFaults?.invoke(it) }
        }
    }

    suspend fun close() {
        try { if (attached) events?.let { controller.detach(it) } }
        finally {
            attached = false
            try { if (ownsConnection) controller.close() }
            finally { synchronized(controller) { events?.onLost?.invoke("Controller workflow closed") } }
        }
    }

    companion object {
        fun borrowed(controller: ControllerSession) = ControllerLease(controller, false)
        fun owned(scope: CoroutineScope, transport: () -> ByteTransport,
            dispatcher: CoroutineDispatcher = Dispatchers.IO) =
            ControllerLease(ControllerSession(scope, transport, dispatcher), true)
    }
}
