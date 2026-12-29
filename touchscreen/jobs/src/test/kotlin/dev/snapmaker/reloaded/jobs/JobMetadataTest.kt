package dev.snapmaker.reloaded.jobs

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class JobMetadataTest {
    @Test fun streamedThumbnailOffsetsAndOrcaMetadataSurviveMotionParsing() {
        val path = Files.createTempFile("artisan-metadata", ".gcode")
        try {
            val encoded = "A".repeat(100_000)
            Files.writeString(path, ";header_type: 3dp\r\n;machine: A400\n;thumbnail: data:image/png;base64,$encoded\r\n" +
                "M104 S250\n; total layer number: 111\n; total filament used [g] = 18.51\n" +
                "; estimated printing time (normal mode) = 1h 2m 3s\n; layer_height = 0.2\n" +
                "; Extruder 0 Nozzle Size: 0.4\r\n; Extruder 1 Nozzle Size: 0.6\n" +
                "; Extruder 0 Retraction Distance: 0\n; Extruder 1 Retraction Distance: 2.5\n" +
                "M207 S12\n; nozzle_0_diameter: 0.8\n; Extruder 1 Switch Retraction Distance: 14\n; Lines: 4321\n")
            val metadata = JobMetadataReader.read(path)
            assertEquals("A400", metadata.machine)
            assertEquals(3723L, metadata.estimatedSeconds)
            assertEquals(111L, metadata.layers)
            assertEquals(4321L, metadata.declaredLines)
            assertEquals(18.51, metadata.materialGrams!!, 0.0)
            assertEquals(0.4, metadata.nozzle0DiameterMm!!, 0.0)
            assertEquals(0.6, metadata.nozzle1DiameterMm!!, 0.0)
            assertEquals(0.0, metadata.extruder0RetractionMm!!, 0.0)
            assertEquals(2.5, metadata.extruder1RetractionMm!!, 0.0)
            val thumbnail = requireNotNull(metadata.thumbnail)
            val original = Files.readAllBytes(path)
            assertEquals(encoded, original.copyOfRange(thumbnail.offset.toInt(), (thumbnail.offset + thumbnail.length).toInt()).toString(Charsets.US_ASCII))
        } finally { Files.delete(path) }
    }

    @Test fun stockLaserDiameterDoesNotImplyRotation() {
        val data = readMetadata(";Header Start\n;header_type: laser\n;tool_head: 40W Laser Module\n;file_total_lines: 44\n" +
            ";is_rotate: false\n;diameter: 40\n;min_x(mm): -50\n;max_x(mm): 50\n;min_b(mm): 0\n;max_b(mm): 0\n" +
            ";work_speed(mm/minute): 700\n;power(%): 30\n;Header End")
        assertTrue(data.matchesWorkType(WorkType.LASER))
        assertFalse(data.matchesWorkType(WorkType.CNC))
        assertEquals(false, data.isRotate)
        assertEquals(40.0, data.diameterMm)
        assertEquals(-50.0..50.0, data.xBounds)
        assertEquals(0.0..0.0, data.bBounds)
        assertEquals(700.0, data.workSpeedMmMin)
        assertEquals(30.0, data.powerPercent)
        assertEquals(44L, data.declaredLines)
    }

    @Test fun invalidBoundsAndConflictingDeclarationsCannotConfirmAJob() {
        val header = ";header_type: cnc\n;is_rotate: true\n;min_b(mm): -180\n;max_b(mm): 180\n"
        val data = readMetadata(header + ";min_x(mm): 2\n;max_x(mm): 1\n;min_y(mm): NaN\n;max_y(mm): 0\n;min_z(mm): 1")
        assertTrue(data.matchesWorkType(WorkType.CNC))
        assertEquals(true, data.isRotate)
        assertEquals(-180.0..180.0, data.bBounds)
        assertNull(data.xBounds)
        assertNull(data.yBounds)
        assertNull(data.zBounds)
        for (conflict in listOf(";is_rotate: false", ";header_type: laser", ";tool_head: 20W Laser Module", ";min_b(mm): 0")) {
            assertFalse(readMetadata(header + conflict).matchesWorkType(WorkType.CNC))
        }
    }

    @Test fun filamentLengthsRespectDeclaredUnitsAndNeverUseExtrusionMoves() {
        assertEquals(2.375, readMetadata(";total filament used [mm] = 2375\n").materialMeters!!, 0.0)
        assertEquals(5.5, readMetadata(";material_length(m): 5.5\n").materialMeters!!, 0.0)
        assertNull(readMetadata(";filament used [m] = -1\nG1 E40\n").materialMeters)
    }

    @Test fun orcaFilamentUsageIncludesEveryNozzleAndPrefersExplicitTotals() {
        val right = readMetadata("; filament used [mm] = 0.00, 124.86\n; filament used [g] = 0.00, 0.38\n")
        assertEquals(0.12486, right.materialMeters!!, 1e-9)
        assertEquals(0.38, right.materialGrams!!, 1e-9)
        val both = "; filament used [mm] = 125, 750\n"
        assertEquals(0.875, readMetadata(both).materialMeters!!, 1e-9)
        assertEquals(1.0, readMetadata(both + "; total filament used [mm] = 1000\n").materialMeters!!, 1e-9)
        for (invalid in listOf("0, -1", "10, ", "NaN, 20", "20, invalid", "1e308, 1e308")) {
            assertNull(readMetadata("; filament used [mm] = $invalid\n").materialMeters)
        }
    }

    @Test fun stockFilamentAndThermalHeadersAreDescriptiveAndUtf8KeysAreDecoded() {
        val metadata = readMetadata("; Extruder 0 Material: PLA\n; Extruder 1 Material: PETG\n" +
            ";nozzle_temperature(°C): 215\n;build_plate_temperature(°C): 80\n;Extruder 1 Print Temperature: 230\n" +
            "M104 S280\nM140 S110\n")
        assertEquals("PLA", metadata.filament0)
        assertEquals("PETG", metadata.filament1)
        assertEquals(215.0, metadata.nozzle0TargetC!!, 0.0)
        assertEquals(230.0, metadata.nozzle1TargetC!!, 0.0)
        assertEquals(80.0, metadata.bedTargetC!!, 0.0)
        for (invalid in listOf("NaN", "Infinity", "-1", "invalid")) {
            val bad = readMetadata(";nozzle_temperature(°C): $invalid\n;build_plate_temperature(°C): $invalid\n;Extruder 1 Print Temperature: $invalid\n")
            assertNull(bad.nozzle0TargetC)
            assertNull(bad.nozzle1TargetC)
            assertNull(bad.bedTargetC)
        }
    }

    @Test fun absentOrInvalidDeclarationsStayUnknownAndCancellationPropagates() {
        val path = Files.createTempFile("artisan-metadata", ".gcode")
        try {
            Files.writeString(path, ";TIME: NaN\n;layer_height = -1\n;total layer number: invalid\n;estimated printing time (normal mode) = soon\nG28\n" +
                "M207 S12\n;nozzle_0_diameter: 0.8\n;Extruder 1 Switch Retraction Distance: 14\n")
            val metadata = JobMetadataReader.read(path)
            assertNull(metadata.estimatedSeconds)
            assertNull(metadata.layers)
            assertNull(metadata.declaredLines)
            assertNull(metadata.layerHeightMm)
            assertNull(metadata.nozzle0DiameterMm)
            assertNull(metadata.nozzle1DiameterMm)
            assertNull(metadata.extruder0RetractionMm)
            assertNull(metadata.extruder1RetractionMm)
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                JobMetadataReader.read(path) { throw java.util.concurrent.CancellationException() }
            }
        } finally { Files.delete(path) }
    }

    @Test fun invalidExtruderDeclarationsStayUnknownInsteadOfBecomingAdviceInputs() {
        val path = Files.createTempFile("artisan-metadata", ".gcode")
        try {
            for (invalid in listOf("invalid", "NaN", "Infinity", "-Infinity", "-1", "-0.5", "")) {
                Files.writeString(path, "; Extruder 0 Nozzle Size: $invalid\n; Extruder 1 Nozzle Size: $invalid\n" +
                    "; Extruder 0 Retraction Distance: $invalid\n; Extruder 1 Retraction Distance: $invalid\n; Lines: $invalid\n")
                val metadata = JobMetadataReader.read(path)
                assertNull("Nozzle 0: $invalid", metadata.nozzle0DiameterMm)
                assertNull("Nozzle 1: $invalid", metadata.nozzle1DiameterMm)
                assertNull("Retraction 0: $invalid", metadata.extruder0RetractionMm)
                assertNull("Retraction 1: $invalid", metadata.extruder1RetractionMm)
                assertNull("Line count: $invalid", metadata.declaredLines)
            }
        } finally { Files.delete(path) }
    }
    @Test fun identityRequiresExactHeaderMarkersAndRemainsIndependentOfDescriptiveToolhead() {
        val metadata = readMetadata("""
            ;tool_head: singleExtruderToolheadForSM2
            ;Header Start${' '}
            ;tool_head: dualExtruderToolheadForSM2
            ;Header End
            ; Header Start
            ;tool_head: levelOneLaserToolheadForSM2
            ;START_OF_HEADER
            ;tool_head: standardCNCToolheadForSM2
            ;END_OF_HEADER
            ;tool_head: dualExtruderToolheadForSM2
        """.trimIndent())
        assertEquals(1, metadata.declaredToolheadId)
        assertEquals("dualExtruderToolheadForSM2", metadata.toolhead)
        assertNull(readMetadata(";header_type: 3dp\n;tool_head: dualExtruderToolheadForSM2\n").declaredToolheadId)
        assertNull(readMetadata(";Header Start\n;tool_head: dualExtruderToolheadForArtisan\n;Header End\n").declaredToolheadId)
    }

    @Test fun identityAssignmentsKeepTheirOrderAcrossHeadersAndNoOpDeclarations() {
        val metadata = readMetadata("""
            ;Header Start
            ;tool_head: dualExtruderToolheadForSM2
            ;tool_head: unknown
            ;tool_head: null
            ;tool_head:
            ;tool_head
            ;tool_head: singleExtruderToolheadForOriginal
            ;tool_head: levelOneLaserToolheadForOriginal
            ;tool_head: levelTwoLaserToolheadForOriginal
            ;tool_head: standardCNCToolheadForOriginal
            ;Header End
            ;START_OF_HEADER
            ;tool_head: 40W Laser Module
            ;tool_head: unknown
            ;END_OF_HEADER
        """.trimIndent())
        assertEquals(20, metadata.declaredToolheadId)
        assertEquals(13, readMetadata(";Header Start\n;tool_head: dualExtruderToolheadForSM2\n;tool_head: standardCNCToolheadForOriginal\n;Header End").declaredToolheadId)
    }

    @Test fun positiveVersionDisablesLaterAssignmentsAcrossHeadersWithoutClearingEarlierIdentity() {
        val metadata = readMetadata("""
            ;Header Start
            ;tool_head: dualExtruderToolheadForSM2
            ;Version: 1
            ;tool_head: levelOneLaserToolheadForSM2
            ;Header End
            ;START_OF_HEADER
            ;Version: 0
            ;tool_head: standardCNCToolheadForSM2
            ;END_OF_HEADER
        """.trimIndent())
        assertEquals(13, metadata.declaredToolheadId)
        assertNull(readMetadata(";Header Start\n;Version: 1\n;tool_head: dualExtruderToolheadForSM2").declaredToolheadId)
        assertEquals(2, readMetadata(";Version: 1\n;Header Start\n;Version: -1\n;Version: null\n;tool_head: levelOneLaserToolheadForSM2").declaredToolheadId)
    }

    @Test fun identityTokenizerSkipsLeadingAsciiSpacesButPreservesTrailingSpacesAndColonTokens() {
        assertEquals(13, readMetadata(";Header Start\r\n;   tool_head:   dualExtruderToolheadForSM2:ignored\r\n;Header End\r\n").declaredToolheadId)
        for (line in listOf(";tool_head : dualExtruderToolheadForSM2", ";tool_head: dualExtruderToolheadForSM2 ",
            ";tool_head: DualExtruderToolheadForSM2", ";\ttool_head: dualExtruderToolheadForSM2",
            ";tool_head: \tdualExtruderToolheadForSM2", ";tool_head=dualExtruderToolheadForSM2")) {
            assertNull(line, readMetadata(";Header Start\n$line\n;Header End\n").declaredToolheadId)
        }
        assertNull(readMetadata(";Header Start\n;tool_head: dualExtruderToolheadForSM2\r").declaredToolheadId)
        assertEquals(13, readMetadata(";Header Start\n;tool_head: dualExtruderToolheadForSM2\n;Header End \n;tool_head: unknown").declaredToolheadId)
    }

    @Test fun malformedVersionLeavesIdentityUnknownAndLongCommentsDoNotDisruptHeaderState() {
        for (version in listOf("invalid", "1 ", "2147483648", "-2147483649", "")) {
            assertNull(version, readMetadata(";Header Start\n;tool_head: dualExtruderToolheadForSM2\n;Version: $version\n;tool_head: levelOneLaserToolheadForSM2\n").declaredToolheadId)
        }
        assertEquals(13, readMetadata(";Header Start\n;" + "A".repeat(100_000) +
            "\n;thumbnail: data:image/png;base64," + "A".repeat(100_000) +
            "\n;Version: " + "0".repeat(100_000) + "\n;tool_head: dualExtruderToolheadForSM2\n").declaredToolheadId)
    }

    @Test fun infersMissingRetractionsAcrossModesResetsAndToolChanges() {
        val moves = "G92 E25.1\nG1 X5 E23.1 ; E-5\nG92 E20\nT1\nG1E16\nG1E15\nM83\nG0E-8\nN31 g1x5e-2.6*00\nG90\nG92 E8\nG1 E7"
        val inferred = readMetadata(moves)
        assertEquals(2.0, inferred.extruder0RetractionMm)
        assertEquals(2.6, inferred.extruder1RetractionMm)
        val declared = readMetadata("; Extruder 1 Retraction Distance: 0\n" + moves)
        assertEquals(0.0, declared.extruder1RetractionMm)
        assertEquals(2.0, declared.extruder0RetractionMm)
    }

    @Test fun infersMotionAndPeaksWithoutTurningEstimatesIntoDeclaredTravel() {
        val data = readMetadata("""
            G21
            G90
            G0 X3 Y4 F60
            G92 X0
            G1X3Y8 I S204
            G91
            G1 Y-2
            G4 P500
            G4 S1
            M104 S195 T1
            M109 R205 T1
            T1
            M104 S0
            M104 T0 S210 (S280)
            M190 S65
            M140 S0
            M3 S153
            M5
            ;TIME: 45
            ;Extruder 0 Print Temperature: 200
            ;min_y(mm): -1
            ;max_y(mm): 12
        """.trimIndent())
        assertEquals(45L, data.estimatedSeconds)
        assertFalse(data.inferredTime)
        assertEquals(200.0, data.nozzle0TargetC)
        assertEquals(205.0, data.nozzle1TargetC)
        assertEquals(65.0, data.bedTargetC)
        assertEquals(80.0, data.inferredLaserPowerPercent)
        assertNull(data.xBounds)
        assertEquals(3.0..6.0, data.previewBounds('X'))
        assertEquals(-1.0..12.0, data.previewBounds('Y'))
        val dir = Files.createTempDirectory("metadata-cache")
        try {
            JobMetadataCache.write(dir, data)
            assertEquals(data, JobMetadataCache.read(dir))
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun estimatesUnitsDwellAndArcExtremaButWithholdsUnsupportedPaths() {
        val data = readMetadata("G20\nG1 X1 F60\nG21\nG91\nG1 Y3 Z4 F60\nG4 P500\nG4 S1")
        assertTrue(data.inferredTime)
        assertEquals(8L, data.estimatedSeconds)
        assertEquals(25.4..25.4, data.previewBounds('X'))
        val arc = readMetadata("G0 X10 Y0\nG3 X-10 Y0 I-10 J0 F60\nM3 P28")
        assertEquals(31L, arc.estimatedSeconds)
        assertEquals(0.0..10.0, arc.previewBounds('Y'))
        assertEquals(28.0, arc.inferredLaserPowerPercent)
        val parked = "G28\nG1 X60 F60\nG28 X Y\nM104 S0"
        assertEquals(60L, readMetadata(parked).estimatedSeconds)
        assertNull(readMetadata("$parked\nG1 Y20").estimatedSeconds)
        val unsupported = readMetadata("G1 X1 F60\nG18\nG2 X2 Z1 R1")
        assertTrue(unsupported.inferredBounds.isEmpty())
        assertNull(unsupported.estimatedSeconds)
        val rotary = readMetadata("G1 B90 Y1 F60\nG1 B180 Y2")
        assertNull(rotary.estimatedSeconds)
        assertEquals(90.0..180.0, rotary.previewBounds('B'))
    }

    private fun readMetadata(contents: String): JobMetadata {
        val path = Files.createTempFile("artisan-header-identity", ".gcode")
        return try {
            Files.writeString(path, contents)
            JobMetadataReader.read(path)
        } finally { Files.delete(path) }
    }

}
