package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.controller.BedHeatMode
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test

class JobSessionTest {
    @Test fun `restart announcement invalidates active job without transport EOF`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val identity = session.state.value.identity
            stream.restartAnnouncement(0) // Reset notification need not follow the old sequence clock.
            session.await { !it.connected && it.phase == JobPhase.UNKNOWN }
            val receipt = stream.awaitWrites { frames -> frames.any { it.commandSet == 1 && it.commandId == 4 } }
                .single { it.commandSet == 1 && it.commandId == 4 }
            assertEquals(1, receipt.attribute)
            assertEquals(0, receipt.sequence)
            assertArrayEquals(byteArrayOf(0), receipt.payload)
            assertEquals(identity, session.state.value.identity)
            assertTrue(runCatching { session.resume() }.isFailure)
            assertFalse(stream.writes.any { it.attribute == 0 && it.commandSet == 1 && it.commandId == 3 })
        }
    }

    @Test fun `workflow selects its first artifact after connection without reopening it`() = runBlocking {
        val directory = Files.createTempDirectory("workflow-selection")
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stream = FakeTransport()
        val session = JobSession.create(owner, { stream })
        try {
            val artifact = JobArtifact.import("G0 X99\n".byteInputStream(), directory.resolve("artifact"), "calibration.gcode")
            assertTrue(runCatching { session.selectWorkflowArtifact(artifact) }.isFailure)
            session.connect()
            assertEquals(JobPhase.EMPTY, session.state.value.phase)
            assertTrue(runCatching { session.select(artifact) }.isFailure)
            session.selectWorkflowArtifact(artifact)
            assertEquals(artifact.identity, session.state.value.identity)
            assertTrue(session.state.value.connected)
            assertTrue(runCatching { session.selectWorkflowArtifact(artifact) }.isFailure)
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            stream.notify(JobWire.BATCH, 110, JobWire.batchRequest(0, 511))
            val reply = stream.awaitWrites { frames -> frames.any { it.attribute == 1 && it.commandId == JobWire.BATCH && it.sequence == 110 } }
                .single { it.attribute == 1 && it.commandId == JobWire.BATCH && it.sequence == 110 }
            assertArrayEquals("G0 X99\n".toByteArray(), JobWire.decodeBatchResponse(reply.payload).content)
        } finally { session.close(); owner.cancel(); directory.toFile().deleteRecursively() }
    }

    @Test fun `terminal artifact handoff retains duplicate history and serves the next artifact`() = runBlocking {
        for (issue in listOf(0, 20)) fixture { stream, session ->
            val directory = Files.createTempDirectory("job-handoff")
            try {
                val next = JobArtifact.import("G0 X99\n".byteInputStream(), directory.resolve("next"), "verification.gcode")
                stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
                val batch = JobWire.batchRequest(0, 511)
                stream.notify(JobWire.BATCH, 110, batch)
                val originalReply = stream.awaitWrites { frames -> frames.any { it.attribute == 1 && it.commandId == JobWire.BATCH && it.sequence == 110 } }
                    .single { it.attribute == 1 && it.commandId == JobWire.BATCH && it.sequence == 110 }
                stream.notify(JobWire.ISSUE, 111, byteArrayOf(issue.toByte()))
                session.await { it.phase == if (issue == 0) JobPhase.COMPLETED else JobPhase.STOPPED }
                assertTrue(runCatching { session.select(next) }.isFailure)
                session.selectForPrint(next)
                assertEquals(next.identity, session.state.value.identity)
                assertTrue(session.state.value.connected)
                assertNull(session.state.value.servedThroughLine)
                assertNull(session.state.value.issueCode)

                // An old Start result cannot complete the new Start reservation.
                stream.onWrite = { if (it.attribute == 0) stream.respond(it, byteArrayOf(0)) }
                session.start()
                stream.notify(JobAction.START.completionCommand, 100, byteArrayOf(0))
                stream.awaitWrites { frames -> frames.count { it.attribute == 1 && it.commandId == JobAction.START.completionCommand && it.sequence == 100 } == 2 }
                assertEquals(JobPhase.STARTING, session.state.value.phase)
                stream.notify(JobAction.START.completionCommand, 112, byteArrayOf(0))
                session.await { it.phase == JobPhase.WORKING }

                stream.notify(JobWire.ISSUE, 111, byteArrayOf(issue.toByte()))
                stream.notify(JobWire.BATCH, 110, batch)
                val duplicates = stream.awaitWrites { frames -> frames.count { it.attribute == 1 && it.commandId == JobWire.BATCH && it.sequence == 110 } == 2 }
                assertArrayEquals(originalReply.payload, duplicates.last { it.commandId == JobWire.BATCH && it.sequence == 110 }.payload)
                assertEquals(JobPhase.WORKING, session.state.value.phase)
                assertNull(session.state.value.servedThroughLine)
                stream.notify(JobWire.BATCH, 113, batch)
                val fresh = stream.awaitWrites { frames -> frames.any { it.attribute == 1 && it.commandId == JobWire.BATCH && it.sequence == 113 } }
                    .single { it.attribute == 1 && it.commandId == JobWire.BATCH && it.sequence == 113 }
                assertArrayEquals("G0 X99\n".toByteArray(), JobWire.decodeBatchResponse(fresh.payload).content)
                assertFalse(originalReply.payload.contentEquals(fresh.payload))
            } finally { directory.toFile().deleteRecursively() }
        }
    }

    @Test fun `artifact handoff rejects active and unknown jobs`() = runBlocking {
        fixture { stream, session ->
            val directory = Files.createTempDirectory("job-handoff")
            try {
                val next = JobArtifact.import("G0 X99\n".byteInputStream(), directory.resolve("next"), "verification.gcode")
                stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
                assertTrue(runCatching { session.selectWorkflowArtifact(next) }.isFailure)
                stream.close(); session.await { it.phase == JobPhase.UNKNOWN }
                assertTrue(runCatching { session.selectWorkflowArtifact(next) }.isFailure)
                assertNotEquals(next.identity, session.state.value.identity)
            } finally { directory.toFile().deleteRecursively() }
        }
    }

    @Test fun `terminal handoff waits for adjustment ACK and separate completion`() = runBlocking {
        for (completed in listOf(false, true)) fixture { stream, session ->
            val directory = Files.createTempDirectory("job-handoff")
            try {
                val next = JobArtifact.import("G0 X99\n".byteInputStream(), directory.resolve("next"), "verification.gcode")
                stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
                val written = CompletableDeferred<SacpFrame>()
                stream.onWrite = { if (it.attribute == 0) written.complete(it) }
                val adjustment = async {
                    if (completed) session.setLiveZOffset(7, Extruder.LEFT, FixedPoint(0))
                    else session.setNozzleTemperature(7, Extruder.LEFT, 200)
                }
                val request = withTimeout(3000) { written.await() }
                if (completed) stream.respond(request, byteArrayOf(0))
                stream.notify(JobWire.ISSUE, 110, byteArrayOf(0))
                session.await { it.phase == JobPhase.COMPLETED }
                assertTrue(runCatching { session.selectWorkflowArtifact(next) }.isFailure)
                if (completed) stream.zResult(111, 0)
                else stream.respond(request, byteArrayOf(0))
                assertEquals(0, withTimeout(3000) { adjustment.await() })
                session.selectWorkflowArtifact(next)
                assertEquals(JobPhase.READY, session.state.value.phase)
            } finally { directory.toFile().deleteRecursively() }
        }
    }

    @Test fun `terminal issue cannot hand off while Stop still awaits acceptance`() = runBlocking {
        fixture { stream, session ->
            val directory = Files.createTempDirectory("job-handoff")
            try {
                val next = JobArtifact.import("G0 X99\n".byteInputStream(), directory.resolve("next"), "verification.gcode")
                stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
                val written = CompletableDeferred<SacpFrame>()
                stream.onWrite = { if (it.attribute == 0) written.complete(it) }
                val stop = async { session.stop() }
                val request = withTimeout(3000) { written.await() }
                stream.notify(JobWire.ISSUE, 110, byteArrayOf(20))
                session.await { it.phase == JobPhase.STOPPED }
                assertTrue(runCatching { session.selectWorkflowArtifact(next) }.isFailure)
                stream.respond(request, byteArrayOf(0))
                withTimeout(3000) { stop.await() }
                session.selectWorkflowArtifact(next)
                assertEquals(JobPhase.READY, session.state.value.phase)
            } finally { directory.toFile().deleteRecursively() }
        }
    }

    @Test fun `handoff validates artifact identity`() = runBlocking {
        fixture { stream, session ->
            val directory = Files.createTempDirectory("job-handoff")
            try {
                val invalid = JobArtifact.import("G0 X99\n".byteInputStream(), directory.resolve("invalid"), "invalid.gcode")
                val next = JobArtifact.import("G0 X100\n".byteInputStream(), directory.resolve("next"), "verification.gcode")
                stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
                stream.notify(JobWire.ISSUE, 111, byteArrayOf(20))
                session.await { it.phase == JobPhase.STOPPED }
                val original = session.state.value.identity
                Files.writeString(invalid.directory.resolve("original.gcode"), "G0 X98\n")
                assertTrue(runCatching { session.selectWorkflowArtifact(invalid) }.isFailure)
                assertEquals(original, session.state.value.identity)
                assertEquals(JobPhase.STOPPED, session.state.value.phase)
                session.selectWorkflowArtifact(next)
                assertEquals(next.identity, session.state.value.identity)
            } finally { directory.toFile().deleteRecursively() }
        }
    }

    @Test fun actionCompletionClassificationCoversAllActionResultAndStopStates() {
        for (workType in listOf(WorkType.FDM, WorkType.CNC)) {
            for (code in listOf(6, 9, 204, 214, 216, 217, 218, 219, 220, 221, 222, 227)) {
                val startRejected = classifyActionCompletion(JobAction.START, JobPhase.READY, workType, code, false)
                assertEquals(JobPhase.READY, startRejected.phase)
                assertEquals(workType == WorkType.FDM && code == 222, startRejected.startRunout)
                assertEquals("Controller rejected START ($code)", startRejected.error)
                assertEquals(JobPhase.FAILED, classifyActionCompletion(JobAction.START, JobPhase.STARTING, workType, code, false).phase)
            }
            assertEquals(JobPhase.UNKNOWN, classifyActionCompletion(JobAction.START, JobPhase.READY, workType, 13, false).phase)
            for (failCode in listOf(10, 203, 211, 255)) {
                assertEquals(JobPhase.FAILED, classifyActionCompletion(JobAction.START, JobPhase.READY, workType, failCode, false).phase)
            }
            val started = classifyActionCompletion(JobAction.START, JobPhase.READY, workType, 0, false)
            assertEquals(JobPhase.WORKING, started.phase)
            assertNull(started.error)
        }

        for (code in listOf(9, 216, 217, 218, 219, 220, 221, 222, 227)) {
            val resumeRejected = classifyActionCompletion(JobAction.RESUME, JobPhase.PAUSED, WorkType.FDM, code, false)
            assertEquals(JobPhase.PAUSED, resumeRejected.phase)
            assertFalse(resumeRejected.clearPauseIssue)
            assertEquals("Controller rejected RESUME ($code)", resumeRejected.error)
        }
        for (failCode in listOf(10, 206, 211, 213, 255)) {
            assertEquals(JobPhase.FAILED, classifyActionCompletion(JobAction.RESUME, JobPhase.PAUSED, WorkType.FDM, failCode, false).phase)
        }
        val resumed = classifyActionCompletion(JobAction.RESUME, JobPhase.PAUSED, WorkType.FDM, 0, false)
        assertEquals(JobPhase.WORKING, resumed.phase)
        assertTrue(resumed.clearPauseIssue)

        assertEquals(JobPhase.WORKING, classifyActionCompletion(JobAction.PAUSE, JobPhase.WORKING, WorkType.FDM, 9, false).phase)
        for (failCode in listOf(205, 210, 215, 10, 255)) {
            assertEquals(JobPhase.FAILED, classifyActionCompletion(JobAction.PAUSE, JobPhase.WORKING, WorkType.FDM, failCode, false).phase)
        }
        assertEquals(JobPhase.PAUSED, classifyActionCompletion(JobAction.PAUSE, JobPhase.WORKING, WorkType.FDM, 0, false).phase)

        for (previous in listOf(JobPhase.STARTING, JobPhase.RECOVERING, JobPhase.WORKING, JobPhase.PAUSING, JobPhase.PAUSED, JobPhase.RESUMING, JobPhase.FAILED)) {
            val expectedNoStop = if (previous in setOf(JobPhase.WORKING, JobPhase.PAUSED, JobPhase.FAILED)) previous else JobPhase.UNKNOWN
            assertEquals(expectedNoStop, classifyActionCompletion(JobAction.STOP, previous, WorkType.FDM, 9, false).phase)
            assertEquals(JobPhase.STOPPING, classifyActionCompletion(JobAction.STOP, previous, WorkType.FDM, 9, true).phase)
        }
        assertEquals(JobPhase.STOPPING, classifyActionCompletion(JobAction.STOP, JobPhase.WORKING, WorkType.FDM, 11, false).phase)
        assertEquals(JobPhase.STOPPING, classifyActionCompletion(JobAction.STOP, JobPhase.WORKING, WorkType.FDM, 206, true).phase)
        for (failCode in listOf(206, 215, 10, 255)) {
            assertEquals(JobPhase.FAILED, classifyActionCompletion(JobAction.STOP, JobPhase.WORKING, WorkType.FDM, failCode, false).phase)
        }
        assertEquals(JobPhase.STOPPED, classifyActionCompletion(JobAction.STOP, JobPhase.WORKING, WorkType.FDM, 0, false).phase)
        for (code in listOf(222, 227)) {
            assertTrue(retryableRecoveryAck(JobAction.RECOVER, code, null, false))
            assertFalse(retryableRecoveryAck(JobAction.RECOVER, code, 0, false))
            assertFalse(retryableRecoveryAck(JobAction.RECOVER, code, null, true))
            assertEquals(JobPhase.FAILED, classifyActionCompletion(JobAction.RECOVER, JobPhase.READY, WorkType.FDM, code, false).phase)
        }
        assertEquals(JobPhase.WORKING, classifyActionCompletion(JobAction.RECOVER, JobPhase.READY, WorkType.FDM, 0, false).phase)
    }

    @Test fun `pause resource rejection preserves working before or after ACK and allows explicit retry`() = runBlocking {
        for (early in listOf(false, true)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val pause = async { session.pause() }
            val request = withTimeout(3000) { written.await() }
            if (early) {
                stream.notify(0x15, 200, byteArrayOf(9))
                stream.awaitWrites { frames -> frames.any { it.attribute == 1 && it.commandId == 0x15 && it.sequence == 200 } }
                assertEquals(JobPhase.PAUSING, session.state.value.phase)
            }
            stream.respond(request, byteArrayOf(0))
            val receipt = withTimeout(3000) { pause.await() }
            if (!early) stream.notify(0x15, 200, byteArrayOf(9))
            session.await { it.resultCode == 9 }
            assertEquals(9, withTimeout(3000) { receipt.awaitResult() })
            assertEquals(JobPhase.WORKING, session.state.value.phase)
            assertTrue(session.state.value.connected)
            assertEquals(1, stream.writes.count { it.attribute == 0 && it.commandId == 4 })
            stream.autoActions(); session.pause(); session.await { it.phase == JobPhase.PAUSED }
            assertEquals(9, receipt.awaitResult())
            assertEquals(2, stream.writes.count { it.attribute == 0 && it.commandId == 4 })
        }
    }

    @Test fun `stop resource rejection restores only stable phase before or after ACK`() = runBlocking {
        for (early in listOf(false, true)) for (previous in listOf(JobPhase.STARTING, JobPhase.WORKING)) fixture { stream, session ->
            if (previous == JobPhase.STARTING) stream.onWrite = { if (it.attribute == 0) stream.respond(it, byteArrayOf(0)) }
            else stream.autoActions()
            session.start(); session.await { it.phase == previous }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val stop = async { session.stop() }
            val request = withTimeout(3000) { written.await() }
            if (early) {
                stream.notify(0x17, 200, byteArrayOf(9))
                stream.awaitWrites { frames -> frames.any { it.attribute == 1 && it.commandId == 0x17 && it.sequence == 200 } }
                assertEquals(JobPhase.STOPPING, session.state.value.phase)
            }
            stream.respond(request, byteArrayOf(0))
            withTimeout(3000) { stop.await() }
            if (!early) stream.notify(0x17, 200, byteArrayOf(9))
            session.await { it.resultCode == 9 }
            val stable = previous == JobPhase.WORKING
            assertEquals(if (stable) previous else JobPhase.UNKNOWN, session.state.value.phase)
            // Completions for the superseded operation cannot revive it.
            for (command in listOf(0x14, 0x15, 0x16, 0x18)) stream.notify(command, 201 + command, byteArrayOf(0))
            stream.report(250, JobWire.consumedLines(1)); session.await { it.consumedLines == 1L }
            assertEquals(if (stable) previous else JobPhase.UNKNOWN, session.state.value.phase)
            if (stable) {
                stream.autoActions(); session.stop(); session.await { it.phase == JobPhase.STOPPED }
                assertEquals(2, stream.writes.count { it.attribute == 0 && it.commandId == 6 })
            } else assertTrue(runCatching { session.stop() }.isFailure)
        }
    }

    @Test fun `stop rejection after precursor waits for final issue and never undoes a final issue`() = runBlocking {
        for (finalIssue in listOf(20, 11)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val stop = async { session.stop() }
            val request = withTimeout(3000) { written.await() }
            stream.notify(JobWire.ISSUE, 199, byteArrayOf(22)); session.await { it.issueCode == 22 }
            stream.respond(request, byteArrayOf(0)); withTimeout(3000) { stop.await() }
            stream.notify(0x17, 200, byteArrayOf(9))
            session.await { it.resultCode == 9 }
            assertEquals(JobPhase.STOPPING, session.state.value.phase)
            assertTrue(runCatching { session.stop() }.isFailure)
            stream.notify(JobWire.ISSUE, 201, byteArrayOf(finalIssue.toByte()))
            session.await { it.issueCode == finalIssue }
            assertEquals(if (finalIssue == 20) JobPhase.STOPPED else JobPhase.FAILED, session.state.value.phase)
        }
        for (early in listOf(false, true)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val stop = async { session.stop() }
            val request = withTimeout(3000) { written.await() }
            if (!early) { stream.respond(request, byteArrayOf(0)); withTimeout(3000) { stop.await() } }
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(20)); session.await { it.issueCode == 20 }
            stream.notify(0x17, 201, byteArrayOf(9))
            if (early) { stream.respond(request, byteArrayOf(0)); withTimeout(3000) { stop.await() } }
            stream.report(202, JobWire.consumedLines(1)); session.await { it.consumedLines == 1L }
            assertEquals(JobPhase.STOPPED, session.state.value.phase)
        }
    }

    @Test fun `start and resume preflight rejections preserve state allow retry and cannot revive stop`() = runBlocking {
        for (early in listOf(false, true)) fixture { stream, session ->
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val start = async { session.start() }
            val request = withTimeout(3000) { written.await() }
            if (early) {
                stream.notify(0x14, 200, byteArrayOf(222.toByte()))
                stream.awaitWrites { frames -> frames.any { it.attribute == 1 && it.commandId == 0x14 && it.sequence == 200 } }
                assertEquals(JobPhase.STARTING, session.state.value.phase)
            }
            stream.respond(request, byteArrayOf(0))
            withTimeout(3000) { start.await() }
            if (!early) stream.notify(0x14, 200, byteArrayOf(222.toByte()))
            session.await { it.resultCode == 222 }
            assertEquals(JobPhase.READY, session.state.value.phase)
            assertTrue(session.state.value.canRefill)

            stream.onWrite = { if (it.attribute == 0) stream.respond(it, byteArrayOf(0)) }
            session.start()
            stream.notify(0x14, 201, byteArrayOf(0))
            session.await { it.phase == JobPhase.WORKING }
            session.pause(); stream.notify(0x15, 202, byteArrayOf(0)); session.await { it.phase == JobPhase.PAUSED }
            session.resume()
            stream.notify(0x16, 203, byteArrayOf(222.toByte()))
            session.await { it.resultCode == 222 }
            assertEquals(JobPhase.PAUSED, session.state.value.phase)
            session.resume()
            session.stop()
            stream.notify(0x16, 204, byteArrayOf(222.toByte()))
            stream.report(205, JobWire.consumedLines(1)); session.await { it.consumedLines == 1L }
            assertEquals(JobPhase.STOPPING, session.state.value.phase)
        }
    }

    @Test fun `exception stop precursor waits for FDM final reason or cleanup failure`() = runBlocking {
        for (finalIssue in listOf(4, 20, 11)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(22))
            session.await { it.issueCode == 22 }
            assertEquals(JobPhase.STOPPING, session.state.value.phase)
            assertTrue(session.state.value.connected)
            assertTrue(runCatching { session.resume() }.isFailure)
            stream.notify(JobWire.ISSUE, 201, byteArrayOf(finalIssue.toByte()))
            session.await { it.issueCode == finalIssue }
            assertEquals(if (finalIssue == 11) JobPhase.FAILED else JobPhase.STOPPED, session.state.value.phase)
            assertTrue(session.state.value.connected)
            assertEquals(1, stream.writes.count { it.attribute == 0 && it.commandSet == 0xac })
        }
    }

    @Test fun `FDM reason4 is a completed exception stop even without precursor`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            session.resume(); session.await { it.phase == JobPhase.WORKING }
            // consume_a_gcode stops on missing toolhead or resume_finish failure.
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(4))
            session.await { it.issueCode == 4 }
            assertEquals(JobPhase.STOPPED, session.state.value.phase)
            assertTrue(runCatching { session.resume() }.isFailure)
            assertTrue(session.state.value.connected)
        }
    }

    @Test fun `pending Stop ACK or rejection cannot undo observed exception stop`() = runBlocking {
        for (ackFirst in listOf(false, true)) for (result in listOf(0, 7)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val stop = async { session.stop() }
            val request = withTimeout(3000) { written.await() }
            if (ackFirst) {
                stream.respond(request, byteArrayOf(result.toByte()))
                withTimeout(3000) { stop.await() }
            }
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(22))
            session.await { it.issueCode == 22 }
            if (!ackFirst) {
                stream.respond(request, byteArrayOf(result.toByte()))
                withTimeout(3000) { stop.await() }
            }
            assertEquals(JobPhase.STOPPING, session.state.value.phase)
            stream.notify(0x14, 201, byteArrayOf(0))
            stream.notify(0x15, 202, byteArrayOf(0))
            stream.notify(0x16, 203, byteArrayOf(0))
            stream.report(204, JobWire.consumedLines(1))
            session.await { it.consumedLines == 1L }
            assertEquals(JobPhase.STOPPING, session.state.value.phase)
            stream.notify(JobWire.ISSUE, 205, byteArrayOf(11))
            session.await { it.issueCode == 11 }
            stream.notify(0x17, 206, byteArrayOf(0))
            stream.report(207, JobWire.consumedLines(2))
            session.await { it.consumedLines == 2L }
            assertEquals(JobPhase.FAILED, session.state.value.phase)
            assertTrue(session.state.value.connected)
            assertEquals(1, stream.writes.count { it.attribute == 0 && it.commandId == 6 })
        }
    }

    @Test fun `final exception issue before pending Stop ACK stays terminal`() = runBlocking {
        for (result in listOf(0, 7)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val stop = async { session.stop() }
            val request = withTimeout(3000) { written.await() }
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(22))
            session.await { it.phase == JobPhase.STOPPING && it.issueCode == 22 }
            stream.notify(JobWire.ISSUE, 201, byteArrayOf(20))
            session.await { it.phase == JobPhase.STOPPED }
            stream.respond(request, byteArrayOf(result.toByte()))
            withTimeout(3000) { stop.await() }
            assertEquals(JobPhase.STOPPED, session.state.value.phase)
            assertEquals(20, session.state.value.issueCode)
            assertTrue(session.state.value.connected)
        }
    }

    @Test fun `exception precursor invalidates pending resume completion`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            stream.onWrite = { if (it.attribute == 0) stream.respond(it, byteArrayOf(0)) }
            session.resume()
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(22))
            session.await { it.issueCode == 22 }
            stream.notify(0x16, 201, byteArrayOf(0))
            stream.notify(JobWire.ISSUE, 202, byteArrayOf(21))
            session.await { it.issueCode == 21 }
            assertEquals(JobPhase.STOPPING, session.state.value.phase)
            stream.notify(JobWire.ISSUE, 203, byteArrayOf(20))
            session.await { it.phase == JobPhase.STOPPED }
        }
    }

    @Test fun emergencyFaultOrModeSurvivesClearAndLateCompletionAndBlocksNewActions() = runBlocking {
        for (active in listOf(false, true)) for (mode in listOf(false, true)) fixture { stream, session ->
            stream.autoActions()
            if (active) { session.start(); session.await { it.phase == JobPhase.WORKING } }
            if (mode) stream.telemetry(1, 0xa0, 200, byteArrayOf(0, 11, 0))
            else {
                stream.emergencyFault(200, true)
                stream.emergencyFault(201, false)
            }
            session.await { it.emergencyStopReported && (mode || it.emergencyStopObservation?.pressed == false) }
            assertEquals(if (active) JobPhase.FAILED else JobPhase.READY, session.state.value.phase)
            assertEquals(if (mode) null else false, session.state.value.emergencyStopObservation?.pressed)
            assertTrue(runCatching { session.start() }.isFailure)
            assertTrue(runCatching { session.stop() }.isFailure)
            if (active) {
                stream.notify(JobWire.ISSUE, 202, byteArrayOf(0))
                stream.notify(JobWire.ISSUE, 203, byteArrayOf(20))
                session.await { it.issueCode == 20 }
                assertEquals(JobPhase.FAILED, session.state.value.phase)
            }
        }
    }

    @Test fun `emergency rejects ordinary resume and Stop including queued sends`() = runBlocking {
        for (resume in listOf(false, true)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            if (resume) { session.pause(); session.await { it.phase == JobPhase.PAUSED } }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val query = async { session.query(ReadOnlyCommands.coordinates()) }
            val request = withTimeout(3000) { written.await() }
            val action = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { if (resume) session.resume() else session.stop() }
            }
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(8))
            session.await { it.issueCode == 8 }
            assertEquals(JobPhase.FAILED, session.state.value.phase)
            stream.respond(request, byteArrayOf(0, 0, 0, 1, 0, 0))
            withTimeout(3000) { query.await() }
            assertTrue(withTimeout(3000) { action.await() }.exceptionOrNull() is IllegalStateException)
            stream.notify(JobWire.ISSUE, 201, byteArrayOf(16))
            session.await { it.issueCode == 16 }
            assertTrue(session.state.value.emergencyStopReported)
            assertEquals(JobPhase.FAILED, session.state.value.phase)
            assertTrue(runCatching { session.resume() }.isFailure)
            assertTrue(runCatching { session.stop() }.isFailure)
            assertTrue(session.state.value.connected)
            assertFalse(stream.writes.any { it.attribute == 0 && it.commandId == if (resume) 5 else 6 })
        }
    }

    @Test fun `resume issue remains notification unknown issue stays numeric and only zero completes`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            val resumeCount = stream.writes.count { it.attribute == 0 && it.commandId == 5 }
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(21))
            session.await { it.issueCode == 21 }
            assertEquals(JobPhase.WORKING, session.state.value.phase)
            assertEquals(resumeCount, stream.writes.count { it.attribute == 0 && it.commandId == 5 })
            for ((index, code) in listOf(2, 5, 73).withIndex()) {
                stream.notify(JobWire.ISSUE, 201 + index, byteArrayOf(code.toByte()))
                session.await { it.issueCode == code }
                assertEquals(JobPhase.FAILED, session.state.value.phase)
            }
            assertTrue(session.state.value.connected)
            stream.notify(JobWire.ISSUE, 204, byteArrayOf(0))
            session.await { it.phase == JobPhase.COMPLETED }
            assertEquals(0, session.state.value.issueCode)
        }
    }

    @Test fun `immediate rejection cannot grant refill even with an early runout completion`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    stream.notify(0x14, 40, byteArrayOf(222.toByte()))
                    stream.respond(request, byteArrayOf(222.toByte()))
                }
            }
            session.start()
            session.await { it.resultCode == 222 }
            assertFalse(session.state.value.canRefill)
            assertTrue(runCatching { session.prepareFilament(7) }.isFailure)
            assertFalse(stream.writes.any { it.commandSet == 0x10 })
        }
    }

    @Test fun `early completion is acknowledged but cannot bypass immediate rejection`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    stream.notify(0x14, 40, byteArrayOf(0))
                    stream.respond(request, byteArrayOf(7))
                }
            }
            val receipt = session.start()
            session.await { it.resultCode == 7 }
            assertEquals(7, withTimeout(3000) { receipt.awaitResult() })
            assertEquals(JobPhase.READY, session.state.value.phase)
            assertTrue(stream.writes.any { it.attribute == 1 && it.sequence == 40 && it.commandId == 0x14 })
            stream.notify(0x14, 40, byteArrayOf(0))
            stream.awaitWrites { frames -> frames.count { it.attribute == 1 && it.sequence == 40 && it.commandId == 0x14 } == 2 }
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            assertEquals(7, receipt.awaitResult())
        }
    }

    @Test fun `early successful completion works and replayed pause cannot complete another pause`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    if (request.commandId == 3) stream.notify(0x14, 40, byteArrayOf(0))
                    stream.respond(request, byteArrayOf(0))
                }
            }
            session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); stream.notify(0x15, 41, byteArrayOf(0)); session.await { it.phase == JobPhase.PAUSED }
            session.resume(); stream.notify(0x16, 42, byteArrayOf(0)); session.await { it.phase == JobPhase.WORKING }
            session.pause(); stream.notify(0x15, 41, byteArrayOf(0))
            stream.awaitWrites { it.count { frame -> frame.sequence == 41 && frame.attribute == 1 } == 2 }
            assertEquals(JobPhase.PAUSING, session.state.value.phase)
            stream.notify(0x15, 43, byteArrayOf(0)); session.await { it.phase == JobPhase.PAUSED }
        }
    }

    @Test fun `cancelling a receipt waiter preserves operation and exact delayed result`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { if (it.attribute == 0) stream.respond(it, byteArrayOf(0)) }
            val receipt = session.start()
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { receipt.awaitResult() }
            assertFalse(cancelled.isCompleted)
            cancelled.cancelAndJoin()
            assertEquals(JobPhase.STARTING, session.state.value.phase)
            assertTrue(session.state.value.connected)
            val result = async(start = CoroutineStart.UNDISPATCHED) { receipt.awaitResult() }
            assertFalse(result.isCompleted)
            stream.notify(0x14, 200, byteArrayOf(9))
            assertEquals(9, withTimeout(3000) { result.await() })
            session.await { it.phase == JobPhase.READY }
            val next = session.start()
            stream.notify(0x14, 201, byteArrayOf(0))
            assertEquals(0, withTimeout(3000) { next.awaitResult() })
            session.await { it.phase == JobPhase.WORKING }
            stream.notify(0x14, 200, byteArrayOf(9))
            stream.awaitWrites { frames -> frames.count { it.attribute == 1 && it.commandId == 0x14 && it.sequence == 200 } == 2 }
            assertEquals(9, receipt.awaitResult())
            assertEquals(JobPhase.WORKING, session.state.value.phase)
            assertEquals(2, stream.writes.count { it.attribute == 0 && it.commandId == 3 })
        }
    }

    @Test fun `emergency terminal issue or batch failure invalidates pending receipt without late revival`() = runBlocking {
        for (cause in listOf("emergency", "terminal issue", "batch failure")) fixture { stream, session ->
            stream.onWrite = { if (it.attribute == 0) stream.respond(it, byteArrayOf(0)) }
            val receipt = session.start()
            when (cause) {
                "emergency" -> stream.emergencyFault(200, true)
                "terminal issue" -> stream.notify(JobWire.ISSUE, 200, byteArrayOf(20))
                "batch failure" -> stream.notify(JobWire.BATCH, 200, JobWire.batchRequest(99, 511))
            }
            val expectedPhase = if (cause == "terminal issue") JobPhase.STOPPED else JobPhase.FAILED
            session.await { it.phase == expectedPhase }
            assertTrue(withTimeout(3000) { runCatching { receipt.awaitResult() } }.exceptionOrNull() is IllegalStateException)
            stream.notify(0x14, 201, byteArrayOf(0))
            stream.awaitWrites { frames -> frames.any { it.attribute == 1 && it.commandId == 0x14 && it.sequence == 201 } }
            assertEquals(expectedPhase, session.state.value.phase)
            assertTrue(runCatching { receipt.awaitResult() }.isFailure)
        }
    }

    @Test fun `ACK alone stays pending and disconnect leaves unknown without retry`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { if (it.attribute == 0) stream.respond(it, byteArrayOf(0)) }
            val receipt = session.start()
            val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { receipt.awaitResult() } }
            assertFalse(result.isCompleted)
            assertEquals(JobPhase.STARTING, session.state.value.phase)
            stream.close()
            session.await { !it.connected }
            assertTrue(withTimeout(3000) { result.await() }.isFailure)
            assertEquals(JobPhase.UNKNOWN, session.state.value.phase)
            assertEquals(1, stream.writes.count { it.attribute == 0 && it.commandId == 3 })
        }
    }

    @Test fun `explicit abort interrupts a blocked controller batch response write`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            stream.blockReplies = true
            stream.notify(2, 50, JobWire.batchRequest(0, 511))
            withTimeout(3000) { stream.blockedReply.await() }
            withTimeout(3000) { session.abort() }
            assertEquals(JobPhase.UNKNOWN, session.state.value.phase)
            assertFalse(session.state.value.connected)
            assertNull(session.state.value.servedThroughLine)
        }
    }

    @Test fun `idle cursor is ignored and fresh progress may rewind but stale reports cannot overwrite it`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                assertEquals(1 to 0, request.commandSet to request.commandId)
                assertArrayEquals(payload { u8(0xac); u8(0xa0); u16(2000) }, request.payload)
                stream.report(35, JobWire.consumedLines(123))
                stream.respond(request, byteArrayOf(0))
            }
            session.controllerSession.subscribeJobProgress()
            assertNull(session.state.value.consumedLines)
            stream.autoActions()
            session.start(); session.await { it.phase == JobPhase.WORKING }
            assertNull(session.state.value.consumedLines)
            stream.report(41, JobWire.consumedLines(3))
            session.await { it.consumedLines == 3L }
            stream.report(43, JobWire.consumedLines(1))
            session.await { it.consumedLines == 1L }
            stream.report(42, JobWire.consumedLines(2))
            stream.report(43, JobWire.consumedLines(3))
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            assertEquals(1L, session.state.value.consumedLines)
        }
    }

    @Test fun `subscription report is never acknowledged and wrapped completion sequence remains valid`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    stream.respond(request, byteArrayOf(0))
                    if (request.commandId == 3) stream.notify(0x14, 40, byteArrayOf(0))
                }
            }
            session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); stream.notify(0x15, 41, byteArrayOf(0)); session.await { it.phase == JobPhase.PAUSED }
            session.resume(); stream.notify(0x16, 42, byteArrayOf(0)); session.await { it.phase == JobPhase.WORKING }
            // Every step is forward within the uint16 serial-number half-range.
            listOf(100, 32000, 64000, 65535, 0, 40).forEachIndexed { line, sequence ->
                stream.report(sequence, JobWire.consumedLines(line.toLong()))
            }
            session.await { it.consumedLines == 5L }
            assertFalse(stream.writes.any { it.commandId == 0xa0 })
            session.pause(); stream.notify(0x15, 41, byteArrayOf(0)); session.await { it.phase == JobPhase.PAUSED }
        }
    }

    @Test fun `stop stays available while start completion is missing and late start cannot revive job`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    stream.respond(request, byteArrayOf(0))
                    if (request.commandId == 6) stream.notify(0x17, 41, byteArrayOf(0))
                }
            }
            val start = session.start()
            assertEquals(JobPhase.STARTING, session.state.value.phase)
            val stop = session.stop(); session.await { it.phase == JobPhase.STOPPED }
            assertTrue(withTimeout(3000) { runCatching { start.awaitResult() } }.exceptionOrNull() is IllegalStateException)
            assertEquals(0, withTimeout(3000) { stop.awaitResult() })
            stream.notify(0x14, 42, byteArrayOf(0))
            stream.awaitWrites { it.any { frame -> frame.sequence == 42 && frame.attribute == 1 } }
            assertEquals(JobPhase.STOPPED, session.state.value.phase)
            assertTrue(runCatching { start.awaitResult() }.isFailure)
            assertEquals(0, stop.awaitResult())
        }
    }

    @Test fun `completion retry across sequence wrap cannot reject a newer start`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { frame -> if (frame.attribute == 0) {
                stream.respond(frame, byteArrayOf(0))
                stream.notify(0x14, 65535, byteArrayOf(9))
            } }
            session.start(); session.await { it.phase == JobPhase.READY && it.resultCode == 9 }
            stream.report(0, JobWire.consumedLines(0))
            val request = CompletableDeferred<SacpFrame>()
            stream.onWrite = { frame -> if (frame.attribute == 0) request.complete(frame) }
            val starting = async { session.start() }
            val next = withTimeout(3000) { request.await() }
            stream.notify(0x14, 65535, byteArrayOf(9))
            stream.awaitWrites { frames -> frames.count { it.commandId == 0x14 && it.attribute == 1 && it.sequence == 65535 } == 2 }
            stream.respond(next, byteArrayOf(0))
            withTimeout(3000) { starting.await() }
            assertEquals(JobPhase.STARTING, session.state.value.phase)
            stream.notify(0x14, 1, byteArrayOf(0))
            session.await { it.phase == JobPhase.WORKING }
        }
    }

    @Test fun `batch retry across wrap replays its exact response after the job stops`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            stream.report(32768, JobWire.consumedLines(0))
            val request = JobWire.batchRequest(0, 511)
            stream.notify(2, 65535, request)
            val first = stream.awaitWrites { it.any { frame -> frame.commandId == 2 && frame.sequence == 65535 } }
                .last { it.commandId == 2 && it.sequence == 65535 }
            stream.report(0, JobWire.consumedLines(1))
            stream.notify(1, 1, byteArrayOf(12))
            session.await { it.phase == JobPhase.STOPPED }
            stream.notify(2, 65535, request)
            val replay = stream.awaitWrites { frames -> frames.count { it.commandId == 2 && it.sequence == 65535 } == 2 }
                .last { it.commandId == 2 && it.sequence == 65535 }
            assertArrayEquals(SacpCodec.encode(first), SacpCodec.encode(replay))
        }
    }

    @Test fun `batch pulls replay exact bytes seek backward and never imply consumed or completed`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions()
            session.start(); session.await { it.phase == JobPhase.WORKING }
            stream.notify(2, 50, JobWire.batchRequest(1, 511))
            val first = stream.awaitWrites { it.any { frame -> frame.sequence == 50 } }.last { it.sequence == 50 }
            assertEquals(1L, JobWire.decodeBatchResponse(first.payload).startLine)
            stream.notify(2, 50, JobWire.batchRequest(1, 511))
            val duplicate = stream.awaitWrites { it.count { frame -> frame.sequence == 50 } == 2 }.last { it.sequence == 50 }
            assertArrayEquals(SacpCodec.encode(first), SacpCodec.encode(duplicate))
            stream.notify(2, 51, JobWire.batchRequest(0, 511))
            val backward = stream.awaitWrites { it.any { frame -> frame.sequence == 51 } }.last { it.sequence == 51 }
            assertEquals(0L, JobWire.decodeBatchResponse(backward.payload).startLine)
            stream.notify(2, 52, JobWire.batchRequest(3, 511))
            stream.awaitWrites { it.any { frame -> frame.sequence == 52 } }
            assertNull(session.state.value.consumedLines)
            assertEquals(JobPhase.WORKING, session.state.value.phase)
            stream.report(53, JobWire.consumedLines(1)); session.await { it.consumedLines == 1L }
            session.stop(); session.await { it.phase == JobPhase.STOPPED }
        }
    }

    @Test fun `invalid batch returns error and artifact mutation is refused before start`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            stream.notify(2, 50, JobWire.batchRequest(99, 511))
            val response = stream.awaitWrites { it.any { frame -> frame.sequence == 50 } }.last { it.sequence == 50 }
            assertEquals(1, JobWire.decodeBatchResponse(response.payload).result)
            session.await { it.phase == JobPhase.FAILED }
            session.stop(); session.await { it.phase == JobPhase.STOPPED }
        }
        val directory = Files.createTempDirectory("job-mutated")
        val artifact = JobArtifact.import("G0 X1\n".byteInputStream(), directory.resolve("artifact"), "test.gcode")
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stream = FakeTransport()
        val session = JobSession.create(owner, { stream })
        try {
            session.select(artifact); session.connect()
            Files.writeString(artifact.directory.resolve("original.gcode"), "G0 X2\n")
            try { session.start(); fail("Mutation must prevent start") } catch (_: IllegalStateException) { }
            assertEquals(listOf(1 to 7), stream.writes.map { it.commandSet to it.commandId })
        } finally { session.close(); owner.cancel(); directory.toFile().deleteRecursively() }
    }

    @Test fun `queries and unsolicited batch pulls correlate independently`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 1) {
                    stream.notify(2, 60, JobWire.batchRequest(0, 511))
                    stream.respond(request.copy(sequence = request.sequence + 1), byteArrayOf(99))
                    // Coordinates: result, homed, coordinate system, alignment, zero axes, zero offsets.
                    stream.respond(request, byteArrayOf(0, 0, 0, 1, 0, 0))
                }
            }
            assertTrue(session.query(ReadOnlyCommands.coordinates()).homed)
            stream.awaitWrites { it.any { frame -> frame.commandId == 2 && frame.sequence == 60 } }
            assertEquals(JobPhase.WORKING, session.state.value.phase)
        }
    }

    @Test fun `cancelling a queued query leaves active request and print connected`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val first = async { session.query(ReadOnlyCommands.coordinates()) }
            val request = withTimeout(3000) { written.await() }
            val queued = launch(start = CoroutineStart.UNDISPATCHED) { session.query(ReadOnlyCommands.coordinates()) }
            queued.cancelAndJoin()
            assertTrue(session.state.value.connected)
            assertEquals(JobPhase.WORKING, session.state.value.phase)
            stream.respond(request, byteArrayOf(0, 0, 0, 1, 0, 0))
            assertTrue(withTimeout(3000) { first.await() }.homed)
            assertEquals(1, stream.writes.count { it.commandSet == 1 && it.commandId == 0x30 })
        }
    }

    @Test fun `live Z query decodes offsets and ACK alone cannot finish an adjustment`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val accepted = CompletableDeferred<Unit>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0xa0) {
                    if (request.commandId == 0x16) stream.respond(request, payload {
                        u8(0); u8(7); u8(2); u8(0); i32(-125); u8(1); i32(250)
                    }) else {
                        assertArrayEquals(payload { u8(7); u8(1); i32(-125) }, request.payload)
                        stream.respond(request, byteArrayOf(0))
                        accepted.complete(Unit)
                    }
                }
            }
            val offsets = checkNotNull(session.readLiveZOffsets(7).value)
            assertEquals(listOf(-0.125, 0.25), offsets.map { it.millimeters })
            val adjustment = async { session.setLiveZOffset(7, Extruder.RIGHT, FixedPoint(-125)) }
            withTimeout(3000) { accepted.await() }
            assertFalse(adjustment.isCompleted)
            assertTrue(runCatching { session.setLiveZOffset(7, Extruder.LEFT, FixedPoint(0)) }.exceptionOrNull() is IllegalStateException)
            // Same sequence as the AC start completion must remain independent.
            stream.zResult(100, 0)
            assertEquals(0, withTimeout(3000) { adjustment.await() })
            assertTrue(stream.writes.any { it.attribute == 1 && it.commandSet == 0xa0 && it.commandId == 0x19 && it.sequence == 100 })
            assertEquals(JobPhase.WORKING, session.state.value.phase)
        }
    }

    @Test fun `early Z completion cannot bypass immediate rejection and duplicates cannot finish another adjustment`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0xa0) {
                    stream.zResult(200, 0)
                    stream.respond(request, byteArrayOf(7))
                }
            }
            assertEquals(7, session.setLiveZOffset(7, Extruder.LEFT, FixedPoint(25)))
            for ((sequence, result) in listOf(201 to 5, 202 to 0)) {
                stream.onWrite = { request ->
                    if (request.attribute == 0 && request.commandSet == 0xa0) {
                        stream.zResult(sequence, result)
                        stream.respond(request, byteArrayOf(0))
                    }
                }
                assertEquals(result, session.setLiveZOffset(7, Extruder.LEFT, FixedPoint(25)))
            }
            val accepted = CompletableDeferred<Unit>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0xa0) {
                    stream.respond(request, byteArrayOf(0)); accepted.complete(Unit)
                }
            }
            val adjustment = async { session.setLiveZOffset(7, Extruder.LEFT, FixedPoint(50)) }
            withTimeout(3000) { accepted.await() }
            stream.zResult(202, 0)
            stream.awaitWrites { frames -> frames.count { it.commandSet == 0xa0 && it.attribute == 1 && it.sequence == 202 } == 2 }
            assertFalse(adjustment.isCompleted)
            stream.zResult(203, 0)
            assertEquals(0, withTimeout(3000) { adjustment.await() })
        }
    }

    @Test fun `missing Z completion becomes unknown on cancellation or disconnect without retry`() = runBlocking {
        for (cancel in listOf(true, false)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val accepted = CompletableDeferred<Unit>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0xa0) {
                    stream.respond(request, byteArrayOf(0)); accepted.complete(Unit)
                }
            }
            val adjustment = async { runCatching { session.setLiveZOffset(7, Extruder.LEFT, FixedPoint(25)) } }
            withTimeout(3000) { accepted.await() }
            if (cancel) adjustment.cancelAndJoin() else {
                stream.close()
                assertTrue(withTimeout(3000) { adjustment.await() }.isFailure)
            }
            session.await { !it.connected }
            assertEquals(JobPhase.UNKNOWN, session.state.value.phase)
            assertEquals(1, stream.writes.count { it.commandSet == 0xa0 && it.attribute == 0 })
        }
    }

    @Test fun `queued Z adjustment rechecks phase and remains unsent after job completion`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { if (it.attribute == 0) written.complete(it) }
            val query = async { session.query(ReadOnlyCommands.coordinates()) }
            val request = withTimeout(3000) { written.await() }
            val adjustment = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { session.setLiveZOffset(7, Extruder.LEFT, FixedPoint(25)) }
            }
            stream.notify(JobWire.ISSUE, 200, byteArrayOf(0))
            session.await { it.phase == JobPhase.COMPLETED }
            stream.respond(request, byteArrayOf(0, 0, 0, 1, 0, 0))
            withTimeout(3000) { query.await() }
            assertTrue(withTimeout(3000) { adjustment.await() }.exceptionOrNull() is IllegalStateException)
            assertFalse(stream.writes.any { it.commandSet == 0xa0 })
            assertTrue(session.state.value.connected)
        }
    }

    @Test fun `filament preparation substitutes zero and preserves observed nonzero targets without waiting for heat`() = runBlocking {
        for ((left, right, indices) in listOf(Triple(0.0, 225.0, listOf(0, 1)),
            Triple(215.0, 0.0, listOf(0, 1)), Triple(0.0, 0.0, listOf(0)))) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            var queries = 0
            val expected = listOf(if (left == 0.0) 210 else left.toInt(), if (right == 0.0) 210 else right.toInt()).take(indices.size)
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) {
                    if (request.commandId == 1) {
                        stream.respond(request, if (queries++ == 0) fdmStatus(current = 20.0, target = left, rightTarget = right, indices = indices)
                            else fdmStatus(current = 20.0, target = expected[0].toDouble(), rightTarget = expected.last().toDouble(), indices = indices))
                    } else {
                        val index = request.payload[1].toInt()
                        assertArrayEquals(payload { u8(7); u8(index); i16(expected[index]) }, request.payload)
                        stream.respond(request, byteArrayOf(0))
                    }
                }
            }
            val confirmed = session.prepareFilament(7)
            assertEquals(expected.map { it.toDouble() }, confirmed.extruders.map { it.targetTemperature })
            assertEquals(listOf(1) + List(indices.size) { 2 } + listOf(1),
                stream.writes.filter { it.commandSet == 0x10 && it.attribute == 0 }.map { it.commandId })
            assertEquals(JobPhase.PAUSED, session.state.value.phase)
        }
    }

    @Test fun `filament preparation rejects unavailable ambiguous or nonintegral targets before writes`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            assertTrue(runCatching { session.prepareFilament(7) }.isFailure)
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            var status = fdmStatus()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) stream.respond(request, status)
            }
            for (invalid in listOf(fdmStatus(key = 8), fdmStatus(online = 0), fdmStatus(indices = emptyList()),
                fdmStatus(indices = listOf(0, 0)), fdmStatus(indices = listOf(0, 2)), fdmStatus(indices = listOf(1)),
                fdmStatus(target = 301.0), fdmStatus(indices = listOf(0), target = 276.0),
                fdmStatus(active = 0), fdmStatus(rightActive = 1), fdmStatus(target = 210.5))) {
                status = invalid
                assertTrue(runCatching { session.prepareFilament(7) }.isFailure)
            }
            assertFalse(stream.writes.any { it.commandSet == 0x10 && it.commandId == 2 })
            assertTrue(session.state.value.connected)
        }
    }

    @Test fun `filament preparation blocks Resume and loading until fresh readback`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            var queries = 0
            val readback = CompletableDeferred<SacpFrame>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) {
                    if (request.commandId == 1 && queries++ > 0) readback.complete(request)
                    else stream.respond(request, if (request.commandId == 1) fdmStatus(target = 0.0) else byteArrayOf(0))
                }
            }
            val preparing = async { session.prepareFilament(7) }
            val query = withTimeout(3000) { readback.await() }
            assertFalse(preparing.isCompleted)
            assertTrue(runCatching { session.resume() }.isFailure)
            assertTrue(runCatching { session.loadFilament(7, Extruder.LEFT) }.isFailure)
            assertTrue(runCatching { session.prepareFilament(7) }.isFailure)
            stream.respond(query, fdmStatus(current = 20.0))
            withTimeout(3000) { preparing.await() }
            stream.autoActions(); session.resume(); session.await { it.phase == JobPhase.WORKING }
        }
    }

    @Test fun `filament preparation fails on partial rejection or readback mismatch without retry`() = runBlocking {
        for (rejectRight in listOf(true, false)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) {
                    stream.respond(request, if (request.commandId == 1) fdmStatus(target = 0.0)
                        else byteArrayOf(if (rejectRight && request.payload[1].toInt() == 1) 7 else 0))
                }
            }
            val failure = runCatching { session.prepareFilament(7) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(2, stream.writes.count { it.commandSet == 0x10 && it.commandId == 2 && it.attribute == 0 })
            assertEquals(if (rejectRight) 1 else 2, stream.writes.count { it.commandSet == 0x10 && it.commandId == 1 && it.attribute == 0 })
            assertEquals(JobPhase.PAUSED, session.state.value.phase)
            stream.autoActions(); session.resume(); session.await { it.phase == JobPhase.WORKING }
        }
    }

    @Test fun `Stop during preparation prevents remaining temperature writes`() = runBlocking {
        for (stopAfterWrite in listOf(false, true)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            val held = CompletableDeferred<SacpFrame>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) {
                    if (stopAfterWrite && request.commandId == 1) stream.respond(request, fdmStatus(target = 0.0))
                    else held.complete(request)
                }
            }
            val preparing = async { runCatching { session.prepareFilament(7) } }
            val request = withTimeout(3000) { held.await() }
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
            session.await { it.phase == JobPhase.STOPPING }
            stream.autoActions()
            stream.respond(request, if (stopAfterWrite) byteArrayOf(0) else fdmStatus(target = 0.0))
            assertTrue(withTimeout(3000) { preparing.await() }.isFailure)
            withTimeout(3000) { stopping.await() }
            session.await { it.phase == JobPhase.STOPPED }
            assertEquals(if (stopAfterWrite) 1 else 0, stream.writes.count { it.commandSet == 0x10 && it.commandId == 2 && it.attribute == 0 })
            assertTrue(session.state.value.connected)
        }
    }

    @Test fun `filament load uses active nozzle recipe and independent early completion`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            var sequence = 200
            var immediate = 7
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) {
                    if (request.commandId == 1) stream.respond(request, fdmStatus())
                    else {
                        assertArrayEquals(payload {
                            u8(7); u8(0); i32(100000); i32(240000); i32(0); i32(0)
                        }, request.payload)
                        stream.filamentResult(sequence++, 0)
                        stream.respond(request, byteArrayOf(immediate.toByte()))
                    }
                }
            }
            assertEquals(7, session.loadFilament(7, Extruder.LEFT))
            immediate = 0
            assertEquals(0, session.loadFilament(7, Extruder.LEFT))
            assertEquals(JobPhase.PAUSED, session.state.value.phase)
            val accepted = CompletableDeferred<Unit>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) {
                    stream.respond(request, if (request.commandId == 1) fdmStatus() else byteArrayOf(0))
                    if (request.commandId == 9) accepted.complete(Unit)
                }
            }
            val loading = async { session.loadFilament(7, Extruder.LEFT) }
            withTimeout(3000) { accepted.await() }
            assertTrue(runCatching { session.resume() }.isFailure)
            assertTrue(runCatching { session.loadFilament(7, Extruder.LEFT) }.isFailure)
            stream.filamentResult(201, 0)
            stream.awaitWrites { frames -> frames.count {
                it.commandSet == 0x10 && it.commandId == 0x0c && it.attribute == 1 && it.sequence == 201
            } == 2 }
            assertFalse(loading.isCompleted)
            stream.filamentResult(202, 5)
            assertEquals(5, withTimeout(3000) { loading.await() })
            assertEquals(JobPhase.PAUSED, session.state.value.phase)
        }
    }

    @Test fun `filament load rejects absent cold untargeted and ambiguous or inactive nozzles`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            assertTrue(runCatching { session.loadFilament(7, Extruder.LEFT) }.isFailure)
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            var status = fdmStatus()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) stream.respond(request, status)
            }
            for (invalid in listOf(fdmStatus(present = false), fdmStatus(current = 204.0), fdmStatus(target = 0.0),
                fdmStatus(current = 169.0, target = 170.0), fdmStatus(active = 0), fdmStatus(rightActive = 1))) {
                status = invalid
                assertTrue(runCatching { session.loadFilament(7, Extruder.LEFT) }.isFailure)
            }
            status = fdmStatus()
            assertTrue(runCatching { session.loadFilament(7, Extruder.RIGHT) }.isFailure)
            assertFalse(stream.writes.any { it.commandSet == 0x10 && it.commandId == 9 })
            assertTrue(session.state.value.connected)
        }
    }

    @Test fun `Stop remains available during load preflight and prevents subsequent extrusion`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            val queried = CompletableDeferred<SacpFrame>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) queried.complete(request)
            }
            val loading = async { runCatching { session.loadFilament(7, Extruder.LEFT) } }
            val query = withTimeout(3000) { queried.await() }
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
            session.await { it.phase == JobPhase.STOPPING }
            stream.autoActions()
            stream.respond(query, fdmStatus())
            assertTrue(withTimeout(3000) { loading.await() }.isFailure)
            withTimeout(3000) { stopping.await() }
            session.await { it.phase == JobPhase.STOPPED }
            assertFalse(stream.writes.any { it.commandSet == 0x10 && it.commandId == 9 })
            assertTrue(session.state.value.connected)
        }
    }

    @Test fun `Stop can complete while filament execution completion is missing`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            val accepted = CompletableDeferred<Unit>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) {
                    stream.respond(request, if (request.commandId == 1) fdmStatus() else byteArrayOf(0))
                    if (request.commandId == 9) accepted.complete(Unit)
                }
            }
            val loading = async { session.loadFilament(7, Extruder.LEFT) }
            withTimeout(3000) { accepted.await() }
            stream.autoActions(); session.stop(); session.await { it.phase == JobPhase.STOPPED }
            assertFalse(loading.isCompleted)
            stream.filamentResult(200, 0)
            assertEquals(0, withTimeout(3000) { loading.await() })
            assertEquals(JobPhase.STOPPED, session.state.value.phase)
        }
    }

    @Test fun `missing filament completion aborts on cancellation or disconnect without retry`() = runBlocking {
        for (cancel in listOf(true, false)) fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            session.pause(); session.await { it.phase == JobPhase.PAUSED }
            val accepted = CompletableDeferred<Unit>()
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 0x10) {
                    stream.respond(request, if (request.commandId == 1) fdmStatus() else byteArrayOf(0))
                    if (request.commandId == 9) accepted.complete(Unit)
                }
            }
            val loading = async { runCatching { session.loadFilament(7, Extruder.LEFT) } }
            withTimeout(3000) { accepted.await() }
            if (cancel) loading.cancelAndJoin() else {
                stream.close()
                assertTrue(withTimeout(3000) { loading.await() }.isFailure)
            }
            session.await { !it.connected }
            assertEquals(JobPhase.UNKNOWN, session.state.value.phase)
            assertEquals(1, stream.writes.count { it.commandSet == 0x10 && it.commandId == 9 && it.attribute == 0 })
        }
    }

    private fun fdmStatus(current: Double = 205.0, target: Double = 210.0,
        active: Int = 1, rightActive: Int = 0, rightTarget: Double = target,
        key: Int = 7, online: Int = 2, indices: List<Int> = listOf(0, 1), present: Boolean = true): ByteArray = payload {
        u8(0); u8(key); u8(online); u8(0); u8(indices.size)
        indices.forEachIndexed { position, index ->
            u8(index); u8(if (present) 0 else 1); u8(0); u8(if (position == 0) active else rightActive); u8(0)
            i32(400); i32((current * 1000).toInt()); i32(((if (index == 0) target else rightTarget) * 1000).toInt())
        }
        u8(0)
    }

    @Test fun `start applies bed mode and ignores completion before the job request`() = runBlocking {
        fixture { stream, session ->
            var reads = 0
            var beforeSendCalled = false
            stream.onWrite = { frame ->
                if (frame.attribute == 0) when (frame.commandSet to frame.commandId) {
                    0x14 to 1 -> {
                        if (reads++ == 0) {
                            stream.notify(0x14, 200, byteArrayOf(0))
                            stream.respond(frame, bedStatus(110, 0, 0))
                        } else stream.respond(frame, bedStatus(80, 80, 1))
                    }
                    0x14 to 3 -> {
                        assertArrayEquals(byteArrayOf(8, 1), frame.payload)
                        stream.respond(frame, byteArrayOf(0))
                    }
                    0xac to 3 -> {
                        assertTrue(beforeSendCalled)
                        stream.respond(frame, byteArrayOf(0))
                    }
                }
            }
            val receipt = session.start(8, BedHeatMode.GLOBAL) {
                assertFalse(stream.writes.any { it.attribute == 0 && it.commandSet == 0xac && it.commandId == 3 })
                beforeSendCalled = true
            }
            assertEquals(JobPhase.STARTING, session.state.value.phase)
            assertEquals(listOf(1 to 7, 0x14 to 1, 0x14 to 3, 0x14 to 1, 0xac to 3),
                stream.writes.filter { it.attribute == 0 }.map { it.commandSet to it.commandId })
            stream.notify(0x14, 201, byteArrayOf(0))
            session.await { it.phase == JobPhase.WORKING }
            assertEquals(0, withTimeout(3000) { receipt.awaitResult() })
        }
    }

    @Test fun `bed mode rejection or readback mismatch never sends start`() = runBlocking {
        for (reject in listOf(true, false)) fixture { stream, session ->
            stream.onWrite = { frame ->
                if (frame.attribute == 0) when (frame.commandId) {
                    1 -> stream.respond(frame, bedStatus(110, 0, 0))
                    3 -> stream.respond(frame, byteArrayOf(if (reject) 7 else 0))
                }
            }
            assertTrue(runCatching { session.start(8, BedHeatMode.GLOBAL) }.isFailure)
            assertEquals(JobPhase.READY, session.state.value.phase)
            assertTrue(session.state.value.connected)
            assertFalse(stream.writes.any { it.commandSet == 0xac && it.commandId == 3 })
        }
    }

    @Test fun `peer0 actions observe ACK and independent completion without sending screen ACKs`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val originalWrites = stream.writes.size
            var sequence = 20
            var completionSequence = 200
            for ((action, expected) in listOf(JobAction.PAUSE to JobPhase.PAUSED,
                JobAction.RESUME to JobPhase.WORKING, JobAction.STOP to JobPhase.STOPPED)) {
                val request = SacpFrame(1, 0, 0, sequence++, 0xac, action.requestCommand, byteArrayOf())
                val permit = session.prepareRemoteForward(request)!!
                assertFalse(permit.duplicate)
                permit.dispatchGuard()
                val completion = SacpFrame(0, 1, 0, completionSequence++, 0xac, action.completionCommand, byteArrayOf(0))
                // Independent notification can race the immediate ACK; neither alone is sufficient.
                session.observeRemoteFrame(completion)
                assertNotEquals(expected, session.state.value.phase)
                val ack = SacpFrame(0, 1, 1, request.sequence, 0xac, action.requestCommand, byteArrayOf(0))
                session.observeRemoteFrame(ack)
                assertEquals(0, permit.receipt.awaitResult())
                assertEquals(expected, session.state.value.phase)
                session.observeRemoteFrame(completion)
                assertEquals(expected, session.state.value.phase)
                val retry = session.prepareRemoteForward(request)!!
                assertTrue(retry.duplicate)
                assertSame(permit.receipt, retry.receipt)
                assertArrayEquals(SacpCodec.encode(ack), SacpCodec.encode(retry.cachedReply!!))
                assertTrue(runCatching { retry.dispatchGuard() }.isFailure)
            }
            assertEquals(originalWrites, stream.writes.size)
        }
    }

    @Test fun `remote rejection unsent cancellation and disconnect preserve native proof boundaries`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val request = SacpFrame(1, 0, 0, 20, 0xac, 4, byteArrayOf())
            val unsent = session.prepareRemoteForward(request)!!
            unsent.failed(IllegalStateException("Authorization revoked before send"))
            assertEquals(JobPhase.WORKING, session.state.value.phase)
            assertTrue(session.state.value.connected)
            session.remoteDisconnected("TCP closed")
            // A new TCP session starts its own host sequence clock.
            val next = session.prepareRemoteForward(request)!!
            assertFalse(next.duplicate)
            next.dispatchGuard()
            session.observeRemoteFrame(SacpFrame(0, 1, 1, 20, 0xac, 4, byteArrayOf(6)))
            assertEquals(6, next.receipt.awaitResult())
            assertEquals(JobPhase.WORKING, session.state.value.phase)
            val uncertain = session.prepareRemoteForward(request.copy(sequence = 21))!!
            uncertain.dispatchGuard()
            session.remoteDisconnected("TCP disappeared before completion")
            assertEquals(JobPhase.UNKNOWN, session.state.value.phase)
            assertTrue(runCatching { uncertain.receipt.awaitResult() }.isFailure)
            assertTrue(runCatching { session.prepareRemoteForward(request.copy(sequence = 22)) }.isFailure)
        }
    }

    @Test fun `delayed local completion cannot complete a peer0 reservation`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val request = SacpFrame(1, 0, 0, 20, 0xac, 4, byteArrayOf())
            val permit = session.prepareRemoteForward(request)!!
            permit.dispatchGuard()
            session.observeRemoteFrame(SacpFrame(0, 1, 1, 20, 0xac, 4, byteArrayOf(0)))
            stream.notify(0x15, 200, byteArrayOf(0))
            stream.awaitWrites { frames -> frames.any { it.attribute == 1 && it.commandId == 0x15 && it.sequence == 200 } }
            assertEquals(JobPhase.PAUSING, session.state.value.phase)
            session.observeRemoteFrame(SacpFrame(0, 1, 0, 201, 0xac, 0x15, byteArrayOf(0)))
            assertEquals(0, permit.receipt.awaitResult())
            assertEquals(JobPhase.PAUSED, session.state.value.phase)
        }
    }

    @Test fun `remote completion duplicates remain retired across wrap and a new TCP sequence clock`() = runBlocking {
        fixture { stream, session ->
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            var requestSequence = 20
            suspend fun action(action: JobAction, completionSequence: Int) {
                val request = SacpFrame(1, 0, 0, requestSequence++, 0xac, action.requestCommand, byteArrayOf())
                val permit = session.prepareRemoteForward(request)!!
                permit.dispatchGuard()
                session.observeRemoteFrame(SacpFrame(0, 1, 1, request.sequence, 0xac, action.requestCommand, byteArrayOf(0)))
                session.observeRemoteFrame(SacpFrame(0, 1, 0, completionSequence, 0xac, action.completionCommand, byteArrayOf(0)))
                assertEquals(0, permit.receipt.awaitResult())
            }
            // Drive the physical connection's clock, which survives workflow handoffs.
            suspend fun advanceClock(sequence: Int) {
                stream.report(sequence, payload { u8(0); u32(sequence.toLong()) })
                session.await { it.consumedLines == sequence.toLong() }
            }
            advanceClock(32767)
            advanceClock(65534)
            advanceClock(65535)
            action(JobAction.PAUSE, 65535)
            advanceClock(0)
            action(JobAction.RESUME, 0)
            val next = SacpFrame(1, 0, 0, requestSequence++, 0xac, 4, byteArrayOf())
            val pending = session.prepareRemoteForward(next)!!
            pending.dispatchGuard()
            session.observeRemoteFrame(SacpFrame(0, 1, 1, next.sequence, 0xac, 4, byteArrayOf(0)))
            session.observeRemoteFrame(SacpFrame(0, 1, 0, 65535, 0xac, 0x15, byteArrayOf(0)))
            assertEquals(JobPhase.PAUSING, session.state.value.phase)
            advanceClock(1)
            session.observeRemoteFrame(SacpFrame(0, 1, 0, 1, 0xac, 0x15, byteArrayOf(0)))
            assertEquals(0, pending.receipt.awaitResult())
            session.remoteDisconnected("Completed action followed by TCP close")
            requestSequence = 20
            action(JobAction.RESUME, 2)
            assertEquals(JobPhase.WORKING, session.state.value.phase)
        }
    }

    @Test fun `disconnect during durable remote admission cannot leave a late reservation`() = runBlocking {
        val directory = Files.createTempDirectory("remote-admission")
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stream = FakeTransport()
        val writing = CompletableDeferred<Unit>()
        val written = CompletableDeferred<Unit>()
        val authorized = AtomicBoolean(true)
        val session = JobSession.create(owner, { stream }, beforeAction = { action, _ ->
            if (action == JobAction.PAUSE) { writing.complete(Unit); written.await() }
        })
        try {
            val artifact = JobArtifact.import("G1 X1\n".byteInputStream(), directory.resolve("artifact"), "part.gcode")
            session.select(artifact); session.connect()
            stream.autoActions(); session.start(); session.await { it.phase == JobPhase.WORKING }
            val request = SacpFrame(1, 0, 0, 20, 0xac, 4, byteArrayOf())
            val pending = async { runCatching { session.prepareRemoteForward(request) { check(authorized.get()) } } }
            withTimeout(3000) { writing.await() }
            authorized.set(false)
            session.remoteDisconnected("Luban left while the journal write was pending")
            written.complete(Unit)
            assertTrue(withTimeout(3000) { pending.await() }.isFailure)
            assertEquals(JobPhase.WORKING, session.state.value.phase)
            assertTrue(session.state.value.connected)
            assertFalse(stream.writes.any { it.commandSet == 0xac && it.commandId == 4 })
            assertNull(session.replayRemoteForward(request))
        } finally { written.complete(Unit); session.close(); owner.cancel(); directory.toFile().deleteRecursively() }
    }

    private fun bedStatus(center: Int, outer: Int, mode: Int): ByteArray = payload {
        u8(0); u8(8); u8(2)
        listOf(center, outer).forEachIndexed { index, target -> u8(index); i32(20000); u16(target) }
        u8(mode)
    }

    companion object {
        private lateinit var sharedDirectory: Path
        private lateinit var sharedArtifact: JobArtifact

        @BeforeClass @JvmStatic fun setupSharedArtifact() {
            sharedDirectory = Files.createTempDirectory("job-session-shared")
            sharedArtifact = JobArtifact.import("G0 X1\n;hi\nG0 X2\n".byteInputStream(), sharedDirectory.resolve("artifact"), "test.gcode")
        }

        @AfterClass @JvmStatic fun teardownSharedArtifact() {
            sharedDirectory.toFile().deleteRecursively()
        }
    }

    private suspend fun fixture(block: suspend (FakeTransport, JobSession) -> Unit) {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stream = FakeTransport()
        val session = JobSession.create(owner, { stream })
        try { session.select(sharedArtifact); session.connect(); block(stream, session) }
        finally { session.close(); owner.coroutineContext.job.cancelAndJoin() }
    }
    private suspend fun JobSession.await(predicate: (JobState) -> Boolean) = withTimeout(3000) { state.first(predicate) }

    private class FakeTransport : ByteTransport {
        private val incoming = LinkedBlockingQueue<ByteArray>()
        private val closed = AtomicBoolean()
        private val writeCount = MutableStateFlow(0)
        val writes = CopyOnWriteArrayList<SacpFrame>()
        @Volatile var onWrite: (SacpFrame) -> Unit = {}
        @Volatile var onCleanup: (SacpFrame) -> Unit = { respond(it, byteArrayOf(0)) }
        @Volatile var blockReplies = false
        val blockedReply = CompletableDeferred<Unit>()
        private val releaseWrite = CountDownLatch(1)
        private var notificationSequence = 100
        override fun read(buffer: ByteArray): Int {
            val bytes = incoming.take()
            if (bytes.isEmpty()) return -1
            bytes.copyInto(buffer); return bytes.size
        }
        override fun write(bytes: ByteArray) {
            check(!closed.get())
            val frame = SacpStreamDecoder().feed(bytes).single()
            if (blockReplies && frame.attribute == 1) {
                blockedReply.complete(Unit)
                check(releaseWrite.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Abort did not release the writer" }
                check(!closed.get())
            }
            if (frame.attribute == 0 && frame.commandSet == 4 && frame.commandId == 2) {
                respond(frame, byteArrayOf(0, 0, 0))
                return
            }
            writes += frame
            if (frame.attribute == 0 && frame.commandSet == 1 && frame.commandId == 7) {
                assertArrayEquals(byteArrayOf(2), frame.payload)
                onCleanup(frame)
            } else onWrite(frame)
            writeCount.value = writes.size
        }
        fun respond(request: SacpFrame, payload: ByteArray) = enqueue(SacpFrame(2, 1, 1, request.sequence, request.commandSet, request.commandId, payload))
        fun notify(id: Int, sequence: Int, payload: ByteArray) = enqueue(SacpFrame(2, 1, 0, sequence, 0xac, id, payload))
        fun emergencyFault(sequence: Int, pressed: Boolean) = enqueue(SacpFrame(2, 1, 0, sequence, 4,
            if (pressed) 0 else 1, if (pressed) byteArrayOf(0, 5, 2, 1, 0) else byteArrayOf(1, 0, 5, 2, 1, 0)))
        fun restartAnnouncement(sequence: Int) = enqueue(SacpFrame(2, 1, 0, sequence, 1, 4, byteArrayOf()))
        fun telemetry(set: Int, id: Int, sequence: Int, payload: ByteArray) =
            enqueue(SacpFrame(2, 1, 1, sequence, set, id, payload))
        fun filamentResult(sequence: Int, result: Int) = enqueue(SacpFrame(2, 1, 0, sequence, 0x10, 0x0c, byteArrayOf(result.toByte())))
        fun zResult(sequence: Int, result: Int) = enqueue(SacpFrame(2, 1, 0, sequence, 0xa0, 0x19, byteArrayOf(result.toByte())))
        fun report(sequence: Int, payload: ByteArray) = enqueue(SacpFrame(2, 1, 1, sequence, 0xac, 0xa0, payload))
        private fun enqueue(frame: SacpFrame) { incoming.put(SacpCodec.encode(frame)) }
        fun autoActions() { onWrite = { frame ->
            if (frame.attribute == 0 && frame.commandSet == 0xac) {
                respond(frame, byteArrayOf(0))
                JobAction.entries.firstOrNull { it.requestCommand == frame.commandId }?.let { notify(it.completionCommand, notificationSequence++, byteArrayOf(0)) }
            }
        } }
        suspend fun awaitWrites(predicate: (List<SacpFrame>) -> Boolean): List<SacpFrame> = withTimeout(3000) {
            var snapshot: List<SacpFrame> = emptyList()
            writeCount.first {
                snapshot = writes.toList()
                predicate(snapshot)
            }
            snapshot
        }
        override fun close() { if (closed.compareAndSet(false, true)) { releaseWrite.countDown(); incoming.put(byteArrayOf()) } }
    }
}
