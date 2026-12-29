package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException
import org.junit.Assert.*
import org.junit.Test

class AutoBedProbeProgressTest {
    @Test fun spiralCoordinatesAreNotCompletionCountsAndDuplicatesDoNotAdvanceCoverage() {
        val progress = AutoBedProbeProgress(3)
        val route = listOf(1, 2, 3, 6, 9, 8, 7, 4, 5)
        assertEquals(route, BedCalibrationGrid(3).pointsInOrder)
        route.forEachIndexed { index, point ->
            val report = CalibrationCommands.decodeBedProbeProgress(byteArrayOf(0, point.toByte(), 0))
            val location = progress.observe(report)
            assertEquals(index + 1, location.spiralOrdinal)
            assertEquals((point - 1) % 3, location.column)
            assertEquals((point - 1) / 3, location.row)
            assertEquals(location, progress.observe(report))
            assertEquals(index + 1, progress.reportedPoints)
            assertEquals(index == route.lastIndex, progress.allPointsReported)
        }
    }

    @Test fun nominalMeshPositionsUseSourceSpansAndRowMajorAxes() {
        val dual = BedCalibrationGrid(3)
        val (lastX, lastY) = dual.nominalPosition(9, 13)
        assertEquals(349.091, lastX, 0.000001)
        assertEquals(350.305, lastY, 0.000001)
        val (centerX, centerY) = dual.nominalPosition(5, 13)
        assertEquals(199.294, centerX, 0.000001)
        assertEquals(199.8555, centerY, 0.000001)
        val (singleX, singleY) = BedCalibrationGrid(5).nominalPosition(25, 0)
        assertEquals(349.6, singleX, 0.000001)
        assertEquals(342.6, singleY, 0.000001)
    }

    @Test fun finalCoordinateAloneAndInvalidReportsCannotProveFullCoverage() {
        val progress = AutoBedProbeProgress(3)
        assertEquals(9, progress.observe(BedProbeProgress(0, 5, 0)).spiralOrdinal)
        assertEquals(setOf(5), progress.reportedPointIds)
        assertFalse(progress.allPointsReported)
        for (invalid in listOf(BedProbeProgress(1, 1, 0), BedProbeProgress(0, 0, 0),
            BedProbeProgress(0, 10, 0), BedProbeProgress(0, 1, 1))) {
            assertThrows(ProtocolException::class.java) { progress.observe(invalid) }
            assertEquals(1, progress.reportedPoints)
        }
        assertThrows(IllegalArgumentException::class.java) { AutoBedProbeProgress(1) }
        assertThrows(IllegalArgumentException::class.java) { AutoBedProbeProgress(12) }
        // Final spiral cells for an even inner ring and nested odd grids.
        for ((grid, last) in listOf(4 to 10, 5 to 13, 11 to 61)) {
            assertEquals(grid * grid, AutoBedProbeProgress(grid).observe(BedProbeProgress(0, last, 0)).spiralOrdinal)
        }
        // Even and odd supported dimensions must map every coordinate to one ordinal.
        for (grid in listOf(2, 3, 4, 11)) {
            val mesh = BedCalibrationGrid(grid)
            assertEquals((1..mesh.totalPoints).toList(), mesh.pointsInOrder.sorted())
            mesh.pointsInOrder.forEachIndexed { index, point ->
                assertEquals(index + 1, mesh.location(point).spiralOrdinal)
            }
            assertThrows(IllegalArgumentException::class.java) { mesh.location(0) }
            assertThrows(IllegalArgumentException::class.java) { mesh.location(mesh.totalPoints + 1) }
            val tracker = AutoBedProbeProgress(grid)
            val order = (1..tracker.totalPoints).map { tracker.observe(BedProbeProgress(0, it, 0)).spiralOrdinal }
            assertEquals((1..tracker.totalPoints).toList(), order.sorted())
            assertTrue(tracker.allPointsReported)
        }
    }
}
