package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.controller.PurifierGear
import dev.snapmaker.reloaded.job.JobSession
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.protocol.ReadOnlyRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private val ENCLOSURE_DEVICE_IDS = setOf(5, 16)
private const val MAX_ACCESSORY_POLL_ATTEMPTS = 15

/** Enclosure and air purifier polling and control collaborator for [PrintOwner]. */
internal class PrintAccessoryController(
    private val scope: CoroutineScope,
    private val actionLock: Any,
    private val currentSession: () -> JobSession?,
    private val isBusyOrClosing: () -> Boolean,
    private val settingsAllowed: () -> Boolean,
    private val runSettingsAction: (suspend () -> Unit) -> Unit,
) {
    private val mutableAccessories = MutableStateFlow(PrintAccessories())
    val accessories = mutableAccessories.asStateFlow()

    var activeRefresh: Job? = null
        private set

    fun markPresent(present: Boolean) {
        mutableAccessories.value = mutableAccessories.value.copy(present = present)
    }

    fun clear() {
        mutableAccessories.value = PrintAccessories()
    }

    fun reset() {
        activeRefresh = null
        mutableAccessories.value = PrintAccessories()
    }

    /** Optional accessory failures never invalidate core toolhead telemetry. */
    fun refresh(): Boolean = synchronized(actionLock) {
        if (isBusyOrClosing() || !settingsAllowed() || activeRefresh?.isActive == true) return@synchronized false
        val job = requireNotNull(currentSession())
        activeRefresh = scope.launch {
            try {
                val current = readAccessories(job)
                if (currentSession() === job && settingsAllowed()) mutableAccessories.value = current
            } catch (failure: Exception) {
                ensureActive()
                if (currentSession() === job && settingsAllowed()) {
                    mutableAccessories.value = mutableAccessories.value.copy(error = failure.message)
                }
            }
        }
        true
    }

    fun setEnclosureLight(enabled: Boolean) = changeAccessory(
        write = { job, current -> job.setEnclosureLight(enclosure(current).key, if (enabled) 100 else 0) },
        confirmed = { enclosure(it).lightLevel == if (enabled) 100 else 0 },
    )

    fun setEnclosureFan(enabled: Boolean) = changeAccessory(
        write = { job, current -> job.setEnclosureFan(enclosure(current).key, if (enabled) 100 else 0) },
        confirmed = { enclosure(it).fanSpeed == if (enabled) 100 else 0 },
    )

    fun setPurifierEnabled(enabled: Boolean) = changeAccessory(
        write = { job, current ->
            val reported = purifier(current)
            check(reported.externalPower) { "Air purifier external power is disconnected" }
            job.setPurifierEnabled(reported.key, enabled)
        },
        confirmed = { current ->
            val reported = purifier(current)
            check(reported.externalPower) { "Air purifier external power is disconnected" }
            reported.fanWorking == enabled
        },
    )

    fun setPurifierGear(gear: Int) = changeAccessory(
        write = { job, current ->
            require(gear in 1..3)
            job.setPurifierGear(purifier(current).key, PurifierGear.entries[gear])
        },
        confirmed = { purifier(it).fanGear == gear },
    )

    private suspend fun readAccessories(job: JobSession): PrintAccessories {
        val modules = job.query(ReadOnlyCommands.modules())
        val enclosure = modules.singleOrNull { it.deviceId in ENCLOSURE_DEVICE_IDS }
        val purifier = modules.singleOrNull { it.deviceId == 7 }
        val errors = mutableListOf<String>()
        suspend fun <T> read(module: ModuleInfo?, name: String, command: (Int) -> ReadOnlyRequest<T>): T? {
            if (module == null) return null
            return try {
                check(module.status == 2) { "$name unavailable (status ${module.status})" }
                job.query(command(module.key))
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                errors += failure.message ?: "$name query failed"
                null
            }
        }
        return PrintAccessories(
            enclosure != null || purifier != null,
            read(enclosure, "Enclosure", ReadOnlyCommands::enclosureStatus),
            read(purifier, "Air purifier", ReadOnlyCommands::purifierStatus),
            errors.takeIf { it.isNotEmpty() }?.joinToString("; "),
        )
    }

    private fun enclosure(value: PrintAccessories) = checkNotNull(value.enclosure) { value.error ?: "Enclosure unavailable" }
        .also { check(it.status == 2) { "Enclosure unavailable (status ${it.status})" } }

    private fun purifier(value: PrintAccessories) = checkNotNull(value.purifier) { value.error ?: "Air purifier unavailable" }
        .also { check(it.status == 2) { "Air purifier unavailable (status ${it.status})" } }

    private fun changeAccessory(
        write: suspend (JobSession, PrintAccessories) -> Int,
        confirmed: (PrintAccessories) -> Boolean,
    ) = runSettingsAction {
        check(settingsAllowed())
        val job = requireNotNull(currentSession())
        val result = write(job, readAccessories(job))
        check(result == 0) { "Controller rejected accessory adjustment ($result)" }
        // Purifier ACK means CAN send accepted; its module feedback arrives asynchronously.
        repeat(MAX_ACCESSORY_POLL_ATTEMPTS) {
            check(settingsAllowed()) { "Job changed while waiting for accessory feedback" }
            val current = readAccessories(job)
            check(currentSession() === job && settingsAllowed()) { "Job changed while reading accessory feedback" }
            mutableAccessories.value = current
            if (confirmed(current)) return@runSettingsAction
            delay(PrintOwner.ACCESSORY_POLL_MS)
        }
        error("Accessory adjustment timed out waiting for feedback")
    }
}
