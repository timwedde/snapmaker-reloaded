package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.simulator.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Synthetic peer, flash and sensor input; never used as native recovery evidence. */
class PrintSimulation(private val scope: CoroutineScope, private val recoveryStore: SimulatedRecoveryStore) {
    private var peer: SimulatedJobController? = null
    private val mutableState = MutableStateFlow(SimulatedJobState())
    val state = mutableState.asStateFlow()
    private val mutableScenario = MutableStateFlow(JobScenario.NORMAL)
    val scenario = mutableScenario.asStateFlow()

    fun createTransport(): ByteTransport = attach(SimulatedJobController(mutableScenario.value,
        subscriptionScope = scope, recovery = recoveryStore.read(), onRecoveryCleared = recoveryStore::clear))

    // Machining jobs borrow the same peer that holds calibration and work coordinates.
    internal fun machiningTransport(head: Int, rotary: Boolean): ByteTransport =
        attach(SimulatedJobController(subscriptionScope = scope, toolheadId = head, rotary = rotary))

    private fun attach(current: SimulatedJobController): ByteTransport {
        peer = current
        val collector = scope.launch { current.state.collect { if (peer === current) mutableState.value = it } }
        return object : ByteTransport {
            override fun read(buffer: ByteArray): Int = current.read(buffer)
            override fun write(bytes: ByteArray) = current.write(bytes)
            override fun close() {
                try { current.close() }
                finally {
                    collector.cancel()
                    if (peer === current) peer = null
                }
            }
        }
    }

    fun scenario(owner: PrintOwner, value: JobScenario) {
        if (!owner.busy.value && !owner.hasRecord.value) mutableScenario.value = value
    }

    fun step(owner: PrintOwner) = owner.runFixture { checkNotNull(peer).advance() }

    fun spindle(owner: PrintOwner, head: Int) = owner.runFixture { job ->
        check(job.state.value.phase == JobPhase.WORKING)
        checkNotNull(peer).simulateJobSpindle(if (head == 15) 12000 else 50)
    }

    fun powerLoss(owner: PrintOwner) = owner.runFixture { job ->
        check(job.state.value.phase in setOf(JobPhase.WORKING, JobPhase.PAUSED))
        val current = checkNotNull(peer)
        recoveryStore.save(current.checkpoint())
        current.powerLoss()
    }

    fun issue(owner: PrintOwner, code: Int) = owner.runFixture { job ->
        check(job.state.value.phase !in setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.UNKNOWN, JobPhase.COMPLETED, JobPhase.STOPPED))
        val current = checkNotNull(peer)
        check(!current.state.value.awaitingBatch) { "Wait for the pending batch before injecting a report" }
        current.notifyIssue(code)
    }

    fun runout(owner: PrintOwner) = owner.runFixture { job ->
        check(job.state.value.phase == JobPhase.WORKING)
        checkNotNull(peer).simulateFilamentRunout()
    }

    fun checkRunout(owner: PrintOwner) = owner.runFixture(settings = true) { job ->
        check(job.state.value.phase == JobPhase.PAUSED)
        check(checkNotNull(peer).checkFilamentRunout()) { "The active sensor still reports filament absent" }
    }

    fun filamentPresence(owner: PrintOwner, present: Boolean) = owner.runFixture(settings = true) { job ->
        check(job.state.value.canRefill)
        val guide = checkNotNull(owner.filamentRefill.value) { "Prepare refill before supplying sensor input" }
        checkNotNull(peer).simulateFilamentPresence(guide.nozzle.index, present)
    }

    fun activeNozzleAtTarget(owner: PrintOwner) = owner.runFixture(settings = true) { job ->
        check(job.state.value.canRefill)
        val values = checkNotNull(owner.filamentRefill.value)
        val active = job.query(ReadOnlyCommands.fdmStatus(values.moduleKey)).extruders.single { it.activeStatus == 1 }
        checkNotNull(peer).simulateNozzleTemperature(active.index, active.targetTemperature)
    }
}
