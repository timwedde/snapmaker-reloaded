package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import java.io.ByteArrayInputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SimulatedJobControllerTest {
    private suspend fun withSession(scenario: JobScenario = JobScenario.NORMAL,
        beforeAction: suspend (JobAction, dev.snapmaker.reloaded.jobs.JobIdentity) -> Unit = { _, _ -> },
        block: suspend TestCoroutineScheduler.(JobSession, SimulatedJobController) -> Unit) {
        val parent = Files.createTempDirectory("simulated-job")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reports = TestCoroutineScheduler()
        val peer = SimulatedJobController(scenario, subscriptionScope = scope + UnconfinedTestDispatcher(reports))
        val session = JobSession.create(scope, { peer }, beforeAction = beforeAction)
        try {
            val artifact = JobArtifact.import(ByteArrayInputStream("G28\r\n;comment\n\nG1 X1".toByteArray()), parent.resolve("artifact"), "test.gcode")
            session.select(artifact)
            session.connect()
            reports.block(session, peer)
        } finally {
            session.close(); scope.coroutineContext.job.cancelAndJoin()
            deleteRecursively(parent)
        }
    }

    private suspend fun JobSession.phase(expected: JobPhase) = withTimeout(4000) { state.first { it.phase == expected } }
    private suspend fun SimulatedJobController.batchReady() = withTimeout(4000) { state.first { !it.awaitingBatch && it.acceptedBatches > 0 } }

    @Test fun `failed durable intent prevents sending start without losing a usable session`() = runBlocking {
        withSession(beforeAction = { _, _ -> throw java.io.IOException("storage unavailable") }) { session, peer ->
            try { session.start(8, dev.snapmaker.reloaded.controller.BedHeatMode.CENTER); fail("Expected persistence failure") } catch (_: java.io.IOException) { }
            assertEquals(JobPhase.READY, session.state.value.phase)
            assertTrue(session.state.value.connected)
            assertFalse(peer.state.value.started)
            assertEquals(0, peer.state.value.acceptedBatches)
            val bed = session.query(ReadOnlyCommands.bedStatus(8))
            assertEquals(listOf(60, 60), bed.zones.map { it.targetTemperature })
        }
    }

    @Test fun `batch delivery does not imply progress and EOF can be replayed`() = runBlocking {
        withSession { session, peer ->
            session.start(); session.phase(JobPhase.WORKING)
            assertEquals(0, peer.state.value.acceptedBatches)
            assertTrue(peer.advance())
            peer.batchReady()
            // Subscription ACK follows the batch. Freeze the report timer until the pre-report assertion.
            session.controllerSession.subscribeJobProgress()
            assertNull(session.state.value.consumedLines)
            assertEquals(3L, session.state.value.servedThroughLine)
            assertEquals(4L, peer.state.value.nextRequestedLine)
            assertFalse(peer.state.value.completed)
            advanceTimeBy(2000)
            runCurrent()
            withTimeout(4000) { session.state.first { it.consumedLines == 4L } }
            assertNull(peer.state.value.error) // A progress ACK would fail as an unrequested response.
            assertTrue(peer.advance())
            session.phase(JobPhase.COMPLETED)
            assertTrue(peer.state.value.completed)
            assertFalse(peer.advance())
            assertTrue(peer.repeatLastBatch())
            withTimeout(4000) { peer.state.first { it.repeatedResponses == 1 } }
            assertEquals(JobPhase.COMPLETED, session.state.value.phase)
            assertEquals(1, peer.state.value.acceptedBatches)
            assertEquals(4L, peer.state.value.consumedLines)
            assertNull(peer.state.value.error)
        }
    }

    @Test fun `replayed batch responses are byte identical without consuming the same lines twice`() = runBlocking {
        withSession(JobScenario.REPEATED_BATCH) { session, peer ->
            session.start(); session.phase(JobPhase.WORKING)
            assertTrue(peer.advance())
            val result = withTimeout(4000) { peer.state.first { it.repeatedResponses == 1 } }
            assertEquals(1, result.acceptedBatches)
            assertEquals(4L, result.nextRequestedLine)
            assertEquals(4L, result.consumedLines)
            assertNull(result.error)
            assertTrue(peer.advance()); session.phase(JobPhase.COMPLETED)
        }
    }
}
