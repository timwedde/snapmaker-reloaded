package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.control.ControllerLease

import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class SharedPrintConnectionTest {
    private class Fixture {
        val root = Files.createTempDirectory("shared-print")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val peer = SimulatedJobController(subscriptionScope = scope.reportScope())
        val opens = AtomicInteger()
        val writes = CopyOnWriteArrayList<SacpFrame>()
        val foreground = CopyOnWriteArrayList<Boolean>()
        val releasedWhileBusy = CompletableDeferred<Boolean>()
        private fun foregroundChanged(active: Boolean) {
            if (!active) releasedWhileBusy.complete(owner.busy.value)
            foreground.add(active)
        }
        val journal = JobRunJournal(root.resolve("session"))
        @Volatile var beforeStopWrite: (() -> Unit)? = null
        private val decoder = SacpStreamDecoder()
        val owner = PrintOwner(scope, journal, RecoveryIntentStore(root.resolve("intent")), { ControllerLease.owned(scope, {
            check(opens.incrementAndGet() == 1) { "Shared connection reopened" }
            object : ByteTransport {
                override fun read(buffer: ByteArray) = peer.read(buffer)
                override fun write(bytes: ByteArray) {
                    val frames = decoder.feed(bytes)
                    writes.addAll(frames)
                    if (frames.any { it.attribute == 0 && it.commandSet == 0xac && it.commandId == 6 }) beforeStopWrite?.invoke()
                    peer.write(bytes)
                }
                override fun close() = peer.close()
            }
        }) }, root, foreground = ::foregroundChanged)
        fun artifact(id: String, text: String) = JobArtifact.import(text.byteInputStream(), root.resolve(id), "$id.gcode")
        suspend fun settled() { owner.busy.first { !it } }
        suspend fun terminal(phase: JobPhase) {
            owner.state.first { it.phase == phase }
            settled()
            assertEquals(phase, journal.read()!!.phase)
            assertTrue(owner.state.value.connected)
        }
        suspend fun close() {
            owner.close(); settled()
            peer.close(); scope.coroutineContext[Job]!!.cancelAndJoin()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun idleRemoteQueriesTwoFilesAndExplicitCloseUseOneReaderAndTransport() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.settled()
                val controller = f.owner.connectAndAwait()
                assertSame(controller, f.owner.connectAndAwait())
                assertEquals(JobPhase.EMPTY, f.owner.state.value.phase)
                val replies = mapOf(40 to CompletableDeferred<SacpFrame>(), 41 to CompletableDeferred<SacpFrame>(), 42 to CompletableDeferred<SacpFrame>())
                val lost = CompletableDeferred<String>()
                val route = controller.attachRemote({ replies[it.sequence]?.complete(it) }, { lost.complete(it) })
                suspend fun query(sequence: Int) {
                    val command = ReadOnlyCommands.coordinates()
                    route.forward(SacpFrame(1, 0, 0, sequence, command.commandSet, command.commandId, command.payload)) {}
                    assertEquals(0, replies.getValue(sequence).await().receiverId)
                    assertTrue(command.decodeResponse(replies.getValue(sequence).await().payload).coordinates.isNotEmpty())
                }
                query(40)
                val first = f.artifact("first", "G1 X1\n".repeat(100))
                assertEquals(0, f.owner.startFileAndAwait(first) {})
                f.owner.state.first { it.phase == JobPhase.WORKING }
                query(41)
                f.owner.stopAvailable.first { it }; f.owner.stop()
                f.terminal(JobPhase.STOPPED)
                assertFalse(lost.isCompleted)
                assertEquals(first.identity, f.journal.read()!!.identity)
                val second = f.artifact("second", "G1 X99\n")
                assertEquals(0, f.owner.startFileAndAwait(second) {})
                f.owner.state.first { it.phase == JobPhase.WORKING }
                assertTrue(f.peer.advance())
                f.peer.state.first { it.acceptedBatches == 1 && !it.awaitingBatch }
                assertTrue(f.peer.advance())
                f.terminal(JobPhase.COMPLETED)
                assertEquals(second.identity, f.journal.read()!!.identity)
                query(42)
                assertFalse(lost.isCompleted)
                assertEquals(1, f.opens.get())
                assertTrue(f.foreground.all { it })
                assertEquals(2, f.writes.count { it.attribute == 0 && it.commandSet == 0xac && it.commandId == 3 })
                assertEquals(1, f.writes.count { it.attribute == 0 && it.commandSet == 1 && it.commandId == 0 && it.payload.take(2) == listOf(1.toByte(), 0xa0.toByte()) })
                f.owner.close(); f.settled()
                lost.await()
                assertFalse(f.owner.state.value.connected)
                assertTrue(f.releasedWhileBusy.await())
                assertFalse(f.foreground.last())
                assertNull(f.journal.read())
            } finally { f.close() }
        }
    }

    @Test fun terminalJournalMustSettleBeforeAnotherFileCanBeAdmitted() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            val acquired = CountDownLatch(1)
            val release = CountDownLatch(1)
            var holder: Job? = null
            try {
                f.settled(); f.owner.connectAndAwait()
                val first = f.artifact("first", "G1 X1\n")
                val second = f.artifact("second", "G1 X2\n")
                assertEquals(0, f.owner.startFileAndAwait(first) {})
                // Start/Stop intent has already been written when the actual Stop reaches the wire.
                f.beforeStopWrite = {
                    holder = f.scope.launch(Dispatchers.IO) {
                        synchronized(f.journal) {
                            acquired.countDown()
                            check(release.await(10, TimeUnit.SECONDS)) { "Journal barrier was never released" }
                        }
                    }
                    check(acquired.await(10, TimeUnit.SECONDS)) { "Journal barrier was never acquired" }
                }
                f.owner.stopAvailable.first { it }; f.owner.stop()
                f.owner.state.first { it.phase == JobPhase.STOPPED }
                assertTrue(f.owner.busy.value)
                assertTrue(runCatching { f.owner.startFileAndAwait(second) {} }.isFailure)
                assertEquals(first.identity, f.owner.state.value.identity)
                assertEquals(1, f.writes.count { it.attribute == 0 && it.commandSet == 0xac && it.commandId == 3 })
                release.countDown(); holder?.join()
                f.beforeStopWrite = null
                f.terminal(JobPhase.STOPPED)
                assertEquals(0, f.owner.startFileAndAwait(second) {})
                f.settled()
                assertEquals(second.identity, f.journal.read()!!.identity)
                assertEquals(JobPhase.UNKNOWN, f.journal.read()!!.phase)
                assertEquals(1, f.opens.get())
            } finally { release.countDown(); holder?.join(); f.close() }
        }
    }

    @Test fun artifactChangedAfterRemoteSelectionCannotDispatchStartOrReplaceJournal() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.settled(); f.owner.connectAndAwait()
                val selected = f.artifact("selected", "G1 X1\n")
                Files.write(selected.directory.resolve("original.gcode"), "G1 X999\n".toByteArray())
                assertTrue(runCatching { f.owner.startFileAndAwait(selected) {} }.isFailure)
                f.settled()
                assertTrue(f.owner.state.value.connected)
                assertEquals(JobPhase.EMPTY, f.owner.state.value.phase)
                assertNull(f.journal.read())
                assertFalse(f.writes.any { it.attribute == 0 && it.commandSet == 0xac && it.commandId == 3 })
            } finally { f.close() }
        }
    }

    @Test fun nativeQueuedMotionBlocksNextFileWhileTerminalConnectionRemainsOwned() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.settled(); f.owner.connectAndAwait()
                val first = f.artifact("first", "G1 X1\n".repeat(100))
                assertEquals(0, f.owner.startFileAndAwait(first) {})
                f.owner.stopAvailable.first { it }; f.owner.stop(); f.terminal(JobPhase.STOPPED)
                val saved = f.journal.read()
                f.peer.simulateControllerState(0, true)
                val next = f.artifact("next", "G1 X2\n")
                assertTrue(runCatching { f.owner.startFileAndAwait(next) {} }.isFailure)
                f.settled()
                assertEquals(saved, f.journal.read())
                assertEquals(first.identity, f.owner.state.value.identity)
                assertTrue(f.owner.state.value.connected)
                assertEquals(1, f.writes.count { it.attribute == 0 && it.commandSet == 0xac && it.commandId == 3 })
            } finally { f.close() }
        }
    }
}
