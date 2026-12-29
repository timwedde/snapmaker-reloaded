package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.touchscreen.jobs.SetupOperation
import dev.snapmaker.reloaded.touchscreen.jobs.FocusMethod
import dev.snapmaker.reloaded.controller.LaserCommands
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class MachiningJobTest {
    private suspend fun fixture(head: Int, rotary: Boolean = false, declaredRotary: Boolean = rotary,
        laser: Boolean = head == 20, guard: (MachiningReview) -> Unit = {},
        cncHead: String = "levelTwoCNCToolheadForSM2", limits: String = "", stockInventory: Boolean = false,
        block: suspend (PrintOwner, SimulatedJobController, JobArtifact) -> Unit) =
        withTimeout(25000) {
            val root = Files.createTempDirectory("machining")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reports = scope.reportScope()
            val peer = SimulatedJobController(toolheadId = head, stockInventory = stockInventory, rotary = rotary, subscriptionScope = reports)
            val owner = PrintOwner(reports, JobRunJournal(root.resolve("journal")), RecoveryIntentStore(root.resolve("intent")),
                { ControllerLease.owned(scope, { peer }) }, root, foreground = {}, guardMachining = guard)
            try {
                val header = if (laser) ";header_type: laser\n;tool_head: 40W Laser Module"
                    else ";header_type: cnc\n;tool_head: $cncHead"
                val body = ";Header Start\n$header\n;is_rotate: $declaredRotary\n;diameter: 40\n${limits};Header End\n" + "G1 Y1\n".repeat(500)
                val file = JobArtifact.import(body.byteInputStream(), root.resolve("file"), if (laser) "part.nc" else "part.cnc")
                owner.settle()
                owner.prepare(file.directory, expected = file.identity)
                owner.settle()
                assertNull(owner.error.value)
                owner.state.first { it.phase == JobPhase.READY }
                block(owner, peer, file)
            } finally {
                peer.close()
                scope.coroutineContext[Job]!!.cancelAndJoin()
                root.toFile().deleteRecursively()
            }
        }

    private suspend fun PrintOwner.settle() { busy.first { !it } }

    private suspend fun PrintOwner.review(): MachiningReview {
        reviewMachining()
        settle()
        return checkNotNull(machiningReview.value) { error.value.orEmpty() }
    }

    @Test fun inlineSetupRefreshesWorkCoordinatesAndBoundaryReturnsToZeroWithoutStarting() = runBlocking {
        for (rotary in listOf(false, true)) {
            val axis = if (rotary) "b" else "x"
            val limits = ";min_${axis}(mm): -5\n;max_${axis}(mm): 5\n;min_y(mm): -1\n;max_y(mm): 2\n"
            fixture(if (rotary) 20 else 15, rotary, limits = limits, stockInventory = !rotary) { owner, peer, _ ->
                var review = owner.review()
                // The first corner is outside travel until the work origin shifts.
                val before = review.coordinates
                owner.positionMachining(review, SetupOperation.Boundary)
                owner.settle()
                assertNotNull(owner.error.value)
                review = owner.review()
                assertEquals(before, review.coordinates)
                suspend fun perform(operation: SetupOperation) {
                    owner.positionMachining(review, operation)
                    owner.settle()
                    assertNull(owner.error.value)
                    review = checkNotNull(owner.machiningReview.value)
                }
                if (rotary) {
                    val wire = checkNotNull(owner.controllerSession)
                    assertEquals(0, wire.immediateCommand(LaserCommands.rotaryCenterHeight(review.head.key, FixedPoint(50000))))
                    review = owner.review()
                    perform(SetupOperation.Focus(FocusMethod.DIAMETER, "40", FixedPoint(70000)))
                    assertEquals(0.0, review.coordinates.coordinates.single { it.axis == 2 }.value, 0.0)
                    assertEquals(-70.0, review.coordinates.originOffsets.single { it.axis == 2 }.value, 0.0)
                }
                perform(SetupOperation.Zero(if (rotary) "YB" else "XY"))
                perform(SetupOperation.Jog(MotionAxis.Y, FixedPoint(1000)))
                assertEquals(1.0, review.coordinates.coordinates.single { it.axis == 1 }.value, 0.0)
                val offsets = review.coordinates.originOffsets
                perform(SetupOperation.Boundary)
                assertEquals(0.0, review.coordinates.coordinates.single { it.axis == 1 }.value, 0.0)
                assertEquals(offsets, review.coordinates.originOffsets)
                assertFalse(peer.state.value.started)
            }
        }
    }

    @Test fun liveCncRequiresRunningSpindleAndRepeatOnlyPreparesFreshReview() = runBlocking {
        fixture(15) { owner, peer, _ ->
            val first = owner.review()
            owner.confirmMachining(first)
            owner.state.first { it.phase == JobPhase.WORKING }
            owner.settle()
            val samples = owner.machiningTelemetry.filterNotNull()
            val stopped = samples.first()
            assertNull(stopped.targetRange)
            assertEquals(100, stopped.workSpeed)
            owner.setMachiningTarget(9500)
            owner.settle()
            assertNotNull(owner.error.value)
            assertEquals(0, samples.first().cnc!!.runState)

            peer.simulateJobSpindle(12000)
            assertEquals(8000..18000, samples.first { it.cnc?.currentRpm == 12000L }.targetRange)
            owner.setMachiningTarget(15700)
            owner.settle()
            assertNull(owner.error.value)
            assertEquals(15700L, samples.first().cnc!!.targetRpm)
            owner.setMachiningSpeed(120)
            owner.settle()
            assertNull(owner.error.value)
            assertEquals(listOf(120), peer.state.value.feedratePercent)

            owner.pause()
            owner.state.first { it.phase == JobPhase.PAUSED }
            owner.settle()
            val paused = samples.first { it.phase == JobPhase.PAUSED }
            assertEquals(0, paused.cnc!!.runState)
            assertNull(paused.targetRange)
            assertTrue(owner.refreshAccessories())
            owner.accessories.first { it.enclosure != null }
            owner.setEnclosureLight(false)
            owner.settle()
            assertNull(owner.error.value)
            assertEquals(0, owner.accessories.value.enclosure!!.lightLevel)
            owner.stop()
            owner.state.first { it.phase == JobPhase.STOPPED }
            owner.settle()
            assertNull(owner.machiningTelemetry.value)
            owner.printAgain()
            owner.settle()
            assertNull(owner.error.value)
            assertNotSame(first, owner.machiningReview.value)
            assertEquals(JobPhase.READY, owner.machiningReview.value?.phase)
            assertFalse(peer.state.value.started)
        }
    }

    @Test fun laserReportsPowerWithoutOutputWritesAndRechecksSafetyForSpeed() = runBlocking {
        fixture(20) { owner, peer, _ ->
            owner.confirmMachining(owner.review())
            val samples = owner.machiningTelemetry.filterNotNull()
            val live = samples.first()
            assertNull(live.targetRange)
            assertEquals(0.0, live.laser!!.currentPower, 0.0)
            owner.setMachiningSpeed(90)
            owner.settle()
            assertNull(owner.error.value)
            assertEquals(90, samples.first().workSpeed)
            owner.setMachiningTarget(50)
            owner.settle()
            assertNotNull(owner.error.value)
            peer.simulateLaserSafety(1)
            val unsafe = samples.first { it.laserSafety?.state == 1 }
            assertEquals(0.0, unsafe.laser!!.targetPower, 0.0)
            owner.setMachiningSpeed(110)
            owner.settle()
            assertNotNull(owner.error.value)
            assertEquals(listOf(90), peer.state.value.feedratePercent)
            owner.stop()
            owner.state.first { it.phase == JobPhase.STOPPED }
            owner.settle()
        }
    }

    @Test fun standardSpindleUsesPercentAndARevokedLeaseCannotWrite() = runBlocking {
        val admitted = AtomicBoolean(true)
        fixture(1, cncHead = "standardCNCToolheadForSM2", guard = { check(admitted.get()) }) { owner, peer, _ ->
            owner.confirmMachining(owner.review())
            owner.state.first { it.phase == JobPhase.WORKING }
            peer.simulateJobSpindle(60)
            val samples = owner.machiningTelemetry.filterNotNull()
            val current = samples.first { it.cnc?.currentPower == 60 }
            assertEquals(1..100, current.targetRange)
            owner.setMachiningTarget(75)
            owner.settle()
            assertNull(owner.error.value)
            assertEquals(75, samples.first().cnc!!.targetPower)
            admitted.set(false)
            owner.setMachiningTarget(80)
            owner.settle()
            assertNotNull(owner.error.value)
            admitted.set(true)
            assertEquals(75, samples.first().cnc!!.targetPower)
            owner.stop()
            owner.state.first { it.phase == JobPhase.STOPPED }
            owner.settle()
        }
    }

    @Test fun rotaryCncServesBatchesAndRequiresAnotherLocalReviewAfterPause() = runBlocking {
        fixture(15, rotary = true) { owner, peer, file ->
            val start = owner.review()
            assertNotNull(start.rotary)
            assertFalse(peer.state.value.started)
            assertTrue(runCatching { owner.startFileAndAwait(file) {} }.isFailure)
            assertTrue(runCatching { owner.startAndAwait {} }.isFailure)
            owner.settle()
            assertFalse(peer.state.value.started)
            owner.confirmMachining(start)
            owner.state.first { it.phase == JobPhase.WORKING }
            owner.settle()
            assertTrue(peer.advance())
            peer.state.first { it.nextRequestedLine > 0 && !it.awaitingBatch }
            owner.pause()
            owner.state.first { it.phase == JobPhase.PAUSED }
            owner.settle()
            assertFalse(owner.state.value.canRefill)
            owner.refreshTuning()
            owner.settle()
            assertNull(owner.tuning.value)
            assertTrue(runCatching { owner.resumeAndAwait {} }.isFailure)
            owner.settle()
            assertTrue(runCatching { owner.prepareRemoteForward(SacpFrame(1, 0, 0, 33, 0xac, 5, byteArrayOf())) }.isFailure)
            owner.settle()
            owner.confirmMachining(start)
            owner.settle()
            assertTrue(peer.state.value.paused)
            val resume = owner.review()
            assertTrue(peer.state.value.paused)
            owner.confirmMachining(resume)
            owner.state.first { it.phase == JobPhase.WORKING }
            owner.settle()
            owner.stop()
            owner.state.first { it.phase == JobPhase.STOPPED }
            assertFalse(peer.state.value.started)
        }
    }

    @Test fun laserRechecksSafetyAfterReviewAndWillNotReplayRejectedConfirmation() = runBlocking {
        fixture(20) { owner, peer, _ ->
            val start = owner.review()
            peer.simulateLaserSafety(1)
            owner.confirmMachining(start)
            owner.settle()
            assertNotNull(owner.error.value)
            assertFalse(peer.state.value.started)
            peer.simulateLaserSafety(0)
            owner.confirmMachining(start)
            owner.settle()
            assertFalse(peer.state.value.started)
            owner.confirmMachining(owner.review())
            owner.state.first { it.phase == JobPhase.WORKING }
            peer.notifyIssue(0)
            owner.state.first { it.phase == JobPhase.COMPLETED }
            owner.settle()
        }
    }

    @Test fun serviceCanRevokeAdmissionWhileFinalMachineChecksAreRunning() = runBlocking {
        val admitted = AtomicBoolean(true)
        val confirming = AtomicBoolean(false)
        fixture(15, guard = {
            check(admitted.get())
            // Revoke on the first successful check. The final dispatch guard must check again.
            if (confirming.get()) admitted.set(false)
        }) { owner, peer, _ ->
            val start = owner.review()
            confirming.set(true)
            owner.confirmMachining(start)
            owner.settle()
            assertFalse(peer.state.value.started)
            assertNotNull(owner.error.value)
            assertEquals(JobPhase.READY, owner.state.first { it.phase != JobPhase.STARTING }.phase)
        }
    }

    @Test fun exactHeadAndRotaryMustMatchInBothDirections() = runBlocking {
        for ((head, rotary, declared) in listOf(Triple(1, false, false), Triple(15, false, true), Triple(15, true, false))) {
            fixture(head, rotary, declared) { owner, peer, _ ->
                owner.reviewMachining()
                owner.settle()
                assertNotNull(owner.error.value)
                assertNull(owner.machiningReview.value)
                assertFalse(peer.state.value.started)
            }
        }
    }
}
