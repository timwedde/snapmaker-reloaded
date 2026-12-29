package dev.snapmaker.reloaded.jobs

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/** Declared axis bounds stay separate from display-only estimates. */
data class JobMetadata(
    val declaredType: String? = null,
    val machine: String? = null,
    val toolhead: String? = null,
    val estimatedSeconds: Long? = null,
    val layers: Long? = null,
    val layerHeightMm: Double? = null,
    val materialGrams: Double? = null,
    val thumbnail: EncodedThumbnail? = null,
    val nozzle0DiameterMm: Double? = null,
    val nozzle1DiameterMm: Double? = null,
    val extruder0RetractionMm: Double? = null,
    val extruder1RetractionMm: Double? = null,
    val declaredToolheadId: Int? = null,
    val declaredLines: Long? = null,
    val filament0: String? = null,
    val filament1: String? = null,
    val nozzle0TargetC: Double? = null,
    val nozzle1TargetC: Double? = null,
    val bedTargetC: Double? = null,
    val materialMeters: Double? = null,
    val isRotate: Boolean? = null,
    val diameterMm: Double? = null,
    val xBounds: ClosedFloatingPointRange<Double>? = null,
    val yBounds: ClosedFloatingPointRange<Double>? = null,
    val zBounds: ClosedFloatingPointRange<Double>? = null,
    val bBounds: ClosedFloatingPointRange<Double>? = null,
    val powerPercent: Double? = null,
    val workSpeedMmMin: Double? = null,
    val jogSpeedMmMin: Double? = null,
    val spindleSpeed: Double? = null,
    val conflictingDeclarations: Boolean = false,
    val inferredBounds: Map<Char, ClosedFloatingPointRange<Double>> = emptyMap(),
    val inferredLaserPowerPercent: Double? = null,
    val inferredTime: Boolean = false,
) {
    fun previewBounds(axis: Char): ClosedFloatingPointRange<Double>? = when (axis) {
        'X' -> xBounds
        'Y' -> yBounds
        'Z' -> zBounds
        'B' -> bBounds
        else -> null
    } ?: inferredBounds[axis]

    /** Reject contradictory declarations, including known tool names outside the stock identity header. */
    fun matchesWorkType(type: WorkType): Boolean {
        if (conflictingDeclarations) return false
        val header = when (declaredType?.lowercase()) {
            null -> type
            "3dp", "fdm" -> WorkType.FDM
            "cnc" -> WorkType.CNC
            "laser" -> WorkType.LASER
            else -> return false
        }
        fun matches(id: Int?) = when (id) {
            null -> true
            0, 13 -> type == WorkType.FDM
            1, 15 -> type == WorkType.CNC
            2, 14, 19, 20, 23 -> type == WorkType.LASER
            else -> false
        }
        return header == type && matches(declaredToolheadId) && matches(toolheadIdFor(toolhead))
    }
}

fun toolheadIdFor(name: String?): Int? = when (name) {
    "singleExtruderToolheadForSM2" -> 0
    "dualExtruderToolheadForSM2" -> 13
    "levelOneLaserToolheadForSM2" -> 2
    "levelTwoLaserToolheadForSM2" -> 14
    "standardCNCToolheadForSM2" -> 1
    "levelTwoCNCToolheadForSM2" -> 15
    "20W Laser Module" -> 19
    "40W Laser Module" -> 20
    "2W Laser Module" -> 23
    else -> null
}

/** Offset/length into the immutable ORIGINAL, so a thumbnail never becomes a giant in-memory line. */
data class EncodedThumbnail(val offset: Long, val length: Long)

object JobMetadataReader {
    // Stock GcodeParser/SnapmakerParser headers, plus observed Snapmaker Orca declarations.
    private val formatKeys = setOf("header_type", "tool_head", "is_rotate", "diameter",
        "min_x(mm)", "max_x(mm)", "min_y(mm)", "max_y(mm)", "min_z(mm)", "max_z(mm)", "min_b(mm)", "max_b(mm)")
    private val keys = formatKeys + setOf("file_total_lines", "work_speed(mm/minute)", "jog_speed(mm/minute)",
        "power(%)", "spindle_speed(mm/minute)", "machine", "Printer", "estimated_time(s)",
        "Estimated Print Time", "TIME", "total layer number", "layer_count", "layer_height",
        "layer_height(mm)", "total filament used [g]", "material_weight(g)", "filament used [g]",
        "total filament used [mm]", "filament used [mm]", "material_length(m)", "filament used [m]",
        "estimated printing time (normal mode)", "thumbnail", "Thumbnail",
        "Extruder 0 Nozzle Size", "Extruder 1 Nozzle Size",
        "Extruder 0 Retraction Distance", "Extruder 1 Retraction Distance", "Lines",
        "Extruder 0 Material", "Extruder 1 Material", "Extruder 0 Print Temperature",
        "Extruder 1 Print Temperature", "Bed Temperature", "nozzle_temperature(°C)", "build_plate_temperature(°C)")
    private val maxKeyLength = keys.maxOf { it.toByteArray(Charsets.UTF_8).size }
    private val keysByLength: Array<List<Pair<ByteArray, String>>?> = Array(maxKeyLength + 1) { len ->
        keys.mapNotNull { key ->
            val bytes = key.toByteArray(Charsets.UTF_8)
            if (bytes.size == len) bytes to key else null
        }.takeIf { it.isNotEmpty() }
    }
    private val BOOLEAN_VALUES = setOf("true", "false", "0", "1")
    private val THUMBNAIL_PREFIX = "data:image/png;base64,".toByteArray(Charsets.US_ASCII)
    private val DURATION_PART_REGEX = Regex("(\\d+)\\s*([dhms])")
    private const val READ_BUFFER_SIZE = 32768

    private fun matchKey(buf: ByteArray, len: Int): String? {
        if (len !in 1..maxKeyLength) return null
        val candidates = keysByLength[len] ?: return null
        val first = buf[0]
        for ((bytes, name) in candidates) {
            if (bytes[0] != first) continue
            var eq = true
            for (i in 1 until len) {
                if (bytes[i] != buf[i]) { eq = false; break }
            }
            if (eq) return name
        }
        return null
    }

    fun read(original: Path, checkCancelled: () -> Unit = {}): JobMetadata =
        Files.newInputStream(original).use { read(it, checkCancelled) }

    fun read(input: InputStream, checkCancelled: () -> Unit = {}): JobMetadata {
        val values = mutableMapOf<String, String>()
        var thumbnail: EncodedThumbnail? = null
        var conflicting = false
        val identity = DeclaredToolheadReader()

        val keyBuf = ByteArray(maxKeyLength + 4)
        val valueOut = ByteArrayOutputStream(128)

        val buf = ByteArray(READ_BUFFER_SIZE)
            var count = 0
            var pos = 0
            var fileOffset = 0L

            fun ensureData(): Boolean {
                if (pos < count) return true
                checkCancelled()
                count = input.read(buf)
                pos = 0
                return count > 0
            }

            val motion = MotionReader()
            fun readMotionLine() {
                while (ensureData()) {
                    val byte = buf[pos++]
                    fileOffset++
                    if (byte == '\n'.code.toByte()) break
                    motion.accept(byte)
                }
                motion.finish()
            }

            fun nextCommentByte(): Int {
                if (!ensureData()) {
                    identity.accept(-1)
                    return -1
                }
                val b = buf[pos++].toInt() and 0xFF
                fileOffset++
                identity.accept(b)
                return b
            }

            fun skipCommentRest() {
                while (true) {
                    if (identity.needsCommentBytes) {
                        val b = nextCommentByte()
                        if (b == -1 || b == '\n'.code) return
                    } else {
                        while (pos < count) {
                            val b = buf[pos++].toInt() and 0xFF
                            fileOffset++
                            if (b == '\n'.code) {
                                identity.accept('\n'.code)
                                return
                            }
                        }
                        if (!ensureData()) {
                            identity.accept(-1)
                            return
                        }
                    }
                }
            }

            while (ensureData()) {
                checkCancelled()
                val first = buf[pos].toInt() and 0xFF
                if (first != ';'.code) {
                    if (first == '\n'.code) { pos++; fileOffset++ }
                    else readMotionLine()
                    continue
                }
                pos++; fileOffset++
                identity.accept(';'.code)

                var keyRawLen = 0
                var keyTrimEnd = 0
                var started = false
                var name: String? = null
                var byte = -1
                while (true) {
                    byte = nextCommentByte()
                    if (byte == -1 || byte == '\n'.code) break
                    if (!started && byte == ' '.code) continue
                    started = true
                    if (byte == ':'.code || byte == '='.code) {
                        name = matchKey(keyBuf, keyTrimEnd)
                        break
                    }
                    if (keyRawLen == keyBuf.size) break
                    keyBuf[keyRawLen++] = byte.toByte()
                    if (byte > ' '.code) {
                        keyTrimEnd = keyRawLen
                        if (keyTrimEnd > maxKeyLength) break
                    }
                }

                if (name == "thumbnail" || name == "Thumbnail") {
                    var prefixIdx = 0
                    var prefixStarted = false
                    var prefixMatched = true
                    var thumbStart = -1L
                    var thumbLength = 0L
                    while (byte != -1 && byte != '\n'.code) {
                        if (thumbStart != -1L && !identity.needsCommentBytes) {
                            // Fast-scan 100 KB+ base64 thumbnail lines directly over buffer chunks.
                            while (pos < count) {
                                val nb = buf[pos++].toInt() and 0xFF
                                fileOffset++
                                if (nb == '\n'.code) {
                                    identity.accept('\n'.code)
                                    byte = '\n'.code
                                    break
                                }
                                if (nb != '\r'.code) thumbLength++
                            }
                            if (byte == '\n'.code) break
                            if (!ensureData()) {
                                identity.accept(-1)
                                byte = -1
                                break
                            }
                            continue
                        }
                        byte = nextCommentByte()
                        if (byte == -1 || byte == '\n'.code || byte == '\r'.code) continue
                        if (thumbStart != -1L) thumbLength++
                        else if (!prefixStarted && byte == ' '.code) continue
                        else if (prefixMatched) {
                            prefixStarted = true
                            if (prefixIdx < THUMBNAIL_PREFIX.size && byte == THUMBNAIL_PREFIX[prefixIdx].toInt()) {
                                prefixIdx++
                                if (prefixIdx == THUMBNAIL_PREFIX.size) thumbStart = fileOffset
                            } else {
                                prefixMatched = false
                                break
                            }
                        }
                    }
                    if (thumbStart != -1L && thumbLength > 0) thumbnail = EncodedThumbnail(thumbStart, thumbLength)
                } else if (name != null) {
                    valueOut.reset()
                    while (true) {
                        byte = nextCommentByte()
                        if (byte == -1 || byte == '\n'.code) break
                        valueOut.write(byte)
                    }
                    val field = valueOut.toString(Charsets.UTF_8.name()).trim()
                    val previous = values.put(name, field)
                    if (name == "is_rotate" && field.lowercase() !in BOOLEAN_VALUES) conflicting = true
                    if (name == "tool_head" && field.isEmpty()) conflicting = true
                    if (name in formatKeys && previous != null && previous != field) conflicting = true
                }

            if (byte != -1 && byte != '\n'.code) skipCommentRest()
        }
        fun text(vararg names: String) = names.firstNotNullOfOrNull { values[it]?.takeIf { value -> value.isNotBlank() } }
        fun positive(vararg names: String) = text(*names)?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
        // Orca lists one amount per extruder, including zero for an unused nozzle.
        fun filamentTotal(unit: String): Double? {
            val amounts = text("filament used [$unit]") ?: return null
            var total = 0.0
            for (field in amounts.splitToSequence(',')) {
                val value = field.trim().toDoubleOrNull() ?: return null
                if (!value.isFinite() || value < 0) return null
                total += value
            }
            return total.takeIf { it.isFinite() }
        }
        fun bounds(axis: String): ClosedFloatingPointRange<Double>? {
            val min = text("min_$axis(mm)")?.toDoubleOrNull() ?: return null
            val max = text("max_$axis(mm)")?.toDoubleOrNull() ?: return null
            return if (min.isFinite() && max.isFinite() && min <= max) min..max else null
        }
        if (("min_b(mm)" in values || "max_b(mm)" in values) && bounds("b") == null) conflicting = true
        val estimated = positive("estimated_time(s)", "Estimated Print Time", "TIME")?.toLong()
            ?: text("estimated printing time (normal mode)")?.let(::durationSeconds)
        val duration = estimated ?: motion.seconds()
        val power = positive("power(%)")?.takeIf { it <= 100 }
        val inferred = motion.bounds().filterKeys {
            val axis = it.lowercaseChar()
            "min_$axis(mm)" !in values && "max_$axis(mm)" !in values
        }
        return JobMetadata(text("header_type"), text("machine", "Printer"), text("tool_head"), duration,
            text("total layer number", "layer_count")?.toLongOrNull()?.takeIf { it >= 0 },
            positive("layer_height", "layer_height(mm)"), positive("total filament used [g]", "material_weight(g)") ?: filamentTotal("g"), thumbnail,
            positive("Extruder 0 Nozzle Size"), positive("Extruder 1 Nozzle Size"),
            positive("Extruder 0 Retraction Distance") ?: motion.retraction(0),
            positive("Extruder 1 Retraction Distance") ?: motion.retraction(1), identity.toolheadId,
            text("Lines", "file_total_lines")?.toIntOrNull()?.takeIf { it > 0 }?.toLong(),
            text("Extruder 0 Material"), text("Extruder 1 Material"),
            positive("Extruder 0 Print Temperature", "nozzle_temperature(°C)") ?: motion.temperature(0),
            positive("Extruder 1 Print Temperature") ?: motion.temperature(1),
            positive("Bed Temperature", "build_plate_temperature(°C)") ?: motion.temperature(2),
            positive("material_length(m)") ?: positive("total filament used [mm]")?.div(1000)
                ?: filamentTotal("m") ?: filamentTotal("mm")?.div(1000),
            isRotate = when (text("is_rotate")?.lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            },
            diameterMm = positive("diameter")?.takeIf { it > 0 },
            xBounds = bounds("x"), yBounds = bounds("y"), zBounds = bounds("z"), bBounds = bounds("b"),
            powerPercent = power,
            workSpeedMmMin = positive("work_speed(mm/minute)"), jogSpeedMmMin = positive("jog_speed(mm/minute)"),
            spindleSpeed = positive("spindle_speed(mm/minute)"), conflictingDeclarations = conflicting,
            inferredBounds = inferred, inferredLaserPowerPercent = if (power == null) motion.power() else null,
            inferredTime = estimated == null && duration != null)
    }

    private fun durationSeconds(value: String): Long? {
        val parts = DURATION_PART_REGEX.findAll(value).toList()
        if (parts.isEmpty() || value.replace(DURATION_PART_REGEX, "").isNotBlank()) return null
        return try {
            parts.fold(0L) { total, part ->
                val multiplier = when (part.groupValues[2]) { "d" -> 86400L; "h" -> 3600L; "m" -> 60L; else -> 1L }
                Math.addExact(total, Math.multiplyExact(part.groupValues[1].toLong(), multiplier))
            }
        } catch (_: ArithmeticException) { null } catch (_: NumberFormatException) { null }
    }
}

/** Stock header identity rules, observed during the descriptive reader's existing byte pass. */
private class DeclaredToolheadReader {
    var toolheadId: Int? = null
        private set
    private var inHeader = false
    private var identityEnabled = true
    private var pending = -1
    private var firstByte = true
    private var comment = false

    // One extra byte makes overlong tokens unequal to every recognized value.
    private val marker = CharArray(17)
    private var markerLen = 0
    private val key = CharArray(10)
    private var keyLen = 0
    private var keyIsVersion = false
    private var token = 0
    private val value = CharArray(29)
    private var valueLen = 0
    private var valueStarted = false
    private var versionMagnitude = 0L
    private var versionNegative = false
    private var versionDigits = false
    private var versionInvalid = false

    val needsCommentBytes: Boolean
        get() = firstByte || (comment && (markerLen < marker.size || (inHeader && identityEnabled && (token == 0 || token == 1))))

    fun accept(byte: Int) {
        if (byte == '\n'.code || byte == -1) {
            // Okio readUtf8Line removes CR only when followed by LF.
            if (pending != -1 && !(byte == '\n'.code && pending == '\r'.code)) consume(pending)
            finishLine()
            pending = -1
        } else {
            if (pending != -1) consume(pending)
            pending = byte
        }
    }

    private fun consume(byte: Int) {
        if (firstByte) {
            firstByte = false
            comment = byte == ';'.code
            if (comment) marker[markerLen++] = ';'
            return
        }
        if (!comment) return
        if (markerLen < marker.size) marker[markerLen++] = byte.toChar()
        if (token == 0) {
            if (keyLen == 0 && byte == ' '.code) return
            if (byte == ':'.code) {
                token = 1
                keyIsVersion = matches(key, keyLen, "Version")
            } else if (keyLen < key.size) {
                key[keyLen++] = byte.toChar()
            }
        } else if (token == 1) {
            if (!valueStarted && byte == ' '.code) return
            if (byte == ':'.code) { token = 2; return }
            val first = !valueStarted
            valueStarted = true
            if (valueLen < value.size) value[valueLen++] = byte.toChar()
            if (keyIsVersion) {
                if (first && (byte == '-'.code || byte == '+'.code)) versionNegative = byte == '-'.code
                else if (byte in '0'.code..'9'.code) {
                    versionDigits = true
                    versionMagnitude = versionMagnitude * 10 + byte - '0'.code
                    if (versionMagnitude > 2147483648L) { versionInvalid = true; versionMagnitude = 0 }
                } else versionInvalid = true
            }
        }
    }

    private fun finishLine() {
        if (comment) {
            if (inHeader) {
                if (matches(marker, markerLen, ";Header End") || matches(marker, markerLen, ";END_OF_HEADER")) inHeader = false
                else if (identityEnabled) {
                    if (keyIsVersion) {
                        if (!matches(value, valueLen, "null")) {
                            if (!valueStarted || versionInvalid || !versionDigits ||
                                (!versionNegative && versionMagnitude > Int.MAX_VALUE)) {
                                // Stock throws for malformed versions. Do not claim a later identity.
                                toolheadId = null
                                identityEnabled = false
                            } else if (!versionNegative && versionMagnitude > 0) identityEnabled = false
                        }
                    } else if (matches(key, keyLen, "tool_head")) {
                        val declared = if (valueLen in 1 until value.size) toolheadIdFor(String(value, 0, valueLen)) else null
                        if (declared != null) toolheadId = declared
                    }
                }
            } else if (matches(marker, markerLen, ";Header Start") || matches(marker, markerLen, ";START_OF_HEADER")) inHeader = true
        }
        firstByte = true
        comment = false
        markerLen = 0
        keyLen = 0
        keyIsVersion = false
        token = 0
        valueLen = 0
        valueStarted = false
        versionMagnitude = 0
        versionNegative = false
        versionDigits = false
        versionInvalid = false
    }

    private fun matches(buf: CharArray, len: Int, literal: String): Boolean {
        if (len != literal.length) return false
        for (i in 0 until len) if (buf[i] != literal[i]) return false
        return true
    }
}
