package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.MaintenanceSession
import dev.snapmaker.reloaded.protocol.ControllerStateReports
import dev.snapmaker.reloaded.control.controlDisplayPosition
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.BedHeatMode
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.protocol.FaultNotification
import dev.snapmaker.reloaded.protocol.MachineFault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class MaintenanceSessionTest {
    @Test fun parkHomesWhenNeededAndUsesStockMachinePositionWithoutHeating() = runBlocking {
        for (homed in listOf(false, true)) {
            val f = Fixture()
            try {
                f.peer.simulateHomed(homed)
                f.session.connect()
                f.session.parkToolheadAndBed()
                val coordinates = f.session.state.value.coordinates!!
                assertTrue(coordinates.homed)
                assertEquals(0, coordinates.coordinateSystem)
                assertEquals(listOf(200.0, 400.0, 250.0), (0..2).map { axis ->
                    coordinates.coordinates.single { it.axis == axis }.value
                })
                assertEquals(1, f.moves)
                assertEquals(if (homed) 1 else 2, f.effects)
            } finally { f.close() }
        }
    }

    @Test fun displaySwitchSubtractsOriginWithoutChangingJogFrame() = runBlocking {
        val f = Fixture()
        try {
            f.logicalXShift = 100000
            f.originXShift = 100000
            f.session.connect()
            val coordinates = f.session.state.value.coordinates!!
            assertEquals(-57.5, coordinates.controlDisplayPosition(MotionAxis.X, false)!!, 0.0)
            assertEquals(-157.5, coordinates.controlDisplayPosition(MotionAxis.X, true)!!, 0.0)
            assertEquals(0, coordinates.coordinateSystem)
            assertEquals(0, f.effects)
        } finally { f.close() }
    }

    @Test fun parkRejectsMalformedFrameBeforeMovingAndChangedFrameAfterMoving() = runBlocking {
        for (malformed in listOf(false, true)) {
            val f = Fixture()
            try {
                f.session.connect()
                f.malformedOrigin = malformed
                f.changedFrameAfterMove = !malformed
                rejects { f.session.parkToolheadAndBed() }
                assertEquals(if (malformed) 0 else 1, f.moves)
            } finally { f.close() }
        }
    }

    @Test fun entrySelectsMachineFrameWithoutHeatingOrMotion() = runBlocking {
        val f = Fixture()
        try {
            f.peer.write(dev.snapmaker.reloaded.protocol.SacpCodec.encode(dev.snapmaker.reloaded.protocol.SacpFrame(
                1, 2, 0, 9, 1, 0x31, byteArrayOf(1))))
            check(f.peer.read(ByteArray(1024)) > 0)
            f.session.connect()
            assertEquals(0, f.session.state.value.coordinates!!.coordinateSystem)
            assertEquals(0, f.effects)
            assertEquals(42.5, f.session.state.value.coordinates!!.coordinates.single { it.axis == 0 }.value, 0.0)
        } finally { f.close() }
    }

    private class Fixture(scenario: JobScenario = JobScenario.NORMAL, toolheadId: Int = 13,
        recovery: SimulatedRecoveryRecord? = null) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(scenario, toolheadId = toolheadId, recovery = recovery, subscriptionScope = reportScope)
        val effectSent = CompletableDeferred<Unit>()
        @Volatile var effects = 0
        @Volatile var bedEffects = 0
        @Volatile var moves = 0
        @Volatile var suppressControllerReports = false
        @Volatile var inactiveAxisClamp = false
        @Volatile var logicalXShift = 0
        @Volatile var originXShift = 0
        @Volatile var malformedOrigin = false
        @Volatile var changedFrameAfterMove = false
        private val transport = InterceptingTransport(
            peer = peer,
            onOutgoing = { frame ->
                // The peer can deliver completion on the reader before write() returns.
                if (frame.commandSet == 1 && frame.commandId == 0x34) moves++
                val move = frame.takeIf { inactiveAxisClamp && it.commandSet == 1 && it.commandId == 0x34 }
                when {
                    move != null -> {
                        // Native limits apply to the entire destination: model an inactive Y outside its current limit.
                        val extraY = dev.snapmaker.reloaded.protocol.payload { u8(1); i32(500000) }
                        val changed = byteArrayOf(2) + move.payload.copyOfRange(1, 6) + extraY + move.payload.copyOfRange(6, move.payload.size)
                        move.copy(payload = changed)
                    }
                    logicalXShift != 0 && frame.commandSet == 1 && frame.commandId == 0x34 && frame.payload[1].toInt() == 0 -> {
                        val value = frame.payload.copyOf()
                        val x = java.nio.ByteBuffer.wrap(value, 2, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int + logicalXShift
                        java.nio.ByteBuffer.wrap(value, 2, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(x)
                        frame.copy(payload = value)
                    }
                    else -> frame
                }
            },
            afterOutgoing = { frames ->
                for (frame in frames) {
                    if (frame.commandSet == 0x14 && frame.commandId in listOf(3, 4)) bedEffects++
                    if ((frame.commandSet == 1 && frame.commandId in listOf(0x34, 0x35)) ||
                        (frame.commandSet == 0x10 && frame.commandId in listOf(2, 5, 9)) ||
                        (frame.commandSet == 0x14 && frame.commandId in listOf(3, 4))) { effects++; effectSent.complete(Unit) }
                }
            },
            onIncoming = { frame ->
                if (suppressControllerReports && ControllerStateReports.matches(frame)) return@InterceptingTransport emptyList()
                val coordinates = frame.commandSet == 1 && frame.commandId in listOf(0x30, 0x33)
                val out = if (coordinates) frame.copy(payload = frame.payload.copyOf().also { value ->
                    val x = java.nio.ByteBuffer.wrap(value, 6, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int - logicalXShift
                    java.nio.ByteBuffer.wrap(value, 6, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(x)
                    java.nio.ByteBuffer.wrap(value, 22, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(originXShift)
                    if (inactiveAxisClamp && moves == 0)
                        java.nio.ByteBuffer.wrap(value, 11, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(500000)
                    if (malformedOrigin) value[26] = 0 // Duplicate X, missing Y origin.
                    if (changedFrameAfterMove && moves > 0) value[3] = 0
                }) else frame
                listOf(out)
            },
        )
        val session = MaintenanceSession(scope, { transport })
        suspend fun close() {
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun unresolvedNativeRecoveryBlocksIdleEffectsWithoutAnAppFile() = runBlocking {
        val f = Fixture(recovery = SimulatedRecoveryRecord(dev.snapmaker.reloaded.job.StartJob("a".repeat(32), "old.gcode", 0), 10))
        try {
            rejects { f.session.connect() }
            rejects { f.session.home() }
            rejects { f.session.setTemperature(Extruder.LEFT, 200) }
            assertEquals(0, f.effects)
        } finally { f.close() }
    }

    @Test fun observedPowerAndUnknownBansBlockEffectsButAllowZeroCooldown() = runBlocking {
        withTimeout(20000) {
            for (restrictions in listOf(listOf(0), listOf(31))) {
                val fixture = Fixture()
                try {
                    fixture.session.connect()
                    val fault = MachineFault(0, 13, 1)
                    fixture.peer.reportFault(FaultNotification.Raised(fault, restrictions))
                    fixture.session.state.first { it.faults?.restrictions == restrictions }
                    rejects { fixture.session.home() }
                    rejects { fixture.session.jog(MotionAxis.X, FixedPoint(1000)) }
                    rejects { fixture.session.parkToolheadAndBed() }
                    rejects { fixture.session.selectNozzle(Extruder.RIGHT) }
                    rejects { fixture.session.setTemperature(Extruder.LEFT, 200) }
                    rejects { fixture.session.setBedTemperature(60) }
                    assertEquals(0, fixture.effects)
                    fixture.session.setTemperature(Extruder.LEFT, 0)
                    fixture.session.setBedTemperature(0)
                    assertEquals(2, fixture.effects)
                    assertEquals(0.0, fixture.session.state.value.fdm!!.extruders.first().targetTemperature, 0.0)
                    assertTrue(fixture.session.state.value.bed!!.zones.all { it.targetTemperature == 0 })
                    fixture.session.close()
                    assertNull(fixture.session.state.value.faults)
                } finally { fixture.close() }
            }
        }
    }

    @Test fun toolheadPowerBanRejectsThermallyReadyExtrusionBeforeWrite() = runBlocking {
        withTimeout(10000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                fixture.session.setTemperature(Extruder.LEFT, 200)
                fixture.peer.simulateNozzleTemperature(0, 200.0)
                fixture.session.refresh()
                val effects = fixture.effects
                fixture.peer.reportFault(FaultNotification.Raised(MachineFault(0, 13, 1), listOf(1)))
                fixture.session.state.first { it.faults?.restrictions == listOf(1) }
                rejects { fixture.session.load(Extruder.LEFT) }
                rejects { fixture.session.unload(Extruder.LEFT) }
                assertEquals(effects, fixture.effects)
            } finally { fixture.close() }
        }
    }

    @Test fun jogUsesSignedStockStepsAndPublishesFreshXYZReadback() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                val initial = fixture.session.state.value.coordinates!!.coordinates
                for ((axis, steps) in listOf(MotionAxis.X to listOf(100, 1000, 10000, 100000),
                    MotionAxis.Y to listOf(1000), MotionAxis.Z to listOf(1000))) {
                    var expected = FixedPoint.fromUnits(initial.single { it.axis == axis.wireValue }.value).milliunits
                    for (step in steps + steps.map { -it }) {
                        fixture.session.jog(axis, FixedPoint(step))
                        expected += step
                        val actual = fixture.session.state.value.coordinates!!.coordinates.single { it.axis == axis.wireValue }
                        assertEquals(expected, FixedPoint.fromUnits(actual.value).milliunits)
                        assertEquals(0, fixture.session.state.value.lastResult)
                        assertNull(fixture.session.state.value.error)
                    }
                }
                assertEquals(initial, fixture.session.state.value.coordinates!!.coordinates)
                assertEquals(12, fixture.moves)
            } finally { fixture.close() }
        }
    }

    @Test fun jogPublishesClampOnInactiveAxisWhenNativeLimitsChange() = runBlocking {
        withTimeout(6000) {
            val fixture = Fixture()
            try {
                fixture.inactiveAxisClamp = true
                fixture.session.connect()
                assertEquals(500.0, fixture.session.state.value.coordinates!!.coordinates.single { it.axis == 1 }.value, 0.0)
                fixture.session.jog(MotionAxis.X, FixedPoint(1000))
                assertEquals(1, fixture.moves)
                assertEquals(407.0, fixture.session.state.value.coordinates!!.coordinates.single { it.axis == 1 }.value, 0.0)
                assertNull(fixture.session.state.value.error)
            } finally { fixture.close() }
        }
    }

    @Test fun jogRejectsInvalidStepsBeforeWriting() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                rejects { fixture.session.jog(MotionAxis.A, FixedPoint(1000)) }
                rejects { fixture.session.jog(MotionAxis.X, FixedPoint(500)) }
                assertEquals(0, fixture.moves)
                assertFalse(fixture.effectSent.isCompleted)
            } finally { fixture.close() }
        }
    }

    @Test fun jogRequiresFreshHoming() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                fixture.peer.simulateHomed(false)
                rejects { fixture.session.jog(MotionAxis.X, FixedPoint(1000)) }
                assertEquals(0, fixture.moves)
                assertNotNull(fixture.session.state.value.error)
            } finally { fixture.close() }
        }
    }

    @Test fun clampedJogSucceedsAndPublishesActualReadback() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                repeat(3) { fixture.session.jog(MotionAxis.X, FixedPoint(100000)) }
                fixture.session.jog(MotionAxis.X, FixedPoint(100000))
                assertEquals(407.0, fixture.session.state.value.coordinates!!.coordinates.single { it.axis == 0 }.value, 0.0)
                assertNull(fixture.session.state.value.error)
                assertEquals(0, fixture.session.state.value.lastResult)
                assertEquals(4, fixture.moves)
            } finally { fixture.close() }
        }
    }

    @Test fun negativeLogicalCoordinatesUseReportedFrameWithoutAssumingZeroTravel() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture()
            try {
                fixture.logicalXShift = 50000
                fixture.originXShift = 5000
                fixture.session.connect()
                assertEquals(-7.5, fixture.session.state.value.coordinates!!.coordinates.single { it.axis == 0 }.value, 0.0)
                fixture.session.jog(MotionAxis.X, FixedPoint(-1000))
                assertEquals(-8.5, fixture.session.state.value.coordinates!!.coordinates.single { it.axis == 0 }.value, 0.0)
                assertNull(fixture.session.state.value.error)
                assertEquals(1, fixture.moves)
            } finally { fixture.close() }
        }
    }

    @Test fun malformedOriginsRejectBeforeDispatchAndChangedFrameRejectsAfterDispatch() = runBlocking {
        withTimeout(8000) {
            for (malformed in listOf(true, false)) {
                val fixture = Fixture()
                try {
                    fixture.session.connect()
                    fixture.malformedOrigin = malformed
                    fixture.changedFrameAfterMove = !malformed
                    rejects { fixture.session.jog(MotionAxis.X, FixedPoint(1000)) }
                    assertEquals(if (malformed) 0 else 1, fixture.moves)
                    assertNotNull(fixture.session.state.value.error)
                } finally { fixture.close() }
            }
        }
    }

    @Test fun missingJogCompletionOwnsOperationUntilCancellationOrClose() = runBlocking {
        withTimeout(8000) {
            for (close in listOf(false, true)) {
                val fixture = Fixture(JobScenario.MISSING_COMPLETION)
                try {
                    fixture.session.connect()
                    val initial = fixture.session.state.value.coordinates
                    val pending = launch {
                        try {
                            fixture.session.jog(MotionAxis.X, FixedPoint(1000))
                            fail("Missing completion must not succeed")
                        } catch (_: CancellationException) {
                            // Explicit cancellation or close aborts the owned operation.
                        } catch (failure: IllegalStateException) {
                            if (!close) throw failure
                            fixture.session.state.first { !it.connected }
                        }
                    }
                    fixture.effectSent.await()
                    rejects { fixture.session.jog(MotionAxis.Y, FixedPoint(1000)) }
                    rejects { fixture.session.refresh() }
                    assertTrue(fixture.session.state.value.busy)
                    assertFalse(pending.isCompleted)
                    assertEquals(initial, fixture.session.state.value.coordinates)
                    assertEquals(1, fixture.moves)
                    if (close) fixture.session.close() else pending.cancelAndJoin()
                    pending.join()
                    assertFalse(fixture.session.state.value.connected)
                    assertFalse(fixture.session.state.value.busy)
                    assertNull(fixture.session.state.value.coordinates)
                    assertNotNull(fixture.session.state.value.error)
                } finally { fixture.close() }
            }
        }
    }

    @Test fun homeSelectHeatLoadAndUnloadRequireExplicitTemperatureFeedback() = runBlocking {
        withTimeout(10000) {
            val fixture = Fixture()
            try {
                fixture.peer.simulateHomed(false)
                fixture.session.connect()
                rejects { fixture.session.selectNozzle(Extruder.RIGHT) }
                assertFalse(fixture.effectSent.isCompleted)
                fixture.session.home()
                assertTrue(fixture.session.state.value.coordinates!!.homed)
                fixture.session.selectNozzle(Extruder.RIGHT)
                assertEquals(1, fixture.session.state.value.fdm!!.extruders.single { it.activeStatus == 1 }.index)
                fixture.session.setTemperature(Extruder.RIGHT, 200)
                rejects { fixture.session.load(Extruder.RIGHT) }
                assertEquals(0, fixture.peer.state.value.extrusionReports)
                fixture.peer.simulateNozzleTemperature(1, 200.0)
                // Live reports must update readiness without an explicit Refresh or action query.
                fixture.session.state.first { it.fdm?.extruders?.singleOrNull { nozzle -> nozzle.index == 1 }?.currentTemperature == 200.0 }
                fixture.session.load(Extruder.RIGHT)
                fixture.session.unload(Extruder.RIGHT)
                assertEquals(2, fixture.peer.state.value.extrusionReports)
                assertEquals(0, fixture.session.state.value.lastResult)
                assertNull(fixture.session.state.value.error)
                fixture.peer.close()
                fixture.session.state.first { !it.connected }
                assertNotNull(fixture.session.state.value.error)
                assertNull(fixture.session.state.value.fdm)
                assertNull(fixture.session.state.value.bed)
            } finally { fixture.close() }
        }
    }

    @Test fun failedHomeDoesNotEnableSwitchingAndNativeBusyRejectionIsVisible() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture()
            try {
                fixture.peer.simulateHomed(false)
                fixture.peer.simulateHomeResult(2)
                fixture.session.connect()
                rejects { fixture.session.home() }
                assertEquals(2, fixture.session.state.value.lastResult)
                assertFalse(fixture.session.state.value.coordinates!!.homed)
                rejects { fixture.session.selectNozzle(Extruder.RIGHT) }
                fixture.peer.simulateMotionBlocked(true)
                rejects { fixture.session.home() }
                assertEquals(17, fixture.session.state.value.lastResult)
            } finally { fixture.close() }
        }
    }

    @Test fun controlExitClearsAllInstalledHeatersAndPreservesBedMode() = runBlocking {
        for (head in listOf(0, 13)) {
            val f = Fixture(toolheadId = head)
            try {
                f.session.connect()
                if (head == 13) f.session.setTemperature(Extruder.RIGHT, 210)
                f.session.setBedMode(BedHeatMode.GLOBAL)
                f.session.setBedTemperature(60)
                val before = f.effects
                f.session.coolIdleHeaters()
                assertEquals(before + (if (head == 13) 3 else 2), f.effects)
                assertTrue(f.session.state.value.fdm!!.extruders.all { it.targetTemperature == 0.0 })
                assertBed(f, BedHeatMode.GLOBAL.wireValue, 0, 0)
            } finally { f.close() }
        }
    }

    @Test fun pausedUnknownAndQueuedIdleReportsRejectEffects() = runBlocking {
        withTimeout(8000) {
            for ((mode, queued) in listOf(4 to false, 255 to false, 0 to true)) {
                val fixture = Fixture()
                try {
                    fixture.session.connect()
                    fixture.peer.simulateControllerState(mode, queued)
                    fixture.session.coolIdleHeaters()
                    rejects { fixture.session.setTemperature(Extruder.LEFT, 200) }
                    rejects { fixture.session.setBedTemperature(60) }
                    rejects { fixture.session.jog(MotionAxis.X, FixedPoint(1000)) }
                    assertFalse(fixture.effectSent.isCompleted)
                    assertEquals(200.0, fixture.session.state.value.fdm!!.extruders[0].targetTemperature, 0.0)
                } finally { fixture.close() }
            }
        }
    }

    @Test fun idleBedModesCoupleTargetsAndTemperatureIncludingStopRetainsMode() = runBlocking {
        withTimeout(10000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                fixture.session.setBedMode(BedHeatMode.CENTER)
                fixture.session.setBedTemperature(110)
                assertBed(fixture, 0, 110, 0)
                fixture.session.setBedMode(BedHeatMode.GLOBAL)
                assertBed(fixture, 1, 80, 80)
                fixture.session.setBedMode(BedHeatMode.CENTER)
                assertBed(fixture, 0, 80, 0)
                fixture.session.setBedTemperature(60)
                assertBed(fixture, 0, 60, 0)
                fixture.session.setBedTemperature(0)
                assertBed(fixture, 0, 0, 0)
                fixture.session.setBedMode(BedHeatMode.GLOBAL)
                fixture.session.setBedTemperature(60)
                assertBed(fixture, 1, 60, 60)
                fixture.session.setBedTemperature(0)
                assertBed(fixture, 1, 0, 0)
                fixture.peer.simulateBedTemperature(0, 42.0)
                fixture.session.state.first { it.bed?.zones?.singleOrNull { zone -> zone.index == 0 }?.currentTemperature == 42.0 }
                assertBed(fixture, 1, 0, 0)
            } finally { fixture.close() }
        }
    }

    @Test fun wholeBedOverLimitIsRejectedBeforeSending() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                rejects { fixture.session.setBedTemperature(111) }
                assertEquals(0, fixture.bedEffects)
                fixture.session.setBedMode(BedHeatMode.GLOBAL)
                val previous = fixture.session.state.value.bed
                val effects = fixture.bedEffects
                rejects { fixture.session.setBedTemperature(81) }
                assertEquals(effects, fixture.bedEffects)
                assertEquals(previous, fixture.session.state.value.bed)
                assertNull(fixture.session.state.value.lastResult)
            } finally { fixture.close() }
        }
    }

    private fun assertBed(fixture: Fixture, mode: Int, center: Int, outer: Int) {
        val bed = fixture.session.state.value.bed!!
        assertEquals(mode, bed.workMode)
        assertEquals(center, bed.zones.single { it.index == 0 }.targetTemperature)
        assertEquals(outer, bed.zones.single { it.index == 1 }.targetTemperature)
    }

    @Test fun singleToolheadRejectsRightNozzleAndOverLimitTemperature() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture(toolheadId = 0)
            try {
                fixture.session.connect()
                rejects { fixture.session.selectNozzle(Extruder.RIGHT) }
                rejects { fixture.session.setTemperature(Extruder.RIGHT, 200) }
                rejects { fixture.session.setTemperature(Extruder.LEFT, 300) }
                assertFalse(fixture.effectSent.isCompleted)
                fixture.session.setTemperature(Extruder.LEFT, 200)
                fixture.peer.simulateNozzleTemperature(0, 200.0)
                fixture.session.load(Extruder.LEFT)
                assertEquals(1, fixture.peer.state.value.extrusionReports)
            } finally { fixture.close() }
        }
    }

    @Test fun missingCompletionRetainsOwnershipAndCancellationDisconnectsWithUnknownOutcome() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture(JobScenario.MISSING_COMPLETION)
            try {
                fixture.session.connect()
                val pending = launch { fixture.session.selectNozzle(Extruder.RIGHT) }
                fixture.effectSent.await()
                assertTrue(fixture.session.state.value.busy)
                rejects { fixture.session.home() }
                rejects { fixture.session.refresh() }
                fixture.peer.reportControllerState()
                assertTrue(fixture.session.state.value.busy)
                assertFalse(pending.isCompleted)
                pending.cancelAndJoin()
                assertFalse(fixture.session.state.value.connected)
                assertFalse(fixture.session.state.value.busy)
                assertNotNull(fixture.session.state.value.error)
                assertNull(fixture.session.state.value.fdm)
            } finally { fixture.close() }
        }
    }

    @Test fun closeAbortsPendingCompletionInsteadOfWaitingForIt() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture(JobScenario.MISSING_COMPLETION)
            try {
                fixture.session.connect()
                val pending = launch { fixture.session.home() }
                fixture.effectSent.await()
                fixture.session.close()
                pending.join()
                assertFalse(fixture.session.state.value.connected)
                assertNotNull(fixture.session.state.value.error)
            } finally { fixture.close() }
        }
    }

    @Test fun lossBeforeFirstStateReportReleasesFreshnessWait() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture()
            try {
                fixture.suppressControllerReports = true
                fixture.session.connect()
                assertNull(fixture.session.state.value.controller)
                fixture.peer.simulateHomed(false)
                val pending = async { runCatching { fixture.session.home() } }
                // A changed coordinate readback proves preflight finished before losing the link.
                fixture.session.state.first { it.busy && it.coordinates?.homed == false }
                fixture.peer.close()
                assertTrue(pending.await().isFailure)
                assertFalse(fixture.effectSent.isCompleted)
                assertFalse(fixture.session.state.value.connected)
            } finally { fixture.close() }
        }
    }
}
