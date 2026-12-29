package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.control.ControllerLease

import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.simulator.*
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class RetainedPrintOwnerTest {
    private suspend fun fixture(scenario: JobScenario = JobScenario.NORMAL, dropStartCompletion: Boolean = false,
        block: suspend CoroutineScope.(PrintOwner, SimulatedJobController) -> Unit) = withTimeout(10000) {
        val root = Files.createTempDirectory("retained-print")
        val service = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val peer = SimulatedJobController(scenario, subscriptionScope = service.reportScope())
        val journal = JobRunJournal(root.resolve("session"))
        val decoder = SacpStreamDecoder()
        var pending = byteArrayOf()
        var offset = 0
        val transport = object : ByteTransport {
            override fun read(buffer: ByteArray): Int {
                while (offset == pending.size) {
                    val chunk = ByteArray(1024)
                    val count = peer.read(chunk)
                    if (count < 0) return count
                    pending = decoder.feed(chunk.copyOf(count)).filterNot { dropStartCompletion &&
                        it.attribute == 0 && it.commandSet == JobWire.COMMAND_SET && it.commandId == JobAction.START.completionCommand
                    }.flatMap { SacpCodec.encode(it).asList() }.toByteArray()
                    offset = 0
                }
                val count = minOf(buffer.size, pending.size - offset)
                pending.copyInto(buffer, startIndex = offset, endIndex = offset + count)
                offset += count
                return count
            }
            override fun write(bytes: ByteArray) {
                val frame = SacpStreamDecoder().feed(bytes).single()
                if (frame.attribute == 0 && frame.commandSet == JobWire.COMMAND_SET && frame.commandId == JobAction.START.requestCommand) {
                    assertEquals(JobAction.START, journal.read()!!.action)
                    assertEquals(JobPhase.UNKNOWN, journal.read()!!.phase)
                }
                peer.write(bytes)
            }
            override fun close() = peer.close()
        }
        val owner = PrintOwner(service, journal, RecoveryIntentStore(root.resolve("intent")), { ControllerLease.owned(service, { transport }) }, root, foreground = {})
        try {
            val artifact = JobArtifact.import("G1 X1\n".repeat(100).byteInputStream(), root.resolve("artifact"), "part.gcode")
            owner.busy.first { !it }
            owner.prepare(artifact.directory)
            owner.busy.first { !it }
            assertNull(owner.error.value)
            assertEquals(JobPhase.READY, owner.state.first { it.phase != JobPhase.EMPTY }.phase)
            block(owner, peer)
        } finally {
            owner.close()
            owner.busy.first { !it }
            peer.close()
            service.coroutineContext[Job]!!.cancelAndJoin()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun cancellingTheWaiterKeepsFileServingAndStopAvailableWhileStartCompletionIsMissing() = runBlocking {
        fixture(dropStartCompletion = true) { owner, peer ->
            val waiter = async { owner.startAndAwait {} }
            try {
                owner.state.first { it.phase == JobPhase.STARTING }
                peer.state.first { it.started }
                owner.busy.first { !it }
                owner.stopAvailable.first { it }
                assertFalse(waiter.isCompleted)
            } finally {
                waiter.cancelAndJoin()
            }
            assertTrue(owner.state.value.connected)
            assertTrue(peer.advance())
            peer.state.first { it.nextRequestedLine > 0 && !it.awaitingBatch }
            owner.stop()
            owner.state.first { it.phase == JobPhase.STOPPED }
            owner.busy.first { !it }
            assertFalse(peer.state.value.started)
            assertTrue(owner.state.value.connected)
        }
    }

    @Test fun retainedActionsReturnNativeResultsAndGuardFailureDoesNotLoseThePreparedSession() = runBlocking {
        for (scenario in listOf(JobScenario.NORMAL, JobScenario.REJECT_START)) fixture(scenario) { owner, peer ->
            assertTrue(runCatching { owner.startAndAwait { error("Authorization revoked") } }.exceptionOrNull() is IllegalStateException)
            owner.busy.first { !it }
            assertFalse(peer.state.value.started)
            assertTrue(owner.state.value.connected)
            assertEquals(if (scenario == JobScenario.NORMAL) 0 else 214, owner.startAndAwait {})
            owner.busy.first { !it }
            if (scenario == JobScenario.NORMAL) {
                owner.state.first { it.phase == JobPhase.WORKING }
                owner.pause()
                owner.state.first { it.phase == JobPhase.PAUSED }; owner.busy.first { !it }
                assertTrue(runCatching { owner.resumeAndAwait { error("Authorization revoked") } }.isFailure)
                owner.busy.first { !it }
                assertTrue(peer.state.value.paused)
                assertEquals(0, owner.resumeAndAwait {})
                owner.state.first { it.phase == JobPhase.WORKING }
            } else {
                assertFalse(peer.state.value.started)
                owner.state.first { it.phase == JobPhase.READY && it.resultCode == 214 }
            }
        }
    }
}
