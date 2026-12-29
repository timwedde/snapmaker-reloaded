package dev.snapmaker.reloaded.machine

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Receives validated observations synchronously, before UI flows can conflate them. Must not block. */
class EmergencyObserver(val onEmergency: (EmergencyObservation) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<EmergencyObserver>
}
