package dev.snapmaker.reloaded.machine

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

import dev.snapmaker.reloaded.protocol.*

/** Presence records an emergency episode; null pressed means its input position is unknown. */
data class EmergencyObservation(val pressed: Boolean? = null)

/** Startup snapshot and received events. Emergency history survives clear. */
data class FaultObservation(val faults: List<MachineFault>, val restrictions: List<Int>,
    val emergency: EmergencyObservation? = null)

enum class InventoryFormat { UNKNOWN, STOCK, VERSIONED }

/** Reader-owned receipt handling. Serial progress comes from controller requests and reports,
 * never app responses. Older events are acknowledged without restoring older restrictions or
 * resurrecting cleared faults; consequently delayed distinct faults can remain unobserved.
 */
class FaultReceiver {
    @Volatile var inventoryFormat = InventoryFormat.UNKNOWN
        private set

    var observation: FaultObservation? = null
        private set
    private var controllerSequence: Int? = null
    // Accumulate observed progress so a fault-free telemetry interval longer than
    // half a cycle does not make the next event compare against an ancient uint16.
    private var controllerPosition = 0L
    private var eventPosition: Long? = null
    private var latestEvent: SacpFrame? = null

    private var touched: MutableSet<Pair<Int, Int>>? = mutableSetOf()

    suspend fun queryInventory(link: SacpConnection, publish: (FaultObservation) -> Unit) {
        val query = FaultNotifications.inventory()
        link.request(query.commandSet, query.commandId, query.payload, onReply = { payload ->
            val previous = observation
            mergeInventory(payload)
            if (observation !== previous) publish(checkNotNull(observation))
        })
    }

    /** Reader only. Live events win for each changed fault and carry a complete ban list. */
    internal fun mergeInventory(payload: ByteArray) {
        val changed = checkNotNull(touched)
        touched = null
        if (FaultNotifications.hasStockLayout(payload)) {
            inventoryFormat = InventoryFormat.STOCK
            return
        }
        val inventory = try {
            FaultNotifications.inventory().decodeResponse(payload)
        } catch (_: ProtocolException) {
            // An invalid versioned reply cannot negotiate stock mode.
            return
        }
        inventoryFormat = InventoryFormat.VERSIONED
        val current = observation
        val additions = inventory.faults.filterNot { (it.owner to it.code) in changed }
        val restrictions = if (changed.isEmpty()) inventory.restrictions else current?.restrictions.orEmpty()
        if (additions.isEmpty() && restrictions == current?.restrictions.orEmpty()) return
        val emergency = current?.emergency ?: if (additions.any { it.owner == 517 }) EmergencyObservation() else null
        observation = FaultObservation(current?.faults.orEmpty() + additions, restrictions, emergency)
    }

    /** Mode11 proves an emergency episode, not the physical button's current position. */
    fun observeEmergencyStop(): FaultObservation {
        if (observation?.emergency == null) observation = (observation ?: FaultObservation(emptyList(), emptyList()))
            .copy(emergency = EmergencyObservation())
        return checkNotNull(observation)
    }

    fun observeSequence(sequence: Int) {
        val previous = controllerSequence
        if (previous == null) controllerSequence = sequence
        else {
            val distance = (sequence - previous) and 0xffff
            if (distance in 1..0x7fff) {
                controllerPosition += distance
                controllerSequence = sequence
            }
        }
    }

    suspend fun receive(frame: SacpFrame, acknowledge: suspend (ByteArray) -> Unit): FaultObservation? {
        val event = FaultNotifications.decode(frame)
        observeSequence(frame.sequence)
        val distanceBack = (checkNotNull(controllerSequence) - frame.sequence) and 0xffff
        val position = controllerPosition - distanceBack
        if (eventPosition == position) {
            val previous = checkNotNull(latestEvent)
            check(previous.commandId == frame.commandId && previous.payload.contentEquals(frame.payload)) {
                "Controller reused a fault sequence with different payload"
            }
        }
        // Receipt is sent for valid duplicates and older events too, before publishing state.
        acknowledge(SacpCodec.encode(FaultNotifications.acknowledge(frame)))
        // Exactly half the uint16 range has no serial ordering in either direction.
        if (distanceBack != 0x8000 && (eventPosition == null || position > checkNotNull(eventPosition))) {
            touched?.let { keys ->
                when (event) {
                    is FaultNotification.Raised -> keys.add(event.fault.owner to event.fault.code)
                    is FaultNotification.Cleared -> event.faults.forEach { keys.add(it.owner to it.code) }
                }
            }
            val emergency = when (event) {
                is FaultNotification.Raised -> if (event.fault.owner == 517) EmergencyObservation(true) else observation?.emergency
                is FaultNotification.Cleared -> if (event.faults.any { it.owner == 517 }) EmergencyObservation(false) else observation?.emergency
            }
            observation = FaultObservation(FaultNotifications.apply(observation?.faults.orEmpty(), event), event.restrictions, emergency)
            eventPosition = position
            latestEvent = frame.copy(payload = frame.payload.copyOf())
        }
        return observation
    }
}

/** Receives validated observations synchronously, before UI flows can conflate them. Must not block. */
class EmergencyObserver(val onEmergency: (EmergencyObservation) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<EmergencyObserver>
}
