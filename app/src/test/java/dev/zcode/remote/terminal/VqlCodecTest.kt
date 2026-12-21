package dev.zcode.remote.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VqlCodecTest {
    private data class GoldenCase(
        val label: String,
        val value: RpcValue,
        val hex: String,
    )

    private val goldenCases = listOf(
        GoldenCase("undefined", RpcValue.Undefined, "00"),
        GoldenCase("string ascii", RpcValue.Str("abc"), "0103616263"),
        GoldenCase("string empty", RpcValue.Str(""), "0100"),
        GoldenCase("string utf8", RpcValue.Str("你好"), "0106e4bda0e5a5bd"),
        GoldenCase("int 0", RpcValue.IntValue(0), "0600"),
        GoldenCase("int 127", RpcValue.IntValue(127), "067f"),
        GoldenCase("int 128", RpcValue.IntValue(128), "068001"),
        GoldenCase("int -1", RpcValue.IntValue(-1), "06ffffffff0f"),
        GoldenCase("int max", RpcValue.IntValue(Int.MAX_VALUE), "06ffffffff07"),
        GoldenCase("int min", RpcValue.IntValue(Int.MIN_VALUE), "068080808008"),
        GoldenCase(
            "bytes buffer",
            RpcValue.Bytes(byteArrayOf(0, 1, 0xff.toByte())),
            "02030001ff",
        ),
        GoldenCase(
            "bytes vsbuffer",
            RpcValue.Bytes(byteArrayOf(0, 1, 0xff.toByte()), asVSBuffer = true),
            "03030001ff",
        ),
        GoldenCase("bytes empty", RpcValue.Bytes(ByteArray(0)), "0200"),
        GoldenCase("array empty", RpcValue.Arr(emptyList()), "0400"),
        GoldenCase(
            "array nested with undefined",
            RpcValue.Arr(
                listOf(
                    RpcValue.IntValue(1),
                    RpcValue.Str("two"),
                    RpcValue.Undefined,
                    RpcValue.Arr(listOf(RpcValue.IntValue(3))),
                ),
            ),
            "04040601010374776f0004010603",
        ),
        GoldenCase("object empty", RpcValue.Obj(emptyMap()), "05027b7d"),
        GoldenCase(
            "object with json scalars",
            RpcValue.Obj(
                linkedMapOf(
                    "b" to RpcValue.Str("two"),
                    "a" to RpcValue.IntValue(1),
                    "c" to RpcValue.Arr(
                        listOf(
                            RpcValue.Bool(true),
                            RpcValue.Null,
                            RpcValue.DoubleValue(1.5),
                        ),
                    ),
                ),
            ),
            "05257b2262223a2274776f222c2261223a312c2263223a5b747275652c6e756c6c2c312e355d7d",
        ),
        GoldenCase(
            "object undefined field omitted",
            RpcValue.Obj(linkedMapOf("a" to RpcValue.Undefined, "b" to RpcValue.IntValue(2))),
            "05077b2262223a327d",
        ),
        GoldenCase(
            "object json escaping",
            RpcValue.Obj(
                linkedMapOf(
                    "s" to RpcValue.Str("a\"b\\c\n\t\u0001"),
                    "u" to RpcValue.Str("😀é中"),
                    "slash" to RpcValue.Str("a/b"),
                ),
            ),
            "05377b2273223a22615c22625c5c635c6e5c745c7530303031222c2275223a22f09f9880c3a9e4b8ad222c22736c617368223a22612f62227d",
        ),
        GoldenCase(
            "object nested structure",
            RpcValue.Obj(
                linkedMapOf(
                    "z" to RpcValue.Arr(
                        listOf(
                            RpcValue.Bool(true),
                            RpcValue.Bool(false),
                            RpcValue.Null,
                            RpcValue.DoubleValue(1.5),
                            RpcValue.Obj(linkedMapOf("k" to RpcValue.Str("v"))),
                        ),
                    ),
                    "a" to RpcValue.IntValue(-7),
                    "m" to RpcValue.Bytes(byteArrayOf(1, 2, 3)),
                ),
            ),
            "056a7b227a223a5b747275652c66616c73652c6e756c6c2c312e352c7b226b223a2276227d5d2c2261223a2d372c226d223a7b225f5f7a636f64655f7270635f6e65737465645f75696e743861727261795f7631223a747275652c22626173653634223a2241514944227d7d",
        ),
        GoldenCase(
            "object key ordering",
            RpcValue.Obj(
                linkedMapOf(
                    "10" to RpcValue.Str("ten"),
                    "2" to RpcValue.Str("two"),
                    "b" to RpcValue.IntValue(1),
                    "01" to RpcValue.Str("x"),
                    "-1" to RpcValue.Str("neg"),
                ),
            ),
            "05307b2232223a2274776f222c223130223a2274656e222c2262223a312c223031223a2278222c222d31223a226e6567227d",
        ),
        GoldenCase(
            "object json only fields",
            RpcValue.Obj(
                linkedMapOf(
                    "ok" to RpcValue.Bool(true),
                    "n" to RpcValue.Null,
                    "ts" to RpcValue.LongValue(1700000000000L),
                    "ratio" to RpcValue.DoubleValue(1.5),
                ),
            ),
            "05337b226f6b223a747275652c226e223a6e756c6c2c227473223a313730303030303030303030302c22726174696f223a312e357d",
        ),
        GoldenCase(
            "array json only scalars",
            RpcValue.Arr(
                listOf(
                    RpcValue.Bool(true),
                    RpcValue.Bool(false),
                    RpcValue.Null,
                    RpcValue.LongValue(1700000000000L),
                    RpcValue.DoubleValue(1.5),
                ),
            ),
            "0405050474727565050566616c736505046e756c6c050d313730303030303030303030300503312e35",
        ),
        GoldenCase("null top level", RpcValue.Null, "05046e756c6c"),
        GoldenCase("bool top level", RpcValue.Bool(true), "050474727565"),
        GoldenCase("double top level", RpcValue.DoubleValue(1.5), "0503312e35"),
        GoldenCase(
            "long top level",
            RpcValue.LongValue(2147483648L),
            "050a32313437343833363438",
        ),
        GoldenCase(
            "nested vsbuffer json shape",
            RpcValue.Obj(linkedMapOf("d" to RpcValue.Bytes(byteArrayOf(1, 2, 3), asVSBuffer = true))),
            "05597b2264223a7b22627566666572223a7b225f5f7a636f64655f7270635f6e65737465645f75696e743861727261795f7631223a747275652c22626173653634223a2241514944227d2c22627974654c656e677468223a337d7d",
        ),
        GoldenCase(
            "string 128 bytes",
            RpcValue.Str("a".repeat(128)),
            "018001" + "61".repeat(128),
        ),
    )

    @Test
    fun serializeMatchesTsGoldenVectors() {
        goldenCases.forEach { case ->
            assertEquals(
                "serialize ${case.label}",
                case.hex,
                hex(VqlCodec.serialize(case.value)),
            )
        }
    }

    @Test
    fun deserializeMatchesTsGoldenVectors() {
        val expectedByLabel = goldenCases.associate { case ->
            val expected = when (case.label) {
                "object undefined field omitted" ->
                    RpcValue.Obj(linkedMapOf("b" to RpcValue.IntValue(2)))
                "nested vsbuffer json shape" ->
                    RpcValue.Obj(
                        linkedMapOf(
                            "d" to RpcValue.Obj(
                                linkedMapOf(
                                    "buffer" to RpcValue.Bytes(byteArrayOf(1, 2, 3)),
                                    "byteLength" to RpcValue.IntValue(3),
                                ),
                            ),
                        ),
                    )
                else -> case.value
            }
            case.label to expected
        }
        goldenCases.forEach { case ->
            assertEquals(
                "deserialize ${case.label}",
                expectedByLabel[case.label],
                VqlCodec.deserialize(bytes(case.hex)),
            )
        }
    }

    @Test
    fun jsonOnlyValuesRoundTripThroughObjectTag() {
        val value = RpcValue.Obj(
            linkedMapOf(
                "ok" to RpcValue.Bool(true),
                "off" to RpcValue.Bool(false),
                "n" to RpcValue.Null,
                "ts" to RpcValue.LongValue(1700000000000L),
                "ratio" to RpcValue.DoubleValue(1.5),
            ),
        )
        assertEquals(value, VqlCodec.deserialize(VqlCodec.serialize(value)))

        val array = RpcValue.Arr(
            listOf(
                RpcValue.Bool(false),
                RpcValue.Null,
                RpcValue.LongValue(1700000000000L),
                RpcValue.DoubleValue(1.5),
            ),
        )
        assertEquals(array, VqlCodec.deserialize(VqlCodec.serialize(array)))
    }

    @Test
    fun intVqlBoundariesMatchTs() {
        val vectors = listOf(
            0 to "0600",
            1 to "0601",
            -1 to "06ffffffff0f",
            127 to "067f",
            128 to "068001",
            16383 to "06ff7f",
            16384 to "06808001",
            2097151 to "06ffff7f",
            2097152 to "0680808001",
            -128 to "0680ffffff0f",
            -129 to "06fffeffff0f",
            Int.MAX_VALUE to "06ffffffff07",
            Int.MIN_VALUE to "068080808008",
        )
        vectors.forEach { (value, expectedHex) ->
            val encoded = VqlCodec.serialize(RpcValue.IntValue(value))
            assertEquals("serialize int $value", expectedHex, hex(encoded))
            assertEquals(RpcValue.IntValue(value), VqlCodec.deserialize(encoded))
        }
    }

    @Test
    fun longStringLengthVqlBoundary() {
        val value127 = RpcValue.Str("a".repeat(127))
        assertEquals("017f" + "61".repeat(127), hex(VqlCodec.serialize(value127)))
        assertEquals(value127, VqlCodec.deserialize(VqlCodec.serialize(value127)))

        val value128 = RpcValue.Str("a".repeat(128))
        assertEquals("018001" + "61".repeat(128), hex(VqlCodec.serialize(value128)))
        assertEquals(value128, VqlCodec.deserialize(VqlCodec.serialize(value128)))
    }

    @Test
    fun bufferAndVSBufferTagsRoundTrip() {
        val raw = byteArrayOf(0, 1, 127, 0x80.toByte(), 0xff.toByte())
        val bufferValue = RpcValue.Bytes(raw, asVSBuffer = false)
        val bufferEncoded = VqlCodec.serialize(bufferValue)
        assertEquals(0x02, bufferEncoded[0].toInt())
        assertEquals(bufferValue, VqlCodec.deserialize(bufferEncoded))

        val vsBufferValue = RpcValue.Bytes(raw, asVSBuffer = true)
        val vsBufferEncoded = VqlCodec.serialize(vsBufferValue)
        assertEquals(0x03, vsBufferEncoded[0].toInt())
        assertEquals(vsBufferValue, VqlCodec.deserialize(vsBufferEncoded))
    }

    @Test
    fun nestedArrayObjectStructureRoundTrips() {
        val value = RpcValue.Obj(
            linkedMapOf(
                "list" to RpcValue.Arr(
                    listOf(
                        RpcValue.IntValue(-7),
                        RpcValue.Str("x"),
                        RpcValue.Null,
                        RpcValue.Arr(
                            listOf(
                                RpcValue.Bytes(byteArrayOf(1, 2, 3)),
                                RpcValue.Bool(true),
                            ),
                        ),
                    ),
                ),
                "nested" to RpcValue.Obj(
                    linkedMapOf(
                        "ts" to RpcValue.LongValue(1700000000123L),
                        "ok" to RpcValue.Bool(false),
                    ),
                ),
            ),
        )
        val decoded = VqlCodec.deserialize(VqlCodec.serialize(value))
        assertEquals(value, decoded)

        val topLevelArray = RpcValue.Arr(
            listOf(
                RpcValue.Bytes(byteArrayOf(4, 5), asVSBuffer = true),
                RpcValue.Undefined,
                RpcValue.IntValue(3),
            ),
        )
        assertEquals(topLevelArray, VqlCodec.deserialize(VqlCodec.serialize(topLevelArray)))
    }

    @Test
    fun objectFieldOrderMatchesTsAndDecodedOrderFollowsJson() {
        val value = RpcValue.Obj(
            linkedMapOf(
                "10" to RpcValue.Str("ten"),
                "2" to RpcValue.Str("two"),
                "b" to RpcValue.IntValue(1),
                "01" to RpcValue.Str("x"),
                "-1" to RpcValue.Str("neg"),
            ),
        )
        val decoded = VqlCodec.deserialize(VqlCodec.serialize(value)) as RpcValue.Obj
        assertEquals(listOf("2", "10", "b", "01", "-1"), decoded.fields.keys.toList())
        assertEquals(value, decoded)
    }

    @Test
    fun serializeValuesMatchesTsSequentialSerialization() {
        val values = listOf(
            RpcValue.Arr(listOf(RpcValue.IntValue(200), RpcValue.Str("x"))),
            RpcValue.Undefined,
            RpcValue.Obj(linkedMapOf("ok" to RpcValue.Bool(true))),
        )
        val expectedHex = "040206c80101017800050b7b226f6b223a747275657d"
        val encoded = VqlCodec.serializeValues(values)
        assertEquals(expectedHex, hex(encoded))
        assertEquals(values, VqlCodec.deserializeValues(encoded))

        val concatenated = values.fold(ByteArray(0)) { acc, value ->
            acc + VqlCodec.serialize(value)
        }
        assertEquals(hex(concatenated), hex(encoded))

        assertEquals(0, VqlCodec.serializeValues(emptyList()).size)
        assertEquals(emptyList<RpcValue>(), VqlCodec.deserializeValues(ByteArray(0)))
    }

    @Test
    fun malformedInputsAreRejected() {
        val malformed = listOf(
            "empty input" to ByteArray(0),
            "unknown tag 7" to bytes("07"),
            "unknown tag ff" to bytes("ff"),
            "truncated value" to bytes("01"),
            "truncated vql length" to bytes("0180"),
            "negative string length" to bytes("01ffffffff0f"),
            "string length past end" to bytes("01056162"),
            "array length past remaining" to bytes("0405"),
            "array truncated element" to bytes("040101"),
            "object length past end" to bytes("05056162"),
            "object malformed json" to objectTagBytes("{"),
            "object trailing json" to objectTagBytes("true x"),
            "object marker invalid base64" to objectTagBytes(
                """{"__zcode_rpc_nested_uint8array_v1":true,"base64":"***"}""",
            ),
            "vql int overlong" to bytes("06808080808000"),
            "vql int overflow" to bytes("06ffffffff1f"),
            "trailing bytes after value" to bytes("0000"),
        )
        malformed.forEach { (label, input) ->
            assertThrows("expected rejection for $label", VqlCodecException::class.java) {
                VqlCodec.deserialize(input)
            }
        }
        assertThrows(VqlCodecException::class.java) {
            VqlCodec.deserializeValues(bytes("0001"))
        }

        val validButExtraMarkerField = objectTagBytes(
            """{"__zcode_rpc_nested_uint8array_v1":true,"base64":"AQID","extra":1}""",
        )
        val decoded = VqlCodec.deserialize(validButExtraMarkerField)
        assertTrue(decoded is RpcValue.Obj)
    }

    @Test
    fun deeplyNestedInputIsRejectedWithoutStackOverflow() {
        val depth = 600
        val encoded = ByteArray(depth * 2 + 1)
        var index = 0
        repeat(depth) {
            encoded[index++] = 0x04
            encoded[index++] = 0x01
        }
        encoded[index] = 0x00
        assertThrows(VqlCodecException::class.java) {
            VqlCodec.deserialize(encoded)
        }
    }

    private fun objectTagBytes(json: String): ByteArray {
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val out = ArrayList<Byte>(jsonBytes.size + 6)
        out.add(0x05)
        var value = jsonBytes.size
        if (value == 0) {
            out.add(0)
        } else {
            while (value != 0) {
                var byte = value and 0x7f
                value = value ushr 7
                if (value != 0) byte = byte or 0x80
                out.add(byte.toByte())
            }
        }
        jsonBytes.forEach { out.add(it) }
        return out.toByteArray()
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }

    private fun bytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex must have even length" }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
