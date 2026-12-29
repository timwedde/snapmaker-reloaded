package dev.snapmaker.reloaded.touchscreen.settings

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.job.JobWire
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.simulator.Scenario
import dev.snapmaker.reloaded.simulator.SimulatedController
import dev.snapmaker.reloaded.touchscreen.R
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class FactoryResetTest {
    @Test fun resetUsesOneStockRequestAndNeverRetriesUncertainReplies() {
        for (ack in listOf(byteArrayOf(0), byteArrayOf(6), byteArrayOf(0, 0))) {
            val peer = ResetPeer(ack = ack)
            val result = runReset(peer)
            assertEquals(if (ack.contentEquals(byteArrayOf(0))) R.string.reset_ack else R.string.reset_uncertain, result)
            assertArrayEquals(byteArrayOf(0), peer.resets.single().payload)
        }
    }

    @Test fun lossAfterDispatchIsUncertainAndNeverReplayed() {
        val peer = ResetPeer(dropReply = true)
        assertEquals(R.string.reset_uncertain, runReset(peer))
        assertEquals(1, peer.resets.size)
    }

    @Test fun noWriteWithRecoveryUnknownHeadActiveHeatersMotionOrAnotherOwner() {
        for (peer in listOf(ResetPeer(recovery = JobWire.recoveryInfoResponse(0, "a".repeat(32), "job")),
            ResetPeer(recovery = byteArrayOf(6)), ResetPeer(scenario = Scenario.LASER),
            ResetPeer(scenario = Scenario.UNKNOWN_MODULE), ResetPeer(hot = true),
            ResetPeer(motionAfterProbe = true), ResetPeer(occupied = true), ResetPeer(revokeAfterProbe = true))) {
            assertEquals(R.string.reset_blocked, runReset(peer))
            assertTrue(peer.resets.isEmpty())
        }
    }

    private fun runReset(peer: ResetPeer) = runBlocking {
        val wire = ControllerSession(this, { peer })
        wire.connect()
        try {
            val modules = wire.query(ReadOnlyCommands.modules())
            withTimeout(2000) { wire.nextControllerState() }
            val other = ControllerSession.Events()
            if (peer.occupied) wire.attach(other)
            val result = resetFdm(wire, modules) { !peer.revoked }
            if (wire.connected) {
                if (!peer.occupied) wire.attach(other)
                wire.detach(other)
            }
            result
        } finally { wire.close() }
    }

    /** Real SACP correlation, synthetic periodic state reports and scripted recovery/reset ACKs. */
    private class ResetPeer(val ack: ByteArray = byteArrayOf(0), scenario: Scenario = Scenario.DUAL_EXTRUDER,
        hot: Boolean = false, val recovery: ByteArray = byteArrayOf(208.toByte()), val occupied: Boolean = false,
        val dropReply: Boolean = false, val motionAfterProbe: Boolean = false, val revokeAfterProbe: Boolean = false) : ByteTransport {
        private val queries = SimulatedController(scenario, coldBootAmbientCelsius = if (hot) null else 22.0)
        private val input = LinkedBlockingQueue<ByteArray>()
        private var sequence = 100
        @Volatile private var probed = false
        val revoked get() = probed && revokeAfterProbe
        val resets = mutableListOf<SacpFrame>()

        override fun read(buffer: ByteArray): Int {
            val bytes = input.poll(20, TimeUnit.MILLISECONDS) ?: SacpCodec.encode(
                SacpFrame(2, 1, 1, sequence++, 1, 0xa0, byteArrayOf(0, 0, if (probed && motionAfterProbe) 1 else 0)))
            if (bytes.isEmpty()) return -1
            bytes.copyInto(buffer)
            return bytes.size
        }

        override fun write(bytes: ByteArray) {
            val frame = SacpStreamDecoder().feed(bytes).single()
            val reply = when (frame.commandSet to frame.commandId) {
                0xac to 7 -> { probed = true; recovery }
                1 to 0x13 -> {
                    resets.add(frame)
                    if (dropReply) return close()
                    ack
                }
                else -> {
                    queries.write(bytes)
                    val decoder = SacpStreamDecoder()
                    val buffer = ByteArray(128)
                    var response: SacpFrame?
                    do {
                        val fragment = buffer.copyOf(queries.read(buffer))
                        response = decoder.feed(fragment).singleOrNull()
                    } while (response == null)
                    input.add(SacpCodec.encode(response))
                    return
                }
            }
            input.add(SacpCodec.encode(frame.copy(receiverId = 2, senderId = 1, attribute = 1, payload = reply)))
        }

        override fun close() { queries.close(); input.offer(byteArrayOf()) }
    }
}
