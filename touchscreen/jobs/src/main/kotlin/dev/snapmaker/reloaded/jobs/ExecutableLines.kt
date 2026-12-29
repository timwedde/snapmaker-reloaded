package dev.snapmaker.reloaded.jobs

import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeMap

/** Display-only index over the original file, using JobArtifact's LF-based cursor. */
class ExecutableLines private constructor(
    private val words: LongArray,
    val lastPhysicalLine: Long,
    private val lastStartupWait: Long,
    private val finalHome: Long?,
    private val minutes: TreeMap<Long, Int>,
) {
    // One prefix count per 512 lines bounds lookup work even after a rewind.
    private val prefixes = LongArray((words.size + 7) / 8)
    val total: Long
    private val startupWaitConsumed: Long

    init {
        var count = 0L
        words.forEachIndexed { index, word ->
            if (index % 8 == 0) prefixes[index / 8] = count
            count += word.countOneBits()
        }
        total = count
        startupWaitConsumed = if (lastStartupWait > 0) consumed(lastStartupWait) else 0L
    }

    /** Number of executable lines among the first physicalCount physical lines. */
    fun consumed(physicalCount: Long): Long {
        if (physicalCount <= 0) return 0
        if (physicalCount >= lastPhysicalLine) return total
        val word = (physicalCount / 64).toInt()
        val block = word / 8
        var count = prefixes[block]
        for (i in block * 8 until word) count += words[i].countOneBits()
        val mask = (1L shl (physicalCount % 64).toInt()) - 1
        return count + (words[word] and mask).countOneBits()
    }

    // Physical positions include comments between a wait and the next command.
    fun preparing(cursor: Long) = lastStartupWait > 0 && consumed(cursor) <= startupWaitConsumed
    fun finishing(cursor: Long) = total > 0 && cursor >= (finalHome ?: lastPhysicalLine)
    fun remainingMinutes(cursor: Long): Int? = minutes.floorEntry(cursor)?.value

    companion object {
        private const val READ_BUFFER_SIZE = 32768

        fun read(path: Path, checkCancelled: () -> Unit = {}): ExecutableLines {
            var words = LongArray(16)
            var line = 0L
            var last = 0L
            // Only the command prefix matters. Never retain a thumbnail or config line.
            val prefix = CharArray(96)
            val minutes = TreeMap<Long, Int>()
            var lastStartupWait = 0L
            var motionSeen = false
            var finalHome: Long? = null
            var length = 0
            var comment = false

            fun command(letter: Char, number: Int): Boolean {
                if (length < 2 || !prefix[0].equals(letter, ignoreCase = true)) return false
                var i = 1
                var code = 0
                while (i < length && prefix[i] in '0'..'9') {
                    code = code * 10 + (prefix[i++] - '0')
                    if (code > number) return false
                }
                return i > 1 && code == number &&
                    (i == length || prefix[i].isWhitespace() || prefix[i].isLetter())
            }

            fun findRemainingMinutes(): Int? {
                for (i in 0 until length) {
                    val ch = prefix[i]
                    if (ch != 'r' && ch != 'R') continue
                    var j = i + 1
                    while (j < length && prefix[j].isWhitespace()) j++
                    if (j >= length || prefix[j] !in '0'..'9') continue
                    var value = 0L
                    var overflow = false
                    while (j < length && prefix[j] in '0'..'9') {
                        value = value * 10 + (prefix[j] - '0')
                        if (value > Int.MAX_VALUE) overflow = true
                        j++
                    }
                    if (j == length || prefix[j].isWhitespace() || prefix[j] in 'A'..'Z' || prefix[j] in 'a'..'z') {
                        return if (overflow) null else value.toInt()
                    }
                }
                return null
            }

            fun finish() {
                if (command('M', 73)) {
                    // Orca repeats R on every progress marker. Keep changes only, for recovery seeks.
                    val value = findRemainingMinutes()
                    if (value != null && (minutes.isEmpty() || value < minutes.lastEntry().value)) {
                        minutes[line + 1] = value
                    }
                } else if (length > 0) {
                    if (!motionSeen && (command('M', 109) || command('M', 190))) lastStartupWait = line + 1
                    if (prefix[0].equals('G', ignoreCase = true)) {
                        // Only the last G28 after toolpath moves can mark end-of-job parking.
                        finalHome = if (motionSeen && command('G', 28)) line + 1 else null
                        if (!motionSeen && (command('G', 1) || command('G', 2) || command('G', 3))) motionSeen = true
                    }
                    val word = (line / 64).toInt()
                    if (word >= words.size) words = words.copyOf(maxOf(words.size * 2, word + 1))
                    words[word] = words[word] or (1L shl (line % 64).toInt())
                    last = line + 1
                }
                line++
                length = 0
                comment = false
            }

            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(READ_BUFFER_SIZE)
                var utf8Need = 0
                var utf8CodePoint = 0
                while (true) {
                    checkCancelled()
                    val size = input.read(buffer)
                    if (size < 0) break
                    var i = 0
                    while (i < size) {
                        if (comment || length == prefix.size) {
                            // Tight array scan to '\n' for huge comments, thumbnails and trailing config blocks.
                            while (i < size && buffer[i] != '\n'.code.toByte()) i++
                            if (i < size) { finish(); utf8Need = 0; i++ }
                            continue
                        }
                        val b = buffer[i].toInt() and 0xFF
                        if (b < 0x80) {
                            utf8Need = 0
                            when {
                                b == '\n'.code -> finish()
                                b == ';'.code -> comment = true
                                length == 0 && Character.isWhitespace(b) -> Unit
                                else -> prefix[length++] = b.toChar()
                            }
                            i++
                        } else if (utf8Need == 0) {
                            when {
                                b in 0xC0..0xDF -> { utf8Need = 1; utf8CodePoint = b and 0x1F }
                                b in 0xE0..0xEF -> { utf8Need = 2; utf8CodePoint = b and 0x0F }
                                b in 0xF0..0xF7 -> { utf8Need = 3; utf8CodePoint = b and 0x07 }
                                else -> { if (length < prefix.size) prefix[length++] = '\uFFFD' }
                            }
                            i++
                        } else {
                            if (b in 0x80..0xBF) {
                                utf8CodePoint = (utf8CodePoint shl 6) or (b and 0x3F)
                                utf8Need--
                                if (utf8Need == 0) {
                                    if (length == 0 && (utf8CodePoint == 0xFEFF || Character.isWhitespace(utf8CodePoint))) {
                                        // Skip leading BOM and whitespace codepoints.
                                    } else if (utf8CodePoint <= 0xFFFF) {
                                        prefix[length++] = utf8CodePoint.toChar()
                                    } else {
                                        prefix[length++] = Character.highSurrogate(utf8CodePoint)
                                        if (length < prefix.size) prefix[length++] = Character.lowSurrogate(utf8CodePoint)
                                    }
                                }
                                i++
                            } else {
                                utf8Need = 0
                                if (length < prefix.size) prefix[length++] = '\uFFFD'
                            }
                        }
                    }
                }
                if (length > 0) finish()
            }
            return ExecutableLines(words.copyOf(((last + 63) / 64).toInt()), last, lastStartupWait, finalHome, minutes)
        }
    }
}
