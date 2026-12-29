package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.simulator.SimulatedRecoveryRecord
import dev.snapmaker.reloaded.simulator.SimulatedRecoveryStore
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.jobs.PrintSimulation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** No Android mocks: verifies the service-owned session's process-loss contract. */
class SimulatedPrintOwnerTest {
    private val fixtures = java.util.IdentityHashMap<PrintOwner, PrintSimulation>()
    private fun testOwner(scope: CoroutineScope, journal: JobRunJournal, recovery: SimulatedRecoveryStore,
        directory: java.nio.file.Path, nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
        completionCue: () -> Unit = {}, foreground: (Boolean) -> Unit): PrintOwner {
        val fixture = PrintSimulation(scope.reportScope(), recovery)
        return PrintOwner(scope, journal, RecoveryIntentStore(directory.resolve("intent")), { ControllerLease.owned(scope, fixture::createTransport) },
            directory, nowMillis, foreground, completionCue).also { fixtures[it] = fixture }
    }
    private val PrintOwner.controllerState get() = checkNotNull(fixtures[this]).state
    private fun PrintOwner.step() = checkNotNull(fixtures[this]).step(this)
    private fun PrintOwner.simulatePowerLoss() = checkNotNull(fixtures[this]).powerLoss(this)
    private fun PrintOwner.simulateFilamentRunout() = checkNotNull(fixtures[this]).runout(this)
    private fun PrintOwner.checkSimulatedRunout() = checkNotNull(fixtures[this]).checkRunout(this)
    private fun PrintOwner.simulateFilamentPresence(value: Boolean) = checkNotNull(fixtures[this]).filamentPresence(this, value)
    private fun PrintOwner.simulateActiveNozzleAtTarget() = checkNotNull(fixtures[this]).activeNozzleAtTarget(this)

    private inner class OwnerFixture(prefix: String) {
        val directory = Files.createTempDirectory(prefix)
        val journal = JobRunJournal(directory.resolve("session"))
        val recovery = SimulatedRecoveryStore(directory.resolve("simulation"))
        val intent = RecoveryIntentStore(directory.resolve("intent"))
        val scopes = mutableListOf<CoroutineScope>()
        val scope: CoroutineScope by lazy { newScope() }

        fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        fun import(gcode: String = "G1 X1\n", subdir: String = "artifact", name: String = "part.gcode"): JobArtifact =
            JobArtifact.import(gcode.byteInputStream(), directory.resolve(subdir), name)
        fun owner(scope: CoroutineScope = this.scope, nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
            completionCue: () -> Unit = {}, foreground: (Boolean) -> Unit = {}): PrintOwner =
            testOwner(scope, journal, recovery, directory, nowMillis, completionCue, foreground)
        suspend fun settled(owner: PrintOwner) { withTimeout(5000) { owner.busy.first { !it } } }
        suspend fun close() {
            scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
            Files.walk(directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun withOwnerFixture(prefix: String, block: suspend OwnerFixture.() -> Unit) = runBlocking {
        val fixture = OwnerFixture(prefix)
        try { fixture.block() } finally { fixture.close() }
    }

    @Test fun reviewReadsActualNozzlesAndCancelDoesNotStartWhileMismatchCanContinue() = withOwnerFixture("artisan-start-review") {
        val artifact = import((";Header Start\n;tool_head: singleExtruderToolheadForSM2\n;Header End\n" +
            ";Extruder 0 Nozzle Size: 0.6\n" +
            ";Extruder 1 Nozzle Size: 0.4\n;Extruder 0 Retraction Distance: 2.1\nG1 X1\n"))
        val owner = owner()
        settled(owner); owner.prepare(artifact.directory); settled(owner)
        val before = owner.controllerState.value
        val record = journal.read()
        owner.reviewStart(); settled(owner)
        val review = checkNotNull(owner.startReview.value)
        assertEquals(13, review.head.deviceId)
        assertEquals(0, review.metadata.declaredToolheadId)
        assertTrue(review.toolheadMismatch)
        assertEquals(dev.snapmaker.reloaded.controller.BedHeatMode.GLOBAL, owner.startBedMode.value)
        owner.reviewStart(dev.snapmaker.reloaded.controller.BedHeatMode.CENTER); settled(owner)
        assertEquals(listOf(0.4, 0.4), review.fdm.extruders.map { it.nozzleDiameter })
        assertEquals(listOf(0), review.nozzleMismatches)
        assertTrue(review.longRetraction)
        assertEquals(before, owner.controllerState.value)
        assertEquals(record, journal.read())
        owner.cancelStartReview()
        assertNull(owner.startReview.value)
        assertEquals(dev.snapmaker.reloaded.controller.BedHeatMode.CENTER, owner.startBedMode.value)
        assertEquals(JobPhase.READY, owner.state.value.phase)
        assertEquals(before, owner.controllerState.value)
        owner.reviewStart(); owner.close(); settled(owner)
        assertNull(owner.startReview.value)
        assertEquals(owner.error.value, JobPhase.EMPTY, owner.state.value.phase)
        owner.prepare(artifact.directory); settled(owner)
        owner.reviewStart(); settled(owner)
        assertEquals(listOf(60, 60), owner.startReview.value!!.bed.zones.map { it.targetTemperature })
        assertEquals(dev.snapmaker.reloaded.controller.BedHeatMode.GLOBAL, owner.startBedMode.value)
        owner.reviewStart(dev.snapmaker.reloaded.controller.BedHeatMode.CENTER); settled(owner)
        owner.continueStartReview(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        assertNull(owner.startReview.value)
        assertTrue(owner.controllerState.value.started)
        owner.refreshTuning(); settled(owner)
        assertEquals(0, owner.tuning.value!!.bed.workMode)
        assertEquals(listOf(60, 0), owner.tuning.value!!.bed.zones.map { it.targetTemperature })
    }

    @Test fun printAgainRevalidatesTheArtifactAndReviewsBeforeStartingOnTheRetainedSession() = withOwnerFixture("artisan-repeat") {
        val artifact = import()
        val owner = owner()
        settled(owner); owner.prepare(artifact.directory); settled(owner); owner.start(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        owner.step(); settled(owner)
        withTimeout(4000) { owner.controllerState.first { it.acceptedBatches == 1 && !it.awaitingBatch } }
        owner.step()
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.COMPLETED } }
        settled(owner)
        val connection = owner.controllerSession
        val completed = owner.controllerState.value
        owner.printAgain(); settled(owner)
        assertNull(owner.error.value)
        assertSame(connection, owner.controllerSession)
        assertEquals(completed, owner.controllerState.value)
        assertEquals(JobPhase.READY, owner.state.value.phase)
        assertEquals(artifact.identity, owner.state.value.identity)
        assertEquals(JobPhase.READY, journal.read()!!.phase)
        assertEquals(0L, owner.observedSeconds.value)
        assertNotNull(owner.startReview.value)
        owner.continueStartReview(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        owner.printAgain(); settled(owner)
        assertNotNull(owner.error.value)
        assertEquals(JobPhase.WORKING, owner.state.value.phase)
        owner.stop(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.STOPPED } }
        settled(owner)
        Files.write(artifact.directory.resolve("original.gcode"), "G1 X2\n".toByteArray())
        owner.printAgain(); settled(owner)
        assertNotNull(owner.error.value)
        assertEquals(JobPhase.STOPPED, owner.state.value.phase)
        assertNull(owner.startReview.value)
        assertEquals(JobPhase.STOPPED, journal.read()!!.phase)
    }

    @Test fun adjustmentsRejectUnreadyDisconnectedAndOutOfRangeChanges() = withOwnerFixture("artisan-tuning-owner") {
        val artifact = import("G1 X1\n".repeat(100))
        val owner = owner()
        settled(owner)
        owner.prepare(artifact.directory); settled(owner)
        owner.refreshTuning(); settled(owner)
        assertNull(owner.tuning.value)
        assertNotNull(owner.error.value)
        owner.setNozzleTemperature(0, 215); settled(owner)
        assertNotNull(owner.error.value)
        owner.start(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        owner.refreshTuning(); settled(owner)
        assertEquals(200.0, owner.tuning.value!!.fdm.extruders[0].targetTemperature, 0.0)
        assertEquals(listOf(100, 100), owner.tuning.value!!.feedrate)
        owner.pause(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.PAUSED } }
        owner.refreshTuning(); settled(owner)
        owner.setFlow(1, 85); settled(owner)
        assertNull(owner.error.value)
        assertEquals(listOf(100, 85), owner.tuning.value!!.flow)
        assertEquals(listOf(100, 85), owner.controllerState.value.flowPercent)
        owner.setFlow(0, 201); settled(owner)
        assertNotNull(owner.error.value)
        assertEquals(listOf(100, 85), owner.controllerState.value.flowPercent)
        // Native float readback can lose one milliunit; acceptance is not exact decimal equality.
        owner.setLiveZOffset(0, 251); settled(owner)
        assertNull(owner.error.value)
        assertEquals(0.250, owner.tuning.value!!.liveZ.single { it.extruder == 0 }.millimeters, 0.0)
        val before = owner.tuning.value
        owner.setEnclosureLight(false); settled(owner)
        assertNotNull(owner.error.value)
        owner.setLiveZOffset(0, 501); settled(owner)
        assertNotNull(owner.error.value)
        owner.setLiveZOffset(2, 0); settled(owner)
        assertNotNull(owner.error.value)
        owner.setNozzleTemperature(0, 301); settled(owner)
        assertNotNull(owner.error.value)
        owner.setNozzleTemperature(2, 215); settled(owner)
        assertNotNull(owner.error.value)
        owner.setBedTemperature(111); settled(owner)
        assertNotNull(owner.error.value)
        owner.setPartCooling(101); settled(owner)
        assertNotNull(owner.error.value)
        owner.refreshTuning(); settled(owner)
        assertEquals(before, owner.tuning.value)
        owner.simulatePowerLoss(); settled(owner)
        withTimeout(4000) {
            owner.state.first { !it.connected }
            owner.tuning.first { it == null }
        }
        owner.setWorkSpeed(160); settled(owner)
        assertNotNull(owner.error.value)
        assertEquals(listOf(100, 100), owner.controllerState.value.feedratePercent)
        owner.setBedTemperature(70); settled(owner)
        assertNotNull(owner.error.value)
        owner.setPartCooling(75); settled(owner)
        assertNotNull(owner.error.value)
    }

    @Test fun pausedFilamentLoadRejectsColdNozzleThenCompletesWithoutResuming() = withOwnerFixture("artisan-filament-owner") {
        val artifact = import("G1 X1\n".repeat(100))
        val owner = owner()
        settled(owner); owner.prepare(artifact.directory); settled(owner); owner.start(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        owner.loadFilament(); settled(owner)
        assertNotNull(owner.error.value)
        assertTrue(owner.filamentRefill.value?.step != FilamentRefillStep.COMPLETE)
        owner.pause(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.PAUSED } }
        owner.refreshTuning(); settled(owner)
        owner.setNozzleTemperature(0, 250); settled(owner)
        owner.prepareFilamentRefill(); settled(owner)
        assertNull(owner.error.value)
        assertEquals(listOf(250.0, 210.0), owner.tuning.value!!.fdm.extruders.map { it.targetTemperature })
        assertEquals(24.5, owner.tuning.value!!.fdm.extruders[1].currentTemperature, 0.0)
        owner.loadFilament(); settled(owner)
        assertNotNull(owner.error.value)
        assertTrue(owner.filamentRefill.value?.step != FilamentRefillStep.COMPLETE)
        assertTrue(owner.state.value.connected)
        assertEquals(JobPhase.PAUSED, owner.state.value.phase)
        owner.simulateActiveNozzleAtTarget(); settled(owner)
        withTimeout(4000) { owner.tuning.first { it?.fdm?.extruders?.single { nozzle -> nozzle.index == 0 }?.currentTemperature == 250.0 } }
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.REMOVE } }
        owner.loadFilament(); settled(owner)
        assertNotNull(owner.error.value)
        owner.simulateFilamentPresence(false); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.INSERT } }
        assertEquals(JobPhase.PAUSED, owner.state.value.phase)
        owner.simulateFilamentPresence(true); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.COMPLETE } }
        settled(owner)
        assertNull(owner.error.value)
        assertEquals(FilamentRefillStep.COMPLETE, owner.filamentRefill.value!!.step)
        assertEquals(1, owner.controllerState.value.extrusionReports)
        owner.refreshTuning(); settled(owner)
        assertEquals(1, owner.controllerState.value.extrusionReports)
        owner.loadFilament(); settled(owner) // Completion offers another explicit load.
        assertNull(owner.error.value)
        assertEquals(FilamentRefillStep.COMPLETE, owner.filamentRefill.value!!.step)
        assertEquals(2, owner.controllerState.value.extrusionReports)
        assertEquals(JobPhase.PAUSED, owner.state.value.phase)
        owner.simulateFilamentPresence(false); settled(owner)
        assertEquals(FilamentRefillStep.COMPLETE, owner.filamentRefill.value!!.step)
        owner.prepareFilamentRefill(); settled(owner) // An absent sensor starts directly at insertion.
        assertEquals(FilamentRefillStep.INSERT, owner.filamentRefill.value!!.step)
        owner.simulateFilamentPresence(true); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.COMPLETE } }
        settled(owner); owner.resume(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        withTimeout(4000) { owner.filamentRefill.first { it == null } }
        owner.pause(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.PAUSED } }
        owner.refreshTuning(); settled(owner); owner.prepareFilamentRefill(); settled(owner)
        assertNotNull(owner.filamentRefill.value)
        owner.simulatePowerLoss(); settled(owner)
        withTimeout(4000) { owner.state.first { !it.connected } }
        withTimeout(4000) { owner.filamentRefill.first { it == null } }
    }

    @Test fun rejectedStartAllowsOnlyRefillUntilExplicitRetry() = withOwnerFixture("artisan-start-runout") {
        val artifact = import()
        val owner = owner()
        settled(owner)
        fixtures.getValue(owner).scenario(owner, dev.snapmaker.reloaded.simulator.JobScenario.START_RUNOUT)
        owner.prepare(artifact.directory); settled(owner)
        owner.prepareFilamentRefill(); settled(owner)
        assertNotNull(owner.error.value)
        owner.reviewStart(); settled(owner)
        owner.continueStartReview(); settled(owner)
        withTimeout(4000) { owner.state.first { it.startRunout } }
        owner.refreshTuning(); settled(owner)
        assertNull(owner.tuning.value)
        assertNotNull(owner.error.value)
        owner.prepareFilamentRefill(); settled(owner)
        assertNull(owner.error.value)
        owner.simulateActiveNozzleAtTarget(); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.INSERT } }
        owner.simulateFilamentPresence(true); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.COMPLETE } }
        settled(owner)
        assertEquals(JobPhase.READY, owner.state.value.phase)
        assertFalse(owner.controllerState.value.started)
        assertEquals(1, owner.controllerState.value.extrusionReports)
        owner.reviewStart(); settled(owner)
        owner.continueStartReview(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        assertEquals(0, owner.state.value.resultCode)
    }

    @Test fun runoutRefillClearsTheFaultAndAllowsAnExplicitResumeRetry() = withOwnerFixture("artisan-runout-owner") {
        val artifact = import("G1 X1\n".repeat(100))
        val owner = owner()
        settled(owner); owner.prepare(artifact.directory); settled(owner); owner.start(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        owner.simulateFilamentRunout(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.PAUSED } }
        owner.resume(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.PAUSED && it.resultCode == 222 } }
        assertTrue(owner.state.value.connected)
        owner.refreshTuning(); settled(owner); owner.prepareFilamentRefill(); settled(owner)
        owner.simulateActiveNozzleAtTarget(); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.INSERT } }
        owner.simulateFilamentPresence(true); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.COMPLETE } }
        settled(owner)
        assertEquals(FilamentRefillStep.COMPLETE, owner.filamentRefill.value?.step)
        owner.checkSimulatedRunout(); settled(owner)
        withTimeout(4000) { owner.controllerState.first { !it.runoutLatched } }
        owner.resume(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        assertEquals(0, owner.state.value.resultCode)
    }

    @Test fun stopClearsActiveRefillWithoutDisconnecting() = withOwnerFixture("artisan-stop-adjustment") {
        val artifact = import("G1 X1\n".repeat(100))
        val owner = owner()
        settled(owner); owner.prepare(artifact.directory); settled(owner); owner.start(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        owner.pause(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.PAUSED } }
        owner.refreshTuning(); settled(owner); owner.prepareFilamentRefill(); settled(owner)
        assertNotNull(owner.filamentRefill.value)
        owner.stop()
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.STOPPED && it.connected } }
        settled(owner)
        assertNull(owner.error.value)
        assertNull(owner.filamentRefill.value)
    }

    @Test fun stopCannotOvertakeDurablePauseOrPowerLoss() {
        ControlledOwner().use { fixture ->
            val owner = fixture.owner
            owner.pause()
            assertTrue(owner.busy.value)
            assertFalse(owner.stopAvailable.value)
            owner.stop()
            fixture.dispatcher.until { !owner.busy.value && owner.state.value.phase == JobPhase.PAUSED }
            assertEquals(JobAction.PAUSE, fixture.journal.read()!!.action)
            assertNull(owner.error.value)

            owner.simulatePowerLoss()
            assertFalse(owner.stopAvailable.value)
            owner.stop()
            fixture.dispatcher.until { !owner.busy.value && !owner.state.value.connected }
            assertEquals(JobPhase.UNKNOWN, owner.state.value.phase)
            assertNotNull(fixture.recovery.read())
            assertFalse(owner.recoveryAvailable.value)
            assertNull(owner.error.value)

            owner.close()
            fixture.dispatcher.until { !owner.busy.value }
            assertNotNull(fixture.recovery.read())
            assertNotNull(fixture.journal.read())
        }
    }

    @Test fun closeJoinsPendingSettingsAndStopAndPreservesTheirUncertainRecord() {
        ControlledOwner().use { fixture ->
            val owner = fixture.owner
            val settings = fixture.action { owner.refreshTuning() }
            fixture.dispatcher.run(settings) // Enter readback and suspend on its response.
            assertTrue(settings.isActive)
            assertTrue(owner.stopAvailable.value)
            val stop = fixture.action { owner.stop() }
            fixture.dispatcher.run(stop)
            assertFalse(settings.isCancelled) // Stop must retain the settings transport.
            assertFalse(owner.stopAvailable.value)
            val close = fixture.action { owner.close() }
            fixture.dispatcher.run(close)
            assertTrue(settings.isCancelled)
            assertTrue(stop.isCancelled)
            fixture.dispatcher.until { close.isCompleted }
            assertTrue(settings.isCompleted)
            assertTrue(stop.isCompleted)
            assertFalse(owner.busy.value)
            assertNull(fixture.recovery.read())
            assertNotNull(fixture.journal.read())
            assertFalse(owner.hasRecord.value)
        }
    }

    @Test fun closeBeforeInitializationCannotDiscardAnUnknownRecord() {
        val directory = Files.createTempDirectory("artisan-close-initialization")
        val dispatcher = OwnerDispatcher()
        val root = SupervisorJob()
        val scope = CoroutineScope(root + dispatcher)
        try {
            val artifact = JobArtifact.import("G1 X1\n".byteInputStream(), directory.resolve("artifact"), "part.gcode")
            val journal = JobRunJournal(directory.resolve("session"))
            val record = JobRunRecord("artifact", artifact.identity, JobPhase.UNKNOWN, JobAction.START)
            journal.write(record)
            val owner = testOwner(scope, journal, SimulatedRecoveryStore(directory.resolve("simulation")), directory) { }
            val initial = root.children.toSet()
            owner.close()
            val closing = root.children.single { it !in initial }
            dispatcher.run(closing) // Cancel initialization before it has read the saved record.
            dispatcher.until { closing.isCompleted }
            assertEquals(record, journal.read())
        } finally {
            dispatcher.cancelAndDrain(root)
            Files.walk(directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    /** Queue owner continuations explicitly; IO still uses the real journal/store fixtures. */
    private class OwnerDispatcher : CoroutineDispatcher() {
        private data class Task(val context: CoroutineContext, val block: Runnable)
        private val tasks = LinkedBlockingQueue<Task>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.add(Task(context, block))
        }
        fun run(job: Job) {
            val task = tasks.first { it.context[Job] === job }
            check(tasks.remove(task))
            task.block.run()
        }
        fun cancelAndDrain(root: Job) {
            // The final child may finish on the I/O dispatcher without posting another owner task.
            root.invokeOnCompletion { dispatch(root) {} }
            root.cancel()
            until { root.isCompleted }
        }
        fun until(done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            while (!done()) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Owner did not settle" }
                val task = checkNotNull(tasks.poll(remaining, TimeUnit.NANOSECONDS)) { "Owner did not resume" }
                task.block.run()
            }
        }
    }

    private inner class ControlledOwner : AutoCloseable {
        val directory = Files.createTempDirectory("artisan-owner-ordering")
        val dispatcher = OwnerDispatcher()
        private val root = SupervisorJob()
        private val scope = CoroutineScope(root + dispatcher)
        val journal = JobRunJournal(directory.resolve("session"))
        val recovery = SimulatedRecoveryStore(directory.resolve("simulation"))
        val owner = testOwner(scope, journal, recovery, directory) { }
        init {
            val artifact = JobArtifact.import("G1 X1\n".repeat(100).byteInputStream(), directory.resolve("artifact"), "part.gcode")
            dispatcher.until { !owner.busy.value }
            owner.prepare(artifact.directory)
            dispatcher.until { !owner.busy.value && owner.state.value.connected }
            owner.start()
            dispatcher.until { !owner.busy.value && owner.state.value.phase == JobPhase.WORKING }
        }
        fun action(block: () -> Unit): Job {
            val previous = root.children.toSet()
            block()
            return root.children.single { it !in previous }
        }
        override fun close() {
            dispatcher.cancelAndDrain(root)
            Files.walk(directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test fun closingBeforeRetainedDispatchCompletesItsWaiterWithoutSending() = runBlocking {
        ControlledOwner().use { fixture ->
            val owner = fixture.owner
            owner.pause()
            fixture.dispatcher.until { !owner.busy.value && owner.state.value.phase == JobPhase.PAUSED }
            var dispatched = false
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { owner.resumeAndAwait { dispatched = true } }
            }
            val closing = fixture.action { owner.close() }
            fixture.dispatcher.run(closing)
            fixture.dispatcher.until { !owner.busy.value }
            assertTrue(withTimeout(4000) { waiter.await() }.isFailure)
            assertFalse(dispatched)
            assertFalse(owner.state.value.connected)
        }
    }

    @Test fun recoveryRequiresFreshNativeQueryAndRetainsIntentAcrossProcessLoss() = withOwnerFixture("artisan-native-recovery") {
        val artifact = import("G1 X1\n".repeat(100))
        val firstScope = newScope()
        val first = owner(firstScope)
        settled(first)
        first.prepare(artifact.directory); settled(first)
        first.start()
        withTimeout(4000) { first.state.first { it.phase == JobPhase.WORKING }; first.busy.first { !it } }
        first.step()
        withTimeout(4000) { first.controllerState.first { it.acceptedBatches == 1 && !it.awaitingBatch }; first.busy.first { !it } }
        first.simulatePowerLoss()
        withTimeout(4000) { first.state.first { !it.connected }; first.busy.first { !it } }
        firstScope.coroutineContext[Job]!!.cancelAndJoin()
        val savedLine = recovery.read()!!.nextLine
        val secondScope = newScope()
        val second = owner(secondScope)
        settled(second)
        assertFalse(second.recoveryAvailable.value)
        assertFalse(second.declineAvailable.value)
        assertFalse(second.state.value.connected)
        second.close(); settled(second)
        val previousRecord = journal.read()
        val other = import("G1 X2\n", "other", "other.gcode")
        second.prepare(other.directory); settled(second)
        assertNotNull(second.error.value)
        assertFalse(second.state.value.connected)
        assertEquals(previousRecord, journal.read())
        second.inspectRecovery(); settled(second)
        assertNull(second.error.value)
        assertTrue(second.recoveryAvailable.value)
        assertTrue(second.declineAvailable.value)
        second.recover()
        withTimeout(4000) { second.state.first { it.phase == JobPhase.WORKING }; second.busy.first { !it } }
        assertEquals(savedLine, second.controllerState.value.nextRequestedLine)
        assertEquals(RecoveryAction.RECOVER, intent.read()!!.action)
        secondScope.coroutineContext[Job]!!.cancelAndJoin()
        val third = owner(newScope()) { active -> assertFalse(active) }
        settled(third)
        assertFalse(third.recoveryAvailable.value)
        assertFalse(third.declineAvailable.value)
        assertNotNull(third.error.value)
        third.close(); settled(third)
        assertNull(recovery.read()) // Successful native recovery prepared synthetic flash.
        assertNotNull(intent.read())
    }

    @Test fun refusedRecoveryRetainsTheCheckpointThroughRefillUntilExplicitRetry() = withOwnerFixture("artisan-refill-recovery") {
        val artifact = import()
        val owner = owner()
        settled(owner)
        fixtures.getValue(owner).scenario(owner, dev.snapmaker.reloaded.simulator.JobScenario.START_RUNOUT)
        val saved = recovery.save(SimulatedRecoveryRecord(StartJob(artifact.identity.originalMd5, artifact.identity.fileName, 0), 0))
        journal.write(JobRunRecord("artifact", artifact.identity, JobPhase.WORKING, null))
        owner.inspectRecovery(); settled(owner)
        owner.recover(); settled(owner)
        withTimeout(4000) { owner.state.first { it.recoveryRefused && it.canRefill } }
        assertTrue(owner.recoveryAvailable.value)
        assertTrue(owner.declineAvailable.value)
        assertNull(intent.read())
        owner.prepareFilamentRefill(); settled(owner)
        owner.simulateActiveNozzleAtTarget(); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.INSERT } }
        owner.simulateFilamentPresence(true); settled(owner)
        withTimeout(4000) { owner.filamentRefill.first { it?.step == FilamentRefillStep.COMPLETE } }
        settled(owner)
        assertEquals(saved, recovery.read())
        assertEquals(JobPhase.READY, owner.state.value.phase)
        owner.recover(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        assertFalse(owner.recoveryAvailable.value)
        assertEquals(RecoveryAction.RECOVER, intent.read()?.action)
        assertNull(recovery.read())
    }

    @Test fun completedRecoveryCanRepeatOnlyAfterTheTerminalJournalSettles() = withOwnerFixture("artisan-repeat-recovered") {
        val artifact = import()
        recovery.save(SimulatedRecoveryRecord(StartJob(artifact.identity.originalMd5, artifact.identity.fileName, 0), 1))
        journal.write(JobRunRecord("artifact", artifact.identity, JobPhase.WORKING, null))
        val owner = owner()
        settled(owner); owner.inspectRecovery(); settled(owner)
        assertTrue(owner.recoveryMode.value)
        owner.printAgain(); settled(owner)
        assertNotNull(owner.error.value)
        assertTrue(owner.recoveryAvailable.value)
        owner.recover(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        assertTrue(owner.recoveryMode.value)
        assertNotNull(intent.read())
        owner.step()
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.COMPLETED } }
        settled(owner)
        assertFalse(owner.recoveryMode.value)
        assertNull(intent.read())
        assertEquals(JobPhase.COMPLETED, journal.read()!!.phase)
        owner.printAgain(); settled(owner)
        assertNull(owner.error.value)
        assertEquals(JobPhase.READY, owner.state.value.phase)
        assertNotNull(owner.startReview.value)
        assertEquals(artifact.identity, owner.state.value.identity)
    }

    @Test fun missingArtifactCanDeclineOnRetainedNativeConnectionAndAcknowledgementRetainsIntent() = withOwnerFixture("artisan-decline-native") {
        val artifact = import()
        val saved = recovery.save(SimulatedRecoveryRecord(StartJob(artifact.identity.originalMd5, artifact.identity.fileName, 0), 0))
        journal.write(JobRunRecord("artifact", artifact.identity, JobPhase.WORKING, null))
        Files.walk(artifact.directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        val owner = owner()
        settled(owner)
        owner.inspectRecovery(); settled(owner)
        assertTrue(owner.state.value.connected)
        assertFalse(owner.recoveryAvailable.value)
        assertTrue(owner.declineAvailable.value)
        assertEquals(saved, recovery.read())
        owner.declineRecovery(); settled(owner)
        assertNull(owner.error.value)
        assertFalse(owner.hasRecord.value)
        assertNull(journal.read())
        assertNull(recovery.read())
        assertEquals(RecoveryAction.DECLINE, intent.read()!!.action)
        val next = import("G1 X2\n", "next", "next.gcode")
        owner.prepare(next.directory); settled(owner)
        assertNull(owner.error.value)
        assertNotNull(intent.read())
        owner.start()
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING }; owner.busy.first { !it } }
        owner.simulatePowerLoss()
        withTimeout(4000) { owner.state.first { !it.connected }; owner.busy.first { !it } }
        // The same collector clears the old intent before publishing this disconnect.
        assertNull(intent.read())
        owner.inspectRecovery(); settled(owner)
        assertNull(owner.error.value)
        assertTrue(owner.recoveryAvailable.value)
        owner.recover()
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING }; owner.busy.first { !it } }
        assertEquals(RecoveryAction.RECOVER, intent.read()!!.action)
    }

    @Test fun failedDeclineCleanupClosesTransportAndKeepsIntent() = withOwnerFixture("artisan-decline-cleanup") {
        val foreground = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        recovery.save(SimulatedRecoveryRecord(StartJob("0".repeat(32), "missing.gcode", 0), 0))
        val owner = owner(foreground = foreground::add)
        settled(owner)
        owner.inspectRecovery(); settled(owner)
        assertTrue(owner.declineAvailable.value)
        val blocked = directory.resolve("session/job-run.bin")
        Files.createDirectories(blocked)
        Files.write(blocked.resolve("child"), byteArrayOf(1))
        owner.declineRecovery(); settled(owner)
        assertFalse(owner.state.value.connected)
        assertFalse(owner.declineAvailable.value)
        assertNotNull(owner.error.value)
        assertEquals(1, foreground.count { it })
        assertFalse(foreground.last())
        assertEquals(RecoveryAction.DECLINE, intent.read()!!.action)
    }

    @Test fun completedObservedTimeIsFrozenAndRestoredWithItsArtifact() = withOwnerFixture("artisan-completed-time") {
        val now = java.util.concurrent.atomic.AtomicLong(0)
        val cues = java.util.concurrent.atomic.AtomicInteger(0)
        val cueDelivered = CompletableDeferred<Unit>()
        val artifact = import()
        val firstScope = newScope()
        val owner = owner(firstScope, nowMillis = now::get, completionCue = { cues.incrementAndGet(); cueDelivered.complete(Unit) })
        settled(owner); owner.prepare(artifact.directory); settled(owner); owner.start(); settled(owner)
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.WORKING } }
        now.set(7000)
        withTimeout(4000) { owner.observedSeconds.first { it == 7L } } // The display publisher advances without telemetry.
        owner.step(); settled(owner)
        withTimeout(4000) { owner.controllerState.first { it.acceptedBatches == 1 && !it.awaitingBatch } }
        owner.step()
        withTimeout(4000) { owner.state.first { it.phase == JobPhase.COMPLETED && it.connected } }
        settled(owner)
        withTimeout(4000) { cueDelivered.await() }
        assertEquals(7000L, journal.read()!!.observedMillis)
        assertEquals(1, cues.get())
        firstScope.coroutineContext[Job]!!.cancelAndJoin()
        now.set(100000)
        val restored = owner(newScope(), nowMillis = now::get,
            completionCue = { cues.incrementAndGet() }) { fail("No automatic restart") }
        settled(restored)
        assertEquals(JobPhase.COMPLETED, restored.state.value.phase)
        assertEquals(artifact.identity, restored.state.value.identity)
        assertEquals(7L, restored.observedSeconds.value)
        restored.printAgain(); settled(restored)
        assertNotNull(restored.error.value)
        assertEquals(JobPhase.COMPLETED, restored.state.value.phase)
        assertNull(restored.startReview.value)
        assertEquals("Restored completion must stay silent", 1, cues.get())
    }

    @Test fun destroyedOwnerLeavesUnknownRecordAndNewOwnerDoesNotOpenOrReplay() = withOwnerFixture("artisan-owner") {
        val artifact = import(name = "test.gcode")
        val firstScope = newScope()
        val first = owner(firstScope)
        settled(first)
        first.prepare(artifact.directory)
        withTimeout(4000) { first.state.first { it.connected }; first.busy.first { !it } }
        first.start()
        withTimeout(4000) { first.state.first { it.phase == JobPhase.WORKING }; first.busy.first { !it } }
        firstScope.coroutineContext[Job]!!.cancelAndJoin()
        val recorded = journal.read()!!
        assertEquals(JobPhase.UNKNOWN, recorded.restoredState().phase)
        val restored = owner(newScope()) { fail("Restoration must not start a foreground job") }
        settled(restored)
        assertEquals(JobPhase.UNKNOWN, restored.state.value.phase)
        assertNull(restored.observedSeconds.value)
        assertFalse(restored.state.value.connected)
        assertEquals(0, restored.controllerState.value.acceptedBatches)
        assertTrue(restored.hasRecord.value)
    }
}
