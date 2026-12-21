package dev.zcode.remote.terminal

import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import kotlin.math.floor

sealed interface RpcValue {
    data object Undefined : RpcValue

    data class Str(val value: String) : RpcValue

    data class Bytes(
        val value: ByteArray,
        val asVSBuffer: Boolean = false,
    ) : RpcValue {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Bytes) return false
            return asVSBuffer == other.asVSBuffer && value.contentEquals(other.value)
        }

        override fun hashCode(): Int = 31 * value.contentHashCode() + asVSBuffer.hashCode()
    }

    data class Arr(val values: List<RpcValue>) : RpcValue

    data class Obj(val fields: Map<String, RpcValue>) : RpcValue

    data class IntValue(val value: Int) : RpcValue

    /** Object JSON fallback 的 JSON 标量，无独立 DataType tag */
    data class Bool(val value: Boolean) : RpcValue

    data object Null : RpcValue

    data class LongValue(val value: Long) : RpcValue

    data class DoubleValue(val value: Double) : RpcValue
}

class VqlCodecException(message: String) : IllegalArgumentException(message)

object VqlCodec {
    fun serialize(value: RpcValue): ByteArray {
        val output = ByteArrayOutputStream()
        writeValue(output, value, 0)
        return output.toByteArray()
    }

    fun deserialize(bytes: ByteArray): RpcValue {
        val reader = ByteReader(bytes)
        val value = reader.readValue(0)
        if (reader.remaining != 0) {
            throw VqlCodecException("trailing bytes after value: ${reader.remaining}")
        }
        return value
    }

    fun serializeValues(values: List<RpcValue>): ByteArray {
        val output = ByteArrayOutputStream()
        values.forEach { writeValue(output, it, 0) }
        return output.toByteArray()
    }

    fun deserializeValues(bytes: ByteArray): List<RpcValue> {
        val reader = ByteReader(bytes)
        val values = ArrayList<RpcValue>()
        while (reader.remaining > 0) {
            values.add(reader.readValue(0))
        }
        return values
    }

    private fun writeValue(output: ByteArrayOutputStream, value: RpcValue, depth: Int) {
        if (depth > MAX_NESTING_DEPTH) {
            throw VqlCodecException("nesting depth exceeded")
        }
        when (value) {
            RpcValue.Undefined -> output.write(TAG_UNDEFINED)
            is RpcValue.Str -> {
                output.write(TAG_STRING)
                val encoded = encodeUtf8(value.value)
                writeLength(output, encoded.size)
                output.write(encoded, 0, encoded.size)
            }
            is RpcValue.Bytes -> {
                output.write(if (value.asVSBuffer) TAG_VS_BUFFER else TAG_BUFFER)
                writeLength(output, value.value.size)
                output.write(value.value, 0, value.value.size)
            }
            is RpcValue.Arr -> {
                output.write(TAG_ARRAY)
                writeLength(output, value.values.size)
                value.values.forEach { writeValue(output, it, depth + 1) }
            }
            is RpcValue.Obj -> writeObjectJson(output, encodeJsonValue(value, depth))
            is RpcValue.IntValue -> {
                output.write(TAG_INT)
                writeVqlInt(output, value.value)
            }
            is RpcValue.Bool -> writeObjectJson(output, if (value.value) "true" else "false")
            RpcValue.Null -> writeObjectJson(output, "null")
            is RpcValue.LongValue -> writeObjectJson(output, value.value.toString())
            is RpcValue.DoubleValue -> writeObjectJson(output, formatJsonNumber(value.value))
        }
    }

    private fun writeObjectJson(output: ByteArrayOutputStream, json: String) {
        val encoded = encodeUtf8(json)
        output.write(TAG_OBJECT)
        writeLength(output, encoded.size)
        output.write(encoded, 0, encoded.size)
    }

    private fun writeLength(output: ByteArrayOutputStream, length: Int) {
        writeVqlInt(output, length)
    }

    private fun writeVqlInt(output: ByteArrayOutputStream, value: Int) {
        if (value == 0) {
            output.write(0)
            return
        }
        var remaining = value
        while (remaining != 0) {
            var byte = remaining and 0x7f
            remaining = remaining ushr 7
            if (remaining != 0) byte = byte or 0x80
            output.write(byte)
        }
    }

    private fun encodeJsonValue(value: RpcValue, depth: Int): String {
        val builder = StringBuilder()
        appendJsonValue(builder, value, depth)
        return builder.toString()
    }

    private fun appendJsonValue(builder: StringBuilder, value: RpcValue, depth: Int) {
        if (depth > MAX_NESTING_DEPTH) {
            throw VqlCodecException("nesting depth exceeded")
        }
        when (value) {
            // JSON 数组里的 undefined 序列化为 null，与 JSON.stringify 一致
            RpcValue.Undefined -> builder.append("null")
            is RpcValue.Str -> appendJsonString(builder, value.value)
            is RpcValue.Bytes -> appendJsonBytes(builder, value)
            is RpcValue.Arr -> {
                builder.append('[')
                value.values.forEachIndexed { index, element ->
                    if (index > 0) builder.append(',')
                    appendJsonValue(builder, element, depth + 1)
                }
                builder.append(']')
            }
            is RpcValue.Obj -> appendJsonObject(builder, value.fields, depth + 1)
            is RpcValue.IntValue -> builder.append(value.value.toString())
            is RpcValue.Bool -> builder.append(if (value.value) "true" else "false")
            RpcValue.Null -> builder.append("null")
            is RpcValue.LongValue -> builder.append(value.value.toString())
            is RpcValue.DoubleValue -> builder.append(formatJsonNumber(value.value))
        }
    }

    private fun appendJsonObject(
        builder: StringBuilder,
        fields: Map<String, RpcValue>,
        depth: Int,
    ) {
        if (depth > MAX_NESTING_DEPTH) {
            throw VqlCodecException("nesting depth exceeded")
        }
        val indexed = ArrayList<Pair<Long, Pair<String, RpcValue>>>()
        val ordered = ArrayList<Pair<String, RpcValue>>()
        // JSON.stringify 会省略值为 undefined 的字段
        for ((key, fieldValue) in fields) {
            if (fieldValue === RpcValue.Undefined) continue
            val entry = key to fieldValue
            val index = arrayIndex(key)
            if (index != null) indexed.add(index to entry) else ordered.add(entry)
        }
        // JS 对象先按升序输出数组下标键，其余字段保持插入顺序
        indexed.sortBy { it.first }
        builder.append('{')
        var first = true
        fun appendEntry(entry: Pair<String, RpcValue>) {
            if (!first) builder.append(',')
            first = false
            appendJsonString(builder, entry.first)
            builder.append(':')
            appendJsonValue(builder, entry.second, depth + 1)
        }
        indexed.forEach { appendEntry(it.second) }
        ordered.forEach { appendEntry(it) }
        builder.append('}')
    }

    private fun appendJsonBytes(builder: StringBuilder, value: RpcValue.Bytes) {
        val marker = nestedUint8ArrayMarkerJson(value.value)
        if (!value.asVSBuffer) {
            builder.append(marker)
            return
        }
        // 嵌套 VSBuffer 在 TS 中是带 buffer/byteLength 的可枚举对象
        builder.append("{\"buffer\":")
        builder.append(marker)
        builder.append(",\"byteLength\":")
        builder.append(value.value.size)
        builder.append('}')
    }

    private fun nestedUint8ArrayMarkerJson(bytes: ByteArray): String =
        "{\"$NESTED_UINT8_ARRAY_MARKER\":true," +
            "\"$NESTED_UINT8_ARRAY_BASE64_KEY\":\"${encodeBase64(bytes)}\"}"

    private fun arrayIndex(key: String): Long? {
        if (key.isEmpty()) return null
        if (key == "0") return 0L
        if (key[0] !in '1'..'9') return null
        var value = 0L
        for (char in key) {
            if (char !in '0'..'9') return null
            value = value * 10 + (char - '0')
            if (value > MAX_ARRAY_INDEX) return null
        }
        return value
    }

    private fun appendJsonString(builder: StringBuilder, value: String) {
        builder.append('"')
        var index = 0
        while (index < value.length) {
            val char = value[index]
            val code = char.code
            when {
                char == '"' -> builder.append("\\\"")
                char == '\\' -> builder.append("\\\\")
                char == '\b' -> builder.append("\\b")
                char == '\u000c' -> builder.append("\\f")
                char == '\n' -> builder.append("\\n")
                char == '\r' -> builder.append("\\r")
                char == '\t' -> builder.append("\\t")
                code < 0x20 -> appendUnicodeEscape(builder, char)
                code in 0xd800..0xdbff &&
                    index + 1 < value.length &&
                    value[index + 1].code in 0xdc00..0xdfff -> {
                    builder.append(char)
                    builder.append(value[index + 1])
                    index += 2
                    continue
                }
                code in 0xd800..0xdfff -> appendUnicodeEscape(builder, char)
                else -> builder.append(char)
            }
            index += 1
        }
        builder.append('"')
    }

    private fun appendUnicodeEscape(builder: StringBuilder, char: Char) {
        val code = char.code
        builder.append("\\u")
        builder.append(HEX_LOWER[(code ushr 12) and 0xf])
        builder.append(HEX_LOWER[(code ushr 8) and 0xf])
        builder.append(HEX_LOWER[(code ushr 4) and 0xf])
        builder.append(HEX_LOWER[code and 0xf])
    }

    private fun formatJsonNumber(value: Double): String {
        if (!value.isFinite()) return "null"
        if (value == 0.0) return "0"
        val negative = value < 0
        val absolute = if (negative) -value else value
        if (absolute >= 1e-6 && absolute < 1e21) {
            return BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
        }
        val stripped = BigDecimal(absolute.toString()).stripTrailingZeros()
        val digits = stripped.unscaledValue().toString()
        val exponent = digits.length - 1 - stripped.scale()
        val builder = StringBuilder()
        if (negative) builder.append('-')
        builder.append(digits[0])
        if (digits.length > 1) {
            builder.append('.')
            builder.append(digits, 1, digits.length)
        }
        builder.append('e')
        if (exponent >= 0) builder.append('+')
        builder.append(exponent)
        return builder.toString()
    }
}

private const val TAG_UNDEFINED = 0
private const val TAG_STRING = 1
private const val TAG_BUFFER = 2
private const val TAG_VS_BUFFER = 3
private const val TAG_ARRAY = 4
private const val TAG_OBJECT = 5
private const val TAG_INT = 6
private const val MAX_NESTING_DEPTH = 512
private const val MAX_ARRAY_INDEX = 4_294_967_294L
private const val NESTED_UINT8_ARRAY_MARKER = "__zcode_rpc_nested_uint8array_v1"
private const val NESTED_UINT8_ARRAY_BASE64_KEY = "base64"
private const val BASE64_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
private const val HEX_LOWER = "0123456789abcdef"
private const val JSON_WHITESPACE = " \t\n\r"

private val BASE64_VALUES = IntArray(128) { -1 }.also { table ->
    BASE64_ALPHABET.forEachIndexed { index, char -> table[char.code] = index }
}

private class ByteReader(private val bytes: ByteArray) {
    private var position = 0
    val remaining: Int
        get() = bytes.size - position

    fun readValue(depth: Int): RpcValue {
        if (depth > MAX_NESTING_DEPTH) {
            throw VqlCodecException("nesting depth exceeded")
        }
        val tag = readByte()
        return when (tag) {
            TAG_UNDEFINED -> RpcValue.Undefined
            TAG_STRING -> RpcValue.Str(decodeUtf8(readBytes(readLength())))
            TAG_BUFFER -> RpcValue.Bytes(readBytes(readLength()), asVSBuffer = false)
            TAG_VS_BUFFER -> RpcValue.Bytes(readBytes(readLength()), asVSBuffer = true)
            TAG_ARRAY -> {
                val length = readLength()
                if (length > remaining) {
                    throw VqlCodecException("array length $length exceeds remaining bytes $remaining")
                }
                val values = ArrayList<RpcValue>(minOf(length, 1024))
                repeat(length) { values.add(readValue(depth + 1)) }
                RpcValue.Arr(values)
            }
            TAG_OBJECT -> parseJsonValue(decodeUtf8(readBytes(readLength())), depth + 1)
            TAG_INT -> RpcValue.IntValue(readVqlInt())
            else -> throw VqlCodecException("unknown DataType tag: $tag")
        }
    }

    private fun readByte(): Int {
        if (position >= bytes.size) {
            throw VqlCodecException("unexpected end of input at byte $position")
        }
        return bytes[position++].toInt() and 0xff
    }

    private fun readBytes(length: Int): ByteArray {
        if (length > remaining) {
            throw VqlCodecException("length $length exceeds remaining bytes $remaining")
        }
        val start = position
        position += length
        return bytes.copyOfRange(start, position)
    }

    private fun readLength(): Int {
        val length = readVqlInt()
        if (length < 0) throw VqlCodecException("negative VQL length: $length")
        return length
    }

    private fun readVqlInt(): Int {
        var value = 0
        var shift = 0
        for (index in 0 until 5) {
            val byte = readByte()
            if (index == 4) {
                if ((byte and 0xf0) != 0) {
                    throw VqlCodecException("VQL integer out of range")
                }
                return value or ((byte and 0x0f) shl 28)
            }
            value = value or ((byte and 0x7f) shl shift)
            if ((byte and 0x80) == 0) return value
            shift += 7
        }
        throw VqlCodecException("VQL integer out of range")
    }
}

private class JsonParser(private val text: String) {
    private var position = 0

    fun parse(startDepth: Int): RpcValue {
        skipWhitespace()
        val value = parseValue(startDepth)
        skipWhitespace()
        if (position != text.length) fail("trailing characters")
        return value
    }

    private fun parseValue(depth: Int): RpcValue {
        if (depth > MAX_NESTING_DEPTH) fail("nesting depth exceeded")
        val char = peek()
        return when (char) {
            '{' -> parseObject(depth)
            '[' -> parseArray(depth)
            '"' -> RpcValue.Str(parseString())
            't' -> {
                expectLiteral("true")
                RpcValue.Bool(true)
            }
            'f' -> {
                expectLiteral("false")
                RpcValue.Bool(false)
            }
            'n' -> {
                expectLiteral("null")
                RpcValue.Null
            }
            '-' -> parseNumber()
            in '0'..'9' -> parseNumber()
            else -> fail("unexpected character '$char'")
        }
    }

    private fun parseObject(depth: Int): RpcValue {
        position += 1
        skipWhitespace()
        val fields = LinkedHashMap<String, RpcValue>()
        if (peek() == '}') {
            position += 1
            return RpcValue.Obj(fields)
        }
        while (true) {
            skipWhitespace()
            if (peek() != '"') fail("expected object key")
            val key = parseString()
            skipWhitespace()
            if (peek() != ':') fail("expected ':'")
            position += 1
            skipWhitespace()
            fields[key] = parseValue(depth + 1)
            skipWhitespace()
            when (peek()) {
                ',' -> position += 1
                '}' -> {
                    position += 1
                    break
                }
                else -> fail("expected ',' or '}'")
            }
        }
        return decodeJsonMarkerOrObject(fields)
    }

    private fun parseArray(depth: Int): RpcValue {
        position += 1
        skipWhitespace()
        val values = ArrayList<RpcValue>()
        if (peek() == ']') {
            position += 1
            return RpcValue.Arr(values)
        }
        while (true) {
            skipWhitespace()
            values.add(parseValue(depth + 1))
            skipWhitespace()
            when (peek()) {
                ',' -> position += 1
                ']' -> {
                    position += 1
                    break
                }
                else -> fail("expected ',' or ']'")
            }
        }
        return RpcValue.Arr(values)
    }

    private fun parseString(): String {
        if (peek() != '"') fail("expected string")
        position += 1
        val builder = StringBuilder()
        while (position < text.length) {
            val char = text[position++]
            when {
                char == '"' -> return builder.toString()
                char == '\\' -> {
                    if (position >= text.length) fail("unterminated escape")
                    when (val escaped = text[position++]) {
                        '"' -> builder.append('"')
                        '\\' -> builder.append('\\')
                        '/' -> builder.append('/')
                        'b' -> builder.append('\b')
                        'f' -> builder.append('\u000c')
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'u' -> {
                            if (position + 4 > text.length) fail("truncated unicode escape")
                            var value = 0
                            repeat(4) {
                                value = (value shl 4) or hexDigit(text[position++])
                            }
                            builder.append(value.toChar())
                        }
                        else -> fail("invalid escape '\\$escaped'")
                    }
                }
                char.code < 0x20 -> fail("unescaped control character")
                else -> builder.append(char)
            }
        }
        fail("unterminated string")
    }

    private fun parseNumber(): RpcValue {
        val start = position
        if (peek() == '-') position += 1
        if (peek() == '0') {
            position += 1
            if (position < text.length && text[position] in '0'..'9') {
                fail("leading zero in number")
            }
        } else if (peek() in '1'..'9') {
            while (position < text.length && text[position] in '0'..'9') position += 1
        } else {
            fail("invalid number")
        }
        if (position < text.length && text[position] == '.') {
            position += 1
            if (position >= text.length || text[position] !in '0'..'9') {
                fail("invalid fraction")
            }
            while (position < text.length && text[position] in '0'..'9') position += 1
        }
        if (position < text.length && (text[position] == 'e' || text[position] == 'E')) {
            position += 1
            if (position < text.length && (text[position] == '+' || text[position] == '-')) {
                position += 1
            }
            if (position >= text.length || text[position] !in '0'..'9') {
                fail("invalid exponent")
            }
            while (position < text.length && text[position] in '0'..'9') position += 1
        }
        val raw = text.substring(start, position)
        val value = raw.toDoubleOrNull() ?: fail("invalid number")
        if (value == 0.0) return RpcValue.IntValue(0)
        if (value.isFinite() && value == floor(value)) {
            if (value >= Int.MIN_VALUE.toDouble() && value <= Int.MAX_VALUE.toDouble()) {
                return RpcValue.IntValue(value.toInt())
            }
            if (value >= Long.MIN_VALUE.toDouble() && value < Long.MAX_VALUE.toDouble()) {
                return RpcValue.LongValue(value.toLong())
            }
        }
        return RpcValue.DoubleValue(value)
    }

    private fun decodeJsonMarkerOrObject(fields: Map<String, RpcValue>): RpcValue {
        if (fields.size == 2) {
            val marker = fields[NESTED_UINT8_ARRAY_MARKER]
            val base64Value = fields[NESTED_UINT8_ARRAY_BASE64_KEY]
            if (marker == RpcValue.Bool(true) && base64Value is RpcValue.Str) {
                return RpcValue.Bytes(decodeBase64(base64Value.value), asVSBuffer = false)
            }
        }
        return RpcValue.Obj(fields)
    }

    private fun expectLiteral(literal: String) {
        if (!text.startsWith(literal, position)) fail("expected $literal")
        position += literal.length
    }

    private fun skipWhitespace() {
        while (position < text.length && text[position] in JSON_WHITESPACE) position += 1
    }

    private fun peek(): Char {
        if (position >= text.length) fail("unexpected end of input")
        return text[position]
    }

    private fun hexDigit(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> fail("invalid hex digit '$char'")
    }

    private fun fail(message: String): Nothing =
        throw VqlCodecException("malformed JSON at $position: $message")
}

private fun parseJsonValue(text: String, depth: Int): RpcValue =
    JsonParser(text).parse(depth)

private fun encodeUtf8(value: String): ByteArray {
    val output = ByteArrayOutputStream(value.length)
    var index = 0
    while (index < value.length) {
        val code = value[index].code
        val codePoint: Int
        if (code in 0xd800..0xdbff && index + 1 < value.length) {
            val next = value[index + 1].code
            if (next in 0xdc00..0xdfff) {
                codePoint = 0x10000 + ((code - 0xd800) shl 10) + (next - 0xdc00)
                index += 2
            } else {
                codePoint = 0xfffd
                index += 1
            }
        } else if (code in 0xd800..0xdfff) {
            codePoint = 0xfffd
            index += 1
        } else {
            codePoint = code
            index += 1
        }
        when {
            codePoint < 0x80 -> output.write(codePoint)
            codePoint < 0x800 -> {
                output.write(0xc0 or (codePoint ushr 6))
                output.write(0x80 or (codePoint and 0x3f))
            }
            codePoint < 0x10000 -> {
                output.write(0xe0 or (codePoint ushr 12))
                output.write(0x80 or ((codePoint ushr 6) and 0x3f))
                output.write(0x80 or (codePoint and 0x3f))
            }
            else -> {
                output.write(0xf0 or (codePoint ushr 18))
                output.write(0x80 or ((codePoint ushr 12) and 0x3f))
                output.write(0x80 or ((codePoint ushr 6) and 0x3f))
                output.write(0x80 or (codePoint and 0x3f))
            }
        }
    }
    return output.toByteArray()
}

private fun decodeUtf8(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)

private fun encodeBase64(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val builder = StringBuilder(((bytes.size + 2) / 3) * 4)
    var index = 0
    while (index < bytes.size) {
        val a = bytes[index].toInt() and 0xff
        val hasB = index + 1 < bytes.size
        val hasC = index + 2 < bytes.size
        val b = if (hasB) bytes[index + 1].toInt() and 0xff else 0
        val c = if (hasC) bytes[index + 2].toInt() and 0xff else 0
        builder.append(BASE64_ALPHABET[a ushr 2])
        builder.append(BASE64_ALPHABET[((a and 0x03) shl 4) or (b ushr 4)])
        if (hasB) {
            builder.append(BASE64_ALPHABET[((b and 0x0f) shl 2) or (c ushr 6)])
        } else {
            builder.append('=')
        }
        if (hasC) {
            builder.append(BASE64_ALPHABET[c and 0x3f])
        } else {
            builder.append('=')
        }
        index += 3
    }
    return builder.toString()
}

private fun decodeBase64(value: String): ByteArray {
    if (value.isEmpty()) return ByteArray(0)
    if (value.length % 4 != 0) throw VqlCodecException("invalid base64 length")
    val padding = when {
        value.endsWith("==") -> 2
        value.endsWith("=") -> 1
        else -> 0
    }
    val contentLength = value.length - padding
    for (index in 0 until contentLength) {
        if (base64Value(value[index]) < 0) {
            throw VqlCodecException("invalid base64 character")
        }
    }
    for (index in contentLength until value.length) {
        if (value[index] != '=') throw VqlCodecException("invalid base64 padding")
    }
    val output = ByteArray((value.length / 4) * 3 - padding)
    var outputIndex = 0
    var index = 0
    while (index < value.length) {
        val a = base64Value(value[index])
        val b = base64Value(value[index + 1])
        val c = if (value[index + 2] == '=') 0 else base64Value(value[index + 2])
        val d = if (value[index + 3] == '=') 0 else base64Value(value[index + 3])
        val combined = (a shl 18) or (b shl 12) or (c shl 6) or d
        if (outputIndex < output.size) output[outputIndex++] = (combined ushr 16).toByte()
        if (outputIndex < output.size) output[outputIndex++] = ((combined ushr 8) and 0xff).toByte()
        if (outputIndex < output.size) output[outputIndex++] = (combined and 0xff).toByte()
        index += 4
    }
    return output
}

private fun base64Value(char: Char): Int {
    val code = char.code
    return if (code < BASE64_VALUES.size) BASE64_VALUES[code] else -1
}
