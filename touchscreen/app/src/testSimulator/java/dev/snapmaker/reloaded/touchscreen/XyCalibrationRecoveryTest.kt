package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.control.ControllerLease

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.simulator.SimulatedRecoveryRecord
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.jobs.FdmSetupOwner
import dev.snapmaker.reloaded.touchscreen.jobs.FdmSetupPreferences
import dev.snapmaker.reloaded.touchscreen.jobs.XyCalibrationActions
import dev.snapmaker.reloaded.touchscreen.jobs.XyCalibrationOwner
import dev.snapmaker.reloaded.touchscreen.jobs.advanceSimulatedXyPrint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class XyCalibrationRecoveryTest {
    @Test fun verificationIntentPrecedesStartAndUnknownCloseRetainsRecoverableArtifact() = verifyRecovery(false)
    @Test fun setupVerificationUsesTheSameDurableIntentAndRecoverableArtifact() = verifyRecovery(true)

    private fun verifyRecovery(setup: Boolean) = runBlocking {
        withTimeout(60000) {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
                val app = ApplicationProvider.getApplicationContext<Application>()
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val root = app.filesDir.toPath().resolve("jobs")
                Files.createDirectories(root)
                val personal = JobArtifact.import("G1 X1\n".byteInputStream(), root.resolve("personal"), "personal.gcode")
                val journal = JobRunJournal(app.filesDir.toPath().resolve("session"))
                val intent = RecoveryIntentStore(app.filesDir.toPath().resolve("session"))
                val reports = scope.reportScope()
                val peer = SimulatedJobController(subscriptionScope = reports)
                val starts = AtomicInteger(0)
                val transport = {
                    object : ByteTransport by peer {
                        override fun write(bytes: ByteArray) {
                            val frame = SacpStreamDecoder().feed(bytes).single()
                            if (frame.attribute == 0 && frame.commandSet == 0xac && frame.commandId == 3) {
                                val record = requireNotNull(journal.read())
                                assertEquals(JobAction.START, record.action)
                                assertEquals(JobPhase.UNKNOWN, record.phase)
                                assertEquals(JobWire.decodeStart(frame.payload).md5, record.identity.originalMd5)
                                assertEquals(record.identity, JobArtifact.open(root.resolve(record.artifactId)).identity)
                                starts.incrementAndGet()
                            }
                            peer.write(bytes)
                        }
                    }
                }
                val setupOwner = if (setup) {
                    FdmSetupPreferences(app).write(dev.snapmaker.reloaded.job.FdmSetupKey(123, 7), FdmSetupMilestone.Z_AND_BED)
                    FdmSetupOwner(app, scope, { ControllerLease.owned(scope, transport) }, foreground = {})
                } else null
                val standalone = if (!setup) XyCalibrationOwner(app, scope, { ControllerLease.owned(scope, transport) }, foreground = {}) else null
                val owner: XyCalibrationActions = setupOwner ?: checkNotNull(standalone)
                fun xyState() = setupOwner?.session?.value?.xy?.state ?: checkNotNull(standalone).state
                fun coreAction(block: suspend (XyCalibrationSession) -> Unit) {
                    if (setupOwner != null) setupOwner.perform { block(xy) } else checkNotNull(standalone).perform(block)
                }
                var recovered: PrintOwner? = null
                suspend fun perform(action: () -> Unit) {
                    withContext(dispatcher) { action() }
                    if (setupOwner != null) {
                        setupOwner.busy.first { !it }
                        assertNull(setupOwner.error.value)
                    } else {
                        checkNotNull(standalone).state.first { !it.busy }
                        assertNull(standalone.state.value.error)
                    }
                }
                try {
                    perform { if (setupOwner != null) setupOwner.connect() else checkNotNull(standalone).connect() }
                    perform { owner.prepare(XyHeatingTargets.PLA, true, true, true) }
                    peer.simulateNozzleTemperature(0, 210.0); peer.simulateNozzleTemperature(1, 210.0)
                    peer.simulateBedTemperature(0, 60.0)
                    perform { coreAction { it.refresh() } }
                    perform(owner::startCalibrationPrint)
                    xyState().first { it.job.phase == JobPhase.WORKING }
                    perform { coreAction { core ->
                        do { advanceSimulatedXyPrint(peer, core, Dispatchers.IO) } while (!peer.state.value.completed)
                    } }
                    perform(owner::reviewCalibrationPrint)
                    perform { owner.selectCorrection(0, 0) }
                    perform(owner::applyCorrection)
                    perform(owner::exitCalibration)
                    perform(owner::startVerification)
                    xyState().first { it.job.phase == JobPhase.WORKING }
                    val record = requireNotNull(journal.read())
                    assertEquals("calibrationXY.gcode", record.identity.fileName)
                    assertEquals(2, starts.get())
                    perform { if (setupOwner != null) setupOwner.close() else checkNotNull(standalone).close() }
                    assertFalse(setupOwner?.hasSession?.value ?: checkNotNull(standalone).hasSession.value)
                    assertEquals(record, journal.read())
                    assertEquals(record.identity, JobArtifact.open(root.resolve(record.artifactId)).identity)
                    personal.validateIdentity()
                    Files.list(root).use { assertEquals(2L, it.count()) }
                    val saved = SimulatedRecoveryRecord(StartJob(record.identity.originalMd5, record.identity.fileName, 0), 0)
                    val restored = PrintOwner(scope, journal, intent, { ControllerLease.owned(scope, { SimulatedJobController(recovery = saved, subscriptionScope = reports) }) }, root, foreground = {})
                    recovered = restored
                    restored.busy.first { !it }
                    withContext(dispatcher) { restored.inspectRecovery() }
                    restored.busy.first { !it }
                    assertNull(restored.error.value)
                    assertTrue(restored.recoveryAvailable.value)
                    withContext(dispatcher) { restored.close() }
                    restored.busy.first { !it }
                    assertFalse(restored.state.value.connected)
                } finally {
                    recovered?.close()
                    scope.coroutineContext[Job]!!.cancelAndJoin()
                }
            }
        }
    }
}
