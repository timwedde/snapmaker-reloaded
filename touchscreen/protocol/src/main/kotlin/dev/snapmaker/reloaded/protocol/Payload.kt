package dev.snapmaker.reloaded.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** SACP payload primitives: little-endian integers and uint16-length UTF-8/data. */
class PayloadReader(private val data: ByteArray) {
    private var offset = 0
    internal val hasRemaining get() = offset < data.size
    fun u8(): Int {
        if (offset >= data.size) throw ProtocolException("Truncated payload at byte $offset")
        return data[offset++].toInt() and 255
    }
    fun bool(): Boolean = when (val value = u8()) {
        0 -> false; 1 -> true; else -> throw ProtocolException("Invalid boolean $value")
    }
    fun u16(): Int = u8() or (u8() shl 8)
    fun i16(): Int = u16().toShort().toInt()
    fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
    fun fixed(): Double = u32().toInt() / 1000.0
    fun bytes(): ByteArray {
        val size = u16()
        if (size > data.size - offset) throw ProtocolException("Truncated string/data")
        return data.copyOfRange(offset, offset + size).also { offset += size }
    }
    fun string(): String {
        val size = u16()
        if (size > data.size - offset) throw ProtocolException("Truncated string/data")
        val start = offset
        offset += size
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data, start, size)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { throw ProtocolException("Invalid UTF-8 payload") }
    }
    fun <T> array(read: () -> T): List<T> = List(u8()) { read() }
    fun finish() { if (offset != data.size) throw ProtocolException("Trailing payload bytes") }
}

class PayloadWriter {
    private val output = ByteArrayOutputStream()
    fun u8(value: Int) { require(value in 0..255); output.write(value) }
    fun u16(value: Int) { require(value in 0..65535); u8(value and 255); u8(value ushr 8) }
    fun i16(value: Int) { require(value in Short.MIN_VALUE..Short.MAX_VALUE); u16(value and 65535) }
    fun u32(value: Long) { require(value in 0..0xffffffffL); repeat(4) { u8(((value ushr (it * 8)) and 255).toInt()) } }
    fun i32(value: Int) = u32(value.toLong() and 0xffffffffL)
    fun bytes(value: ByteArray) { u16(value.size); output.write(value) }
    fun string(value: String) {
        val encoded = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value))
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IllegalArgumentException("Invalid UTF-8 string")
        }
        val size = encoded.remaining()
        u16(size)
        if (encoded.hasArray()) {
            output.write(encoded.array(), encoded.arrayOffset() + encoded.position(), size)
        } else {
            val copy = ByteArray(size)
            encoded.get(copy)
            output.write(copy)
        }
    }
    fun toByteArray(): ByteArray = output.toByteArray()
}

fun <T> readPayload(bytes: ByteArray, decode: (PayloadReader) -> T): T {
    val reader = PayloadReader(bytes)
    return decode(reader).also { reader.finish() }
}
fun payload(encode: PayloadWriter.() -> Unit): ByteArray = PayloadWriter().apply(encode).toByteArray()
