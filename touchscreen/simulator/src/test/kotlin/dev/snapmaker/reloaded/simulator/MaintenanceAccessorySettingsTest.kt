package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.MaintenanceSession
import dev.snapmaker.reloaded.controller.AccessoryWorkType
import dev.snapmaker.reloaded.controller.PurifierGear
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class MaintenanceAccessorySettingsTest {
    private class Fixture(scenario: JobScenario = JobScenario.FDM_WITH_ACCESSORIES) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(scenario, subscriptionScope = reportScope)
        val requests = java.util.concurrent.CopyOnWriteArrayList<SacpFrame>()
        var changeInventory: ((List<ModuleInfo>) -> List<ModuleInfo>)? = null
        var power = true
        var rejectWrite = false
        var failedReadback = false
        var malformedReadback = false
        var wrongReadback = false
        var queriedDelay: Int? = null
        private val transport = InterceptingTransport(
            peer = peer,
            onOutgoing = { frame ->
                requests.add(frame)
                val effect = frame.commandSet == 0x15 && frame.commandId == 3 ||
                    frame.commandSet == 0x17 && frame.commandId in listOf(2, 3, 4, 6)
                if (effect && rejectWrite) frame.copy(payload = frame.payload.copyOf().also { it[0] = 99 }) else frame
            },
            onIncoming = { frame ->
                var response = frame
                if (frame.attribute == 1) {
                    if (frame.commandSet == 1 && frame.commandId == 0x20 && changeInventory != null) {
                        val modules = changeInventory!!.invoke(ReadOnlyCommands.modules().decodeResponse(frame.payload))
                        response = frame.copy(payload = payload {
                            u8(0); u8(modules.size)
                            modules.forEach { module ->
                                u8(module.key); u16(module.deviceId); u8(module.subIndex); u8(module.status)
                                u32(module.serialNumber); u8(module.hardwareVersion); string(module.firmwareVersion)
                            }
                        })
                    }
                    if (frame.commandSet == 0x17 && frame.commandId == 1 && !power) {
                        response = frame.copy(payload = frame.payload.copyOf().also { it[3] = 0 })
                    }
                    if (frame.commandSet == 0x17 && frame.commandId == 7) {
                        response = frame.copy(payload = when {
                            failedReadback -> byteArrayOf(6)
                            malformedReadback -> byteArrayOf(0, 1)
                            wrongReadback -> payload { u8(0); u16(123) }
                            queriedDelay != null -> payload { u8(0); u16(queriedDelay!!) }
                            else -> frame.payload
                        })
                    }
                }
                listOf(response)
            },
        )
        val session = MaintenanceSession(scope, { transport })
        fun writes() = requests.filter { it.commandSet == 0x15 && it.commandId == 3 ||
            it.commandSet == 0x17 && it.commandId in listOf(2, 3, 4, 6) }
        suspend fun close() {
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun idleBlowerWaitsForFeedbackAndRechecksPowerBeforeDispatch() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.session.connect()
                f.session.refreshAccessorySettings()
                f.session.setPurifierEnabled(false)
                assertFalse(f.session.state.value.accessories!!.purifier!!.fanWorking)
                for (gear in listOf(PurifierGear.HIGH, PurifierGear.LOW, PurifierGear.MEDIUM)) {
                    f.session.setPurifierGear(gear)
                    assertEquals(gear.wireValue, f.session.state.value.accessories!!.purifier!!.fanGear)
                }
                f.session.setPurifierEnabled(true)
                assertTrue(f.session.state.value.accessories!!.purifier!!.fanWorking)
                f.power = false
                rejects { f.session.setPurifierGear(PurifierGear.HIGH) }
                val rejection = f.session.state.value.error
                assertNotNull(rejection)
                f.session.pollControl(7)
                assertFalse(f.session.state.value.accessories!!.purifier!!.externalPower)
                f.power = true
                f.session.pollControl(7)
                assertTrue(f.session.state.value.accessories!!.purifier!!.externalPower)
                assertEquals(rejection, f.session.state.value.error)
                assertEquals(listOf(3, 2, 2, 2, 3), f.writes().map { it.commandId })
            } finally { f.close() }
        }
    }

    @Test fun discoveryRemovesAndRestoresBedWithoutAnOutputCommand() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.session.connect()
                assertNotNull(f.session.state.value.bed)
                f.changeInventory = { modules -> modules.filterNot { it.deviceId == 515 } }
                f.session.pollControl(null)
                assertNull(f.session.state.value.bed)
                assertFalse(f.session.state.value.modules.any { it.deviceId == 515 })
                f.changeInventory = null
                f.session.pollControl(null)
                assertNotNull(f.session.state.value.bed)
                assertTrue(f.session.state.value.modules.any { it.deviceId == 515 })
                assertTrue(f.writes().isEmpty())
            } finally { f.close() }
        }
    }

    @Test fun detachedPurifierDoesNotHideEnclosureAndDoorChecksAreIndependent() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.session.connect()
                f.changeInventory = { modules -> modules.map { if (it.deviceId == 7) it.copy(status = 5) else it } }
                f.session.refreshAccessorySettings()
                assertNull(f.session.state.value.accessories!!.purifier)
                f.session.setEnclosureDoorDetection(AccessoryWorkType.CNC, true)
                val before = f.writes().size
                rejects { f.session.setEnclosureDoorDetection(AccessoryWorkType.LASER, false) }
                assertEquals(before, f.writes().size)
                f.session.refreshAccessorySettings()
                assertEquals(listOf(false, true, true), f.session.state.value.accessories!!.enclosure!!.doorChecks.map { it.enabled })
                f.changeInventory = null
                f.session.pollControl(null)
                assertNotNull(f.session.state.value.accessories!!.purifier)
            } finally { f.close() }
        }
    }

    @Test fun enclosureLightAndFanRequireTheObservedModuleAndConfirmReadback() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.session.connect()
                rejects { f.session.setEnclosureLight(false) }
                f.session.refreshAccessorySettings()
                val detection = f.session.state.value.accessories!!.enclosure!!.doorChecks
                f.session.setEnclosureLight(false)
                assertEquals(0, f.session.state.value.accessories!!.enclosure!!.lightLevel)
                f.session.setEnclosureFan(false)
                assertEquals(0, f.session.state.value.accessories!!.enclosure!!.fanSpeed)
                f.session.setEnclosureLight(true)
                f.session.setEnclosureFan(true)
                val current = f.session.state.value.accessories!!.enclosure!!
                assertEquals(100, current.lightLevel)
                assertEquals(100, current.fanSpeed)
                assertEquals(detection, current.doorChecks)
                val writes = f.requests.count { it.commandSet == 0x15 && it.commandId in listOf(2, 4) }
                f.changeInventory = { modules -> modules.filterNot { it.deviceId == 16 } }
                rejects { f.session.setEnclosureLight(false) }
                assertEquals(writes, f.requests.count { it.commandSet == 0x15 && it.commandId in listOf(2, 4) })
            } finally { f.close() }
        }
    }

    @Test fun refreshLoadsNativeDefaultsOnlyWhenExplicitlyRequestedAndDisconnectClearsThem() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.session.connect()
                assertNull(f.session.state.value.accessories)
                f.session.refreshAccessorySettings()
                val settings = f.session.state.value.accessories!!
                assertEquals(listOf(false, true, false), settings.enclosure!!.doorChecks.map { it.enabled })
                assertEquals(false, settings.purifierAutoStart)
                assertEquals(0, settings.purifierStopDelaySeconds)
                val queries = f.requests.count { it.commandSet in listOf(0x15, 0x17) }
                f.session.setTemperature(Extruder.LEFT, 0)
                f.session.refresh()
                assertEquals(queries, f.requests.count { it.commandSet in listOf(0x15, 0x17) })
                f.peer.close()
                f.session.state.first { !it.connected }
                assertNull(f.session.state.value.accessories)
            } finally { f.close() }
        }
    }

    @Test fun absoluteFdmWritesRetainExactDelayAndDoNotChangeBlowerOrOtherWorkTypes() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.session.connect(); f.session.refreshAccessorySettings()
                val blower = f.session.state.value.accessories!!.purifier
                f.session.setEnclosureDoorDetection(AccessoryWorkType.FDM, true)
                assertEquals(listOf(true, true, false), f.session.state.value.accessories!!.enclosure!!.doorChecks.map { it.enabled })
                f.session.setPurifierAutoStart(true)
                assertEquals(true, f.session.state.value.accessories!!.purifierAutoStart)
                for (seconds in listOf(480, 65535, 0)) {
                    f.session.setPurifierStopDelay(seconds)
                    assertEquals(seconds, f.session.state.value.accessories!!.purifierStopDelaySeconds)
                    assertEquals(blower, f.session.state.value.accessories!!.purifier)
                }
                assertTrue(f.writes().all { it.payload[1].toInt() == 0 })
                assertEquals(listOf(480, 65535, 0), f.writes().filter { it.commandId == 6 }.map {
                    (it.payload[2].toInt() and 255) or ((it.payload[3].toInt() and 255) shl 8)
                })
                val automation = f.session.state.value.accessories!!.automation
                assertTrue(automation.getValue(AccessoryWorkType.LASER).autoStart)
                assertEquals(300, automation.getValue(AccessoryWorkType.LASER).stopDelaySeconds)
                assertFalse(automation.getValue(AccessoryWorkType.CNC).autoStart)
                assertEquals(0, automation.getValue(AccessoryWorkType.CNC).stopDelaySeconds)
                f.session.setPurifierAutoStart(false, AccessoryWorkType.LASER)
                f.session.setPurifierStopDelay(480, AccessoryWorkType.CNC)
                assertEquals(automation.getValue(AccessoryWorkType.FDM), f.session.state.value.accessories!!.automation.getValue(AccessoryWorkType.FDM))
                f.queriedDelay = 137
                f.session.refreshAccessorySettings()
                assertEquals(137, f.session.state.value.accessories!!.purifierStopDelaySeconds)
            } finally { f.close() }
        }
    }

    @Test fun absentModulesRemainDistinctFromFailedQueryAndDoNotBlockNozzleMaintenance() = runBlocking {
        withTimeout(10000) {
            val f = Fixture(JobScenario.NORMAL)
            try {
                f.session.connect(); f.session.refreshAccessorySettings()
                val settings = f.session.state.value.accessories!!
                assertNull(settings.enclosure); assertNull(settings.purifier)
                assertNull(settings.purifierAutoStart); assertNull(settings.purifierStopDelaySeconds)
                rejects { f.session.setPurifierAutoStart(true) }
                assertNull(f.session.state.value.accessories)
                assertTrue(f.writes().isEmpty())
                f.session.setTemperature(Extruder.LEFT, 0)
                assertNull(f.session.state.value.error)
            } finally { f.close() }
        }
    }

    @Test fun changedOfflineAndAmbiguousModuleInventoriesRejectBeforeWrite() = runBlocking {
        withTimeout(15000) {
            for (change in listOf<(List<ModuleInfo>) -> List<ModuleInfo>>(
                { modules -> modules.map { if (it.deviceId == 7) it.copy(serialNumber = 999) else it } },
                { modules -> modules.map { if (it.deviceId == 7) it.copy(status = 5) else it } },
                { modules -> modules + modules.single { it.deviceId == 7 }.copy(key = 11) },
                { modules -> modules.map { if (it.deviceId == 13) it.copy(deviceId = 20) else it } })) {
                val f = Fixture()
                try {
                    f.session.connect(); f.session.refreshAccessorySettings()
                    f.changeInventory = change
                    rejects { f.session.setPurifierAutoStart(true) }
                    assertTrue(f.writes().isEmpty()); assertNull(f.session.state.value.accessories)
                } finally { f.close() }
            }
        }
    }

    @Test fun freshNonIdleOrQueuedReportsRejectSettingsBeforeDispatch() = runBlocking {
        withTimeout(15000) {
            for ((mode, queued) in listOf(4 to false, 255 to false, 0 to true)) {
                val f = Fixture()
                try {
                    f.session.connect(); f.session.refreshAccessorySettings()
                    f.peer.simulateControllerState(mode, queued)
                    rejects { f.session.setEnclosureDoorDetection(AccessoryWorkType.FDM, true) }
                    assertTrue(f.writes().isEmpty()); assertNull(f.session.state.value.accessories)
                } finally { f.close() }
            }
        }
    }

    @Test fun movementHeatingAndUnknownRestrictionsDoNotInventSettingsBans() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.session.connect(); f.session.refreshAccessorySettings()
                val restrictions = listOf(0, 1, 2, 31)
                f.peer.reportFault(FaultNotification.Raised(MachineFault(0, 13, 1), restrictions))
                f.session.state.first { it.faults?.restrictions == restrictions }
                f.session.setEnclosureDoorDetection(AccessoryWorkType.FDM, true)
                f.session.setPurifierAutoStart(true)
                f.session.setPurifierStopDelay(0)
                assertEquals(3, f.writes().size)
            } finally { f.close() }
        }
    }

    @Test fun ackFailuresRejectedMalformedAndMismatchedReadbacksClearConfirmation() = runBlocking {
        withTimeout(15000) {
            for (failure in 0..3) {
                val f = Fixture()
                try {
                    f.session.connect(); f.session.refreshAccessorySettings()
                    when (failure) {
                        0 -> f.rejectWrite = true
                        1 -> f.failedReadback = true
                        2 -> f.malformedReadback = true
                        3 -> f.wrongReadback = true
                    }
                    rejects { f.session.setPurifierStopDelay(480) }
                    assertEquals(1, f.writes().size)
                    assertNull(f.session.state.value.accessories)
                    assertNotNull(f.session.state.value.error)
                    f.session.setTemperature(Extruder.LEFT, 0)
                    assertNull(f.session.state.value.error)
                } finally { f.close() }
            }
        }
    }
}
