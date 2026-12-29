package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.runtime.*
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.control.FdmAccessorySettings
import dev.snapmaker.reloaded.control.PurifierAutomation
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.jobs.AccessoryControls
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

internal class MachiningAccessories(private val machine: MachiningMachine) : AccessoryControls {
    private var automation by mutableStateOf(emptyMap<AccessoryWorkType, PurifierAutomation>())
    private val enclosure get() = machine.snapshot.enclosures.single()
    private val purifier get() = machine.snapshot.purifiers.single()
    val settings get() = FdmAccessorySettings(machine.snapshot.enclosures.singleOrNull(),
        machine.snapshot.purifiers.singleOrNull(), automation)

    private suspend fun readAutomation(wire: ControllerSession) {
        suspend fun <T> read(query: ControllerQuery<ControllerReply<T>>): T {
            val reply = query.decodeResponse(wire.request(query.commandSet, query.commandId, query.payload))
            check(reply.result == 0)
            return checkNotNull(reply.value)
        }
        automation = AccessoryWorkType.entries.associateWith {
            PurifierAutomation(read(PurifierCommands.readAutomaticStart(purifier.key, it)),
                read(PurifierCommands.readAutomaticStopDelay(purifier.key, it)))
        }
    }

    fun load() = machine.perform { readAutomation(it) }

    private fun change(command: ControllerCommand<Unit>, confirmed: suspend (ControllerSession) -> Boolean) =
        machine.perform { wire ->
            machine.send(wire, command)
            withTimeout(3000) { while (!confirmed(wire)) delay(200) }
        }

    override fun setEnclosureLight(enabled: Boolean) = change(EnclosureCommands.light(enclosure.key, if (enabled) 100 else 0)) {
        (it.query(ReadOnlyCommands.enclosureStatus(enclosure.key)).lightLevel > 0) == enabled
    }
    override fun setEnclosureFan(enabled: Boolean) = change(EnclosureCommands.fan(enclosure.key, if (enabled) 100 else 0)) {
        (it.query(ReadOnlyCommands.enclosureStatus(enclosure.key)).fanSpeed > 0) == enabled
    }
    override fun setEnclosureDoorDetection(type: AccessoryWorkType, enabled: Boolean) =
        change(EnclosureCommands.doorDetection(enclosure.key, type, enabled)) {
            it.query(ReadOnlyCommands.enclosureStatus(enclosure.key)).doorChecks.single { c -> c.workType == type.wireValue }.enabled == enabled
        }
    override fun setPurifierEnabled(enabled: Boolean) = change(PurifierCommands.enabled(purifier.key, enabled)) {
        it.query(ReadOnlyCommands.purifierStatus(purifier.key)).fanWorking == enabled
    }
    override fun setPurifierGear(gear: PurifierGear) = change(PurifierCommands.gear(purifier.key, gear)) {
        it.query(ReadOnlyCommands.purifierStatus(purifier.key)).fanGear == gear.wireValue
    }
    override fun setPurifierAutoStart(enabled: Boolean, type: AccessoryWorkType) =
        change(PurifierCommands.automaticStart(purifier.key, type, enabled)) {
            readAutomation(it)
            automation[type]?.autoStart == enabled
        }
    override fun setPurifierStopDelay(seconds: Int, type: AccessoryWorkType) =
        change(PurifierCommands.automaticStopDelay(purifier.key, type, seconds)) {
            readAutomation(it)
            automation[type]?.stopDelaySeconds == seconds
        }
}
