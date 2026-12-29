package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.GcodeBatch
import dev.snapmaker.reloaded.protocol.*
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
            Files.walk(parent).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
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

    @Test(timeout = 5000) fun `raw batch peer validates requested start inclusive end LF count and capacity`() {
        val cases = listOf(
            hex("00 01000000 01000000 0200 410a"), // wrong start
            hex("00 00000000 01000000 0200 410a"), // one LF for two lines
            hex("00 00000000 00000000 0100 41"), // missing LF
            JobWire.batchResponse(GcodeBatch(0, 0, ("A".repeat(510) + "\n").toByteArray(), false)),
        )
        for (payload in cases) {
            val peer = SimulatedJobController()
            try {
                // Exact source-style length-prefixed textual identity + FDM byte.
                val start = hex("2000") + "0".repeat(32).toByteArray() + hex("0a00") + "test.gcode".toByteArray() + byteArrayOf(0)
                peer.write(SacpCodec.encode(SacpFrame(1, 2, 0, 1, 0xac, 3, start)))
                assertTrue(peer.advance())
                val request = readUntil(peer) { it.commandId == 2 }
                assertThrows(IllegalStateException::class.java) {
                    peer.write(SacpCodec.encode(JobWire.responseFrame(request, payload)))
                }
                assertNotNull(peer.state.value.error)
            } finally { peer.close() }
        }
    }

    @Test(timeout = 5000) fun `fragmented outbound action assembles once`() {
        val peer = SimulatedJobController()
        try {
            val start = hex("2000") + "0".repeat(32).toByteArray() + hex("0a00") + "test.gcode".toByteArray() + byteArrayOf(0)
            val encoded = SacpCodec.encode(SacpFrame(1, 2, 0, 1, 0xac, 3, start))
            encoded.dropLast(1).forEach { peer.write(byteArrayOf(it)) }
            assertFalse(peer.state.value.started)
            peer.write(byteArrayOf(encoded.last()))
            assertTrue(peer.state.value.started)
            assertEquals(3, readUntil(peer) { it.attribute == 1 }.commandId)
        } finally { peer.close() }
    }

    @Test(timeout = 5000) fun `thermal adjustments read back source routing clamps and survive recovery`() {
        fun exchange(peer: SimulatedJobController, set: Int, id: Int, data: ByteArray): ByteArray {
            peer.write(SacpCodec.encode(SacpFrame(1, 2, 0, 70, set, id, data)))
            return readUntil(peer) { it.attribute == 1 && it.commandSet == set && it.commandId == id }.payload
        }
        fun adjust(peer: SimulatedJobController, set: Int, id: Int, data: ByteArray, result: Int = 0) {
            assertArrayEquals(byteArrayOf(result.toByte()), exchange(peer, set, id, data))
        }
        fun assertReadback(peer: SimulatedJobController) {
            val fdm = ReadOnlyCommands.fdmStatus(7).decodeResponse(exchange(peer, 0x10, 1, byteArrayOf(7)))
            assertEquals(listOf(300.0, 0.0), fdm.extruders.map { it.targetTemperature })
            assertEquals(listOf(128, 128, 255), fdm.fans.map { it.speed })
            assertEquals(listOf(0, 1, 2), fdm.fans.map { it.type })
            val bed = ReadOnlyCommands.bedStatus(8).decodeResponse(exchange(peer, 0x14, 1, byteArrayOf(8)))
            assertEquals(listOf(80, 80), bed.zones.map { it.targetTemperature })
            assertEquals(1, bed.workMode)
        }
        val peer = SimulatedJobController()
        try {
            val identity = payload { string("0".repeat(32)); string("test.gcode") }
            adjust(peer, 0xac, 3, identity + byteArrayOf(0))
            adjust(peer, 0x10, 2, payload { u8(99); u8(0); i16(400) }) // FDM ignores key.
            adjust(peer, 0x10, 2, payload { u8(7); u8(1); i16(-1) })
            adjust(peer, 0x10, 2, payload { u8(7); u8(2); i16(250) }, 6)
            adjust(peer, 0x10, 6, byteArrayOf(7, 1, 128.toByte()))
            adjust(peer, 0x10, 6, byteArrayOf(7, 2, 255.toByte()))
            adjust(peer, 0x10, 6, byteArrayOf(7, 3, 20), 6)
            adjust(peer, 0x14, 4, payload { u8(7); u8(0); i16(100) }, 7)
            adjust(peer, 0x14, 4, payload { u8(8); u8(0); i16(200) })
            var bed = ReadOnlyCommands.bedStatus(8).decodeResponse(exchange(peer, 0x14, 1, byteArrayOf(8)))
            assertEquals(listOf(110, 0), bed.zones.map { it.targetTemperature })
            adjust(peer, 0x14, 3, byteArrayOf(8, 1))
            bed = ReadOnlyCommands.bedStatus(8).decodeResponse(exchange(peer, 0x14, 1, byteArrayOf(8)))
            assertEquals(listOf(80, 80), bed.zones.map { it.targetTemperature })
            adjust(peer, 0x14, 3, byteArrayOf(8, 0))
            bed = ReadOnlyCommands.bedStatus(8).decodeResponse(exchange(peer, 0x14, 1, byteArrayOf(8)))
            assertEquals(listOf(80, 0), bed.zones.map { it.targetTemperature })
            adjust(peer, 0x14, 3, byteArrayOf(8, 1))
            adjust(peer, 0x14, 4, payload { u8(8); u8(255); i16(110) })
            adjust(peer, 0x14, 4, payload { u8(8); u8(2); i16(20) }, 6)
            adjust(peer, 0x14, 2, payload { u8(8); u8(0); i16(-1) }, 6)
            adjust(peer, 0x14, 2, payload { u8(8); u8(255); i16(70) }) // Any index beyond1 routes to both zones.
            val both = ReadOnlyCommands.bedStatus(8).decodeResponse(exchange(peer, 0x14, 1, byteArrayOf(8)))
            assertEquals(listOf(70, 70), both.zones.map { it.targetTemperature })
            adjust(peer, 0x14, 2, payload { u8(8); u8(0); i16(110) })
            adjust(peer, 0x14, 2, payload { u8(8); u8(1); i16(110) })
            adjust(peer, 0x10, 2, byteArrayOf(7, 0), 6)
            assertReadback(peer)
            val recovered = SimulatedJobController(recovery = peer.powerLoss())
            try {
                adjust(recovered, 0xac, 8, identity)
                assertReadback(recovered)
            } finally { recovered.close() }
        } finally { peer.close() }
    }

    private fun readUntil(peer: SimulatedJobController, predicate: (SacpFrame) -> Boolean): SacpFrame {
        val parser = SacpStreamDecoder()
        val buffer = ByteArray(1024)
        while (true) {
            val count = peer.read(buffer)
            check(count > 0)
            parser.feed(buffer.copyOf(count)).firstOrNull(predicate)?.let { return it }
        }
    }
    private fun hex(value: String) = value.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
