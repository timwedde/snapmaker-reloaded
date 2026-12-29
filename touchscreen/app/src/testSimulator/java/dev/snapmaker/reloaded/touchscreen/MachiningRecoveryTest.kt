package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.simulator.SimulatedRecoveryRecord
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class MachiningRecoveryTest {
    private suspend fun fixture(head: Int, line: Long, stock: Boolean = false, block: suspend (PrintOwner, SimulatedJobController, RecoveryIntentStore) -> Unit) =
        withTimeout(25000) {
            val root = Files.createTempDirectory("machining-recovery")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reports = scope.reportScope()
            try {
                val laser = head == 20
                val header = if (laser) ";header_type: laser\n;tool_head: 40W Laser Module"
                    else ";header_type: cnc\n;tool_head: levelTwoCNCToolheadForSM2"
                val body = ";Header Start\n$header\n;is_rotate: false\n;Header End\n" + "G1 Y1\n".repeat(100)
                val identity = JobArtifact.import(body.byteInputStream(), root.resolve("file"), if (laser) "part.nc" else "part.cnc").identity
                val journal = JobRunJournal(root.resolve("journal"))
                journal.write(JobRunRecord("file", identity, JobPhase.UNKNOWN, JobAction.START))
                val intent = RecoveryIntentStore(root.resolve("intent"))
                val saved = SimulatedRecoveryRecord(JobWire.decodeStart(JobWire.start(identity).payload), line, head, listOf(100))
                val peer = SimulatedJobController(recovery = saved, toolheadId = head, stockInventory = stock, subscriptionScope = reports)
                peer.simulateHomed(false)
                val owner = PrintOwner(reports, journal, intent, { ControllerLease.owned(scope, { peer }) }, root, foreground = {})
                owner.settle()
                owner.inspectRecovery()
                owner.settle()
                assertTrue(owner.error.value, owner.recoveryAvailable.value)
                try { block(owner, peer, intent) } finally { peer.close() }
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
                root.toFile().deleteRecursively()
            }
        }

    private suspend fun PrintOwner.settle() { busy.first { !it } }

    @Test fun unhomedRecoveryNeedsFreshLocalReviewAndUsesNativeCursor() = runBlocking {
        for (head in listOf(15, 20)) fixture(head, 17) { owner, peer, intent ->
            owner.recover()
            owner.settle()
            assertFalse(peer.state.value.started)
            owner.reviewMachining()
            owner.settle()
            val review = checkNotNull(owner.machiningReview.value) { owner.error.value.orEmpty() }
            assertEquals(17L, review.checkpoint?.line)
            assertFalse(review.coordinates.homed)
            assertNull(intent.read())
            if (head == 20) {
                peer.simulateLaserSafety(1)
                owner.confirmMachining(review)
                owner.settle()
                peer.simulateLaserSafety(0)
                owner.confirmMachining(review)
                owner.settle()
                assertFalse(peer.state.value.started)
                assertNull(intent.read())
                owner.reviewMachining()
                owner.settle()
            }
            owner.confirmMachining(checkNotNull(owner.machiningReview.value) { owner.error.value.orEmpty() })
            owner.settle()
            assertTrue(owner.error.value, peer.state.value.recovered)
            assertEquals(17L, peer.state.value.nextRequestedLine)
            assertEquals(RecoveryAction.RECOVER, intent.read()?.action)
            owner.state.first { it.phase == JobPhase.WORKING }
            owner.pause()
            owner.state.first { it.phase == JobPhase.PAUSED }
            owner.settle()
            owner.reviewMachining()
            owner.settle()
            assertNull(checkNotNull(owner.machiningReview.value) { owner.error.value.orEmpty() }.checkpoint)
        }
    }

    @Test fun invalidCheckpointAllowsDiscardOnly() = runBlocking {
        // The stock controller can report a matching file and cursor but cannot attest its saved origin.
        for ((line, stock) in listOf(0L to false, 500L to false, 17L to true)) fixture(15, line, stock) { owner, peer, intent ->
            owner.reviewMachining()
            owner.settle()
            assertNotNull(owner.error.value)
            assertNull(owner.machiningReview.value)
            assertNull(intent.read())
            assertFalse(peer.state.value.started)
            assertTrue(owner.declineAvailable.value)
        }
    }
}
