package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class RecoverySimulationTest {
    @Test fun preparationRequiresFreshIdleWithoutPlannerWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val peer = SimulatedJobController(subscriptionScope = SimulationReportClock(scope).scope)
        val job = JobSession.create(scope, { peer })
        try { withTimeout(5000) {
            job.connect()
            peer.simulateControllerState(ControllerMode.PRINTING.code)
            try { job.requireIdleController(); fail("Active controller must not accept a new file") }
            catch (_: IllegalStateException) { }
            peer.simulateControllerState(ControllerMode.IDLE.code, motionQueued = true)
            job.query(ReadOnlyCommands.productInfo()) // Drain reports from before the mode change.
            try { job.requireIdleController(); fail("Queued motion must block preparation") }
            catch (_: IllegalStateException) { }
            peer.simulateControllerState(ControllerMode.IDLE.code)
            job.query(ReadOnlyCommands.productInfo())
            job.requireIdleController()
            assertEquals(JobPhase.EMPTY, job.state.value.phase)
        } } finally { job.close(); scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun recoveryValidatesOriginalIdentityAndResumesAtControllerCheckpoint() = runBlocking {
        val root = Files.createTempDirectory("artisan-recovery")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val artifact = JobArtifact.import(("G1 X1\n".repeat(100)).byteInputStream(), root.resolve("artifact"), "part.gcode")
        val peer = SimulatedJobController(subscriptionScope = reportScope)
        val first = JobSession.create(scope, { peer })
        var second: JobSession? = null
        try {
            first.select(artifact); first.connect(); first.start(); first.phase(JobPhase.WORKING)
            try { first.clearRecovery(); fail("An active print cannot decline recovery") }
            catch (_: IllegalStateException) { }
            assertEquals(0, first.setPercent(PrintAdjustment.FEEDRATE, 7, 0, 175))
            assertEquals(0, first.setPercent(PrintAdjustment.FLOW, 7, 1, 90))
            assertEquals(listOf(175, 100), first.readPercent(PrintAdjustment.FEEDRATE, 7).values)
            assertTrue(peer.advance())
            withTimeout(4000) { peer.state.first { it.acceptedBatches == 1 && !it.awaitingBatch } }
            val checkpoint = peer.powerLoss()
            first.phase(JobPhase.UNKNOWN)
            assertTrue(checkpoint.nextLine in 1 until artifact.identity.physicalLineCount)
            val rebooted = SimulatedJobController(recovery = checkpoint, subscriptionScope = reportScope)
            val resumed = JobSession.create(scope, { rebooted })
            second = resumed
            resumed.connect()
            assertEquals(0, resumed.recoveryInfo().result)
            resumed.selectRecoveryArtifact(JobArtifact.open(artifact.directory))
            assertTrue(resumed.state.value.connected)
            try { resumed.selectRecoveryArtifact(artifact); fail("Recovery selection is initial-only") }
            catch (_: IllegalStateException) { }
            resumed.controllerSession.subscribeJobProgress()
            resumed.recover(); resumed.phase(JobPhase.WORKING)
            withTimeout(4000) { resumed.state.first { it.consumedLines == checkpoint.nextLine } }
            assertTrue(rebooted.state.value.recovered)
            assertEquals(listOf(175, 100), resumed.readPercent(PrintAdjustment.FEEDRATE, 7).values)
            assertEquals(listOf(100, 90), resumed.readPercent(PrintAdjustment.FLOW, 7).values)
            assertEquals(checkpoint.nextLine, rebooted.state.value.nextRequestedLine)
            while (resumed.state.value.phase == JobPhase.WORKING) {
                val before = rebooted.state.value.nextRequestedLine
                assertTrue(rebooted.advance())
                // EOF clears awaitingBatch before publishing completion. Do not send a second pull in that gap.
                val result = withTimeout(4000) { rebooted.state.first { it.completed || it.nextRequestedLine > before } }
                if (result.completed) break
                withTimeout(4000) { resumed.state.first { it.consumedLines == result.nextRequestedLine } }
            }
            resumed.phase(JobPhase.COMPLETED)
            assertEquals(100L, resumed.state.value.consumedLines)
        } finally {
            first.close(); second?.close(); scope.coroutineContext.job.cancelAndJoin()
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test fun wrongFileCannotSendRecoveryAndChangedToolheadIsRejectedByController() = runBlocking {
        val root = Files.createTempDirectory("artisan-recovery")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val artifact = JobArtifact.import("G1 X1\n".byteInputStream(), root.resolve("artifact"), "part.gcode")
        try {
            val identity = StartJob(artifact.identity.originalMd5, "different.gcode", 0)
            val peer = SimulatedJobController(recovery = SimulatedRecoveryRecord(identity, 0), subscriptionScope = reportScope)
            val session = JobSession.create(scope, { peer })
            try {
                session.select(artifact); session.connect()
                try { session.recover(); fail("Mismatched filename must fail preflight") } catch (_: IllegalStateException) { }
                assertFalse(peer.state.value.recovered)
                assertEquals(JobPhase.READY, session.state.value.phase)
            } finally { session.close() }
            val changed = SimulatedJobController(recovery = SimulatedRecoveryRecord(identity.copy(fileName = "part.gcode"), 0, 0), subscriptionScope = reportScope)
            val rejected = JobSession.create(scope, { changed })
            try {
                rejected.select(artifact); rejected.connect(); rejected.recover()
                assertEquals(13, rejected.state.value.resultCode)
                assertEquals(JobPhase.READY, rejected.state.value.phase)
                assertFalse(changed.state.value.recovered)
            } finally { rejected.close() }
        } finally { scope.coroutineContext.job.cancelAndJoin(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun JobSession.phase(phase: JobPhase) = withTimeout(4000) { state.first { it.phase == phase } }
}
