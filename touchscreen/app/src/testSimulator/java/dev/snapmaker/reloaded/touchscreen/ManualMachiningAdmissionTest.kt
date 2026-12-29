package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobSession
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ManualMachiningAdmissionTest {
    private suspend fun withFile(body: String, rotary: Boolean = false, locked: Boolean = false,
        block: suspend (JobSession) -> Unit) = withTimeout(15000) {
        val root = Files.createTempDirectory("manual-machining")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val peer = SimulatedJobController(toolheadId = 2, stockInventory = true, rotary = rotary, laserLocked = locked,
            subscriptionScope = scope.reportScope())
        val job = JobSession.create(scope, { peer })
        try {
            job.select(JobArtifact.import(body.byteInputStream(), root.resolve("file"), "part.nc"))
            job.connect()
            block(job)
        } finally {
            job.close()
            scope.coroutineContext.job.cancelAndJoin()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun headerlessLaserUsesRealPowerFeedbackWithoutSensorSubscription() = runBlocking {
        withFile("G1 X1 ; B is only a comment\n".repeat(500)) { job ->
            val review = job.reviewMachining()
            assertFalse(job.controllerSession.hasVersionedInventory)
            assertTrue(review.requiresManualReview)
            assertEquals(0.0, checkNotNull(review.laserStatus).targetPower, 0.0)
            job.confirmMachining(review)
            job.state.first { it.phase == JobPhase.WORKING }
            job.controllerSession.nextControllerState()
            val telemetry = job.machiningTelemetry()
            assertNull(telemetry.laserSafety)
            assertEquals(2, telemetry.laser?.status)
            job.stop()
        }
        withFile("G1 X1\n", locked = true) { job ->
            assertTrue(runCatching { job.reviewMachining() }.exceptionOrNull()?.message.orEmpty().contains("locked"))
        }
    }

    @Test fun flatJobWithRotaryNeedsBoundsAndCannotHideBMotionOrHeadMismatch() = runBlocking {
        val bounds = listOf("x", "y", "z").joinToString("") { ";min_$it(mm): 0\n;max_$it(mm): 1\n" }
        withFile(bounds + "G1 X1\n", rotary = true) { job ->
            val review = job.reviewMachining()
            assertNotNull(review.rotary)
            assertTrue(review.requiresManualReview)
            assertNull(review.metadata.isRotate)
        }
        for (file in listOf("G1 X1\n", bounds + "G1X1b0\n", bounds + ";tool_head: 40W Laser Module\nG1 X1\n")) {
            withFile(file, rotary = true) { job ->
                assertTrue(runCatching { job.reviewMachining() }.exceptionOrNull() is IllegalStateException)
                assertEquals(JobPhase.READY, job.state.value.phase)
            }
        }
    }
}
