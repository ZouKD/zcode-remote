package dev.zcode.remote.terminal

import java.util.Base64
import java.util.Locale
import java.util.zip.CRC32
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TEST_MAX_PHYSICAL_FRAME_BYTES = 1024 * 1024
private const val TEST_MAX_MESSAGE_BYTES = 16 * 1024 * 1024
private const val TEST_MAX_SAFE_INTEGER = 9_007_199_254_740_991L

private val TEST_IDENTITY = RpcBridgeIdentity(
    bridgeSessionId = "bridge-a",
    bridgeGeneration = 2,
    recoveryId = "recovery-a",
)

private class FakeClock(var nowMs: Long = 1_000_000L) {
    fun advance(ms: Long) {
        nowMs += ms
    }
}

private class TransportHarness(
    val identity: RpcBridgeIdentity = TEST_IDENTITY,
    val clock: FakeClock = FakeClock(),
    var sendResult: (JSONObject) -> Boolean = { true },
) {
    val outbound = mutableListOf<JSONObject>()
    val delivered = mutableListOf<ByteArray>()
    val faults = mutableListOf<String>()
    val transport = RpcFrameTransport(
        identity = identity,
        sendPayload = { payload ->
            outbound.add(JSONObject(payload.toString()))
            sendResult(payload)
        },
        onLogicalMessage = { bytes -> delivered.add(bytes.copyOf()) },
        onTransportFault = { reason -> faults.add(reason) },
        clock = { clock.nowMs },
    )

    fun outboundFrames(): List<JSONObject> =
        outbound.filter { it.optString("zcode_type") == "rpc-frame" }

    fun outboundAcks(): List<JSONObject> =
        outbound.filter { it.optString("zcode_type") == "rpc-frame-ack" }
}

private fun utf8(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

private fun JSONObject.jsonKeys(): Set<String> = keys().asSequence().toSet()

private fun patternBytes(size: Int): ByteArray = ByteArray(size) { index -> (index % 251).toByte() }

private fun worstCaseEnvelopeBytes(frame: JSONObject): Int {
    val envelope =
        "{\"type\":\"data\",\"payload\":$frame," +
            "\"client_ts\":$TEST_MAX_SAFE_INTEGER,\"server_ts\":$TEST_MAX_SAFE_INTEGER}"
    return envelope.toByteArray(Charsets.UTF_8).size
}

private fun crc32Hex(bytes: ByteArray): String {
    val crc = CRC32()
    crc.update(bytes)
    return String.format(Locale.US, "%08x", crc.value)
}

private fun rawFrame(
    identity: RpcBridgeIdentity = TEST_IDENTITY,
    seq: Long = 1L,
    messageSeq: Long = 1L,
    fragmentIndex: Int = 0,
    fragmentCount: Int = 1,
    messageBytes: Int = 5,
    checksum: String = "3610a686",
    dataBase64: String = "aGVsbG8=",
): JSONObject {
    val frame = JSONObject()
        .put("zcode_type", "rpc-frame")
        .put("bridgeSessionId", identity.bridgeSessionId)
    identity.bridgeGeneration?.let { frame.put("bridgeGeneration", it) }
    identity.recoveryId?.let { frame.put("recoveryId", it) }
    frame
        .put("seq", seq)
        .put("messageSeq", messageSeq)
        .put("fragmentIndex", fragmentIndex)
        .put("fragmentCount", fragmentCount)
        .put("messageBytes", messageBytes)
        .put("checksum", JSONObject().put("algorithm", "crc32").put("value", checksum))
        .put("dataBase64", dataBase64)
    return frame
}

private fun rawAck(
    identity: RpcBridgeIdentity = TEST_IDENTITY,
    ackMessageSeq: Long = 1L,
): JSONObject {
    val ack = JSONObject()
        .put("zcode_type", "rpc-frame-ack")
        .put("bridgeSessionId", identity.bridgeSessionId)
    identity.bridgeGeneration?.let { ack.put("bridgeGeneration", it) }
    identity.recoveryId?.let { ack.put("recoveryId", it) }
    ack.put("ackMessageSeq", ackMessageSeq)
    return ack
}

private fun manualFragmentedFrames(): List<JSONObject> = listOf(
    rawFrame(
        seq = 1L,
        messageSeq = 1L,
        fragmentIndex = 0,
        fragmentCount = 2,
        messageBytes = 11,
        checksum = "0d4a1185",
        dataBase64 = "aGVsbG8=",
    ),
    rawFrame(
        seq = 2L,
        messageSeq = 1L,
        fragmentIndex = 1,
        fragmentCount = 2,
        messageBytes = 11,
        checksum = "0d4a1185",
        dataBase64 = "IHdvcmxk",
    ),
)

private fun changeDecodedByte(frame: JSONObject): JSONObject {
    val copy = JSONObject(frame.toString())
    val decoded = Base64.getDecoder().decode(copy.getString("dataBase64"))
    decoded[decoded.lastIndex] = (decoded[decoded.lastIndex].toInt() xor 0x01).toByte()
    copy.put("dataBase64", Base64.getEncoder().encodeToString(decoded))
    return copy
}

private fun assertJsonContentEquals(expected: JSONObject, actual: JSONObject) {
    assertEquals("keys mismatch", expected.jsonKeys(), actual.jsonKeys())
    for (key in expected.jsonKeys()) {
        val expectedValue = expected.opt(key)
        val actualValue = actual.opt(key)
        when {
            expectedValue is JSONObject -> {
                assertTrue("expected object at $key", actualValue is JSONObject)
                assertJsonContentEquals(expectedValue, actualValue as JSONObject)
            }
            expectedValue is Number -> {
                assertTrue("expected number at $key", actualValue is Number)
                assertEquals(
                    "number mismatch at $key",
                    expectedValue.toLong(),
                    (actualValue as Number).toLong(),
                )
            }
            else -> assertEquals("value mismatch at $key", expectedValue, actualValue)
        }
    }
}

class RpcFrameTransportTest {
    @Test
    fun singleFrameMessageMatchesTsVectorAndRoundTrips() {
        val sender = TransportHarness()
        val payload = utf8("123456789")
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(payload))

        val frames = sender.outboundFrames()
        assertEquals(1, frames.size)
        val frame = frames.single()
        assertEquals(
            setOf(
                "zcode_type",
                "bridgeSessionId",
                "bridgeGeneration",
                "recoveryId",
                "seq",
                "messageSeq",
                "fragmentIndex",
                "fragmentCount",
                "messageBytes",
                "checksum",
                "dataBase64",
            ),
            frame.jsonKeys(),
        )
        assertEquals("rpc-frame", frame.getString("zcode_type"))
        assertEquals("bridge-a", frame.getString("bridgeSessionId"))
        assertEquals(2, frame.getInt("bridgeGeneration"))
        assertEquals("recovery-a", frame.getString("recoveryId"))
        assertEquals(1L, frame.getLong("seq"))
        assertEquals(1L, frame.getLong("messageSeq"))
        assertEquals(0, frame.getInt("fragmentIndex"))
        assertEquals(1, frame.getInt("fragmentCount"))
        assertEquals(9, frame.getInt("messageBytes"))
        val checksum = frame.getJSONObject("checksum")
        assertEquals(setOf("algorithm", "value"), checksum.jsonKeys())
        assertEquals("crc32", checksum.getString("algorithm"))
        assertEquals("cbf43926", checksum.getString("value"))
        assertEquals("MTIzNDU2Nzg5", frame.getString("dataBase64"))
        assertEquals(342, worstCaseEnvelopeBytes(frame))
        assertTrue(worstCaseEnvelopeBytes(frame) <= TEST_MAX_PHYSICAL_FRAME_BYTES)
        assertTrue(AppPayloadCodec.parseInbound(JSONObject(frame.toString())) is InboundAppPayload.RpcFrame)

        val receiver = TransportHarness()
        assertTrue(receiver.transport.accept(JSONObject(frame.toString())))
        assertEquals(1, receiver.delivered.size)
        assertArrayEquals(payload, receiver.delivered.single())
        assertTrue(receiver.faults.isEmpty())

        val ack = receiver.outboundAcks().single()
        assertEquals(
            setOf(
                "zcode_type",
                "bridgeSessionId",
                "bridgeGeneration",
                "recoveryId",
                "ackMessageSeq",
            ),
            ack.jsonKeys(),
        )
        assertEquals("rpc-frame-ack", ack.getString("zcode_type"))
        assertEquals("bridge-a", ack.getString("bridgeSessionId"))
        assertEquals(2, ack.getInt("bridgeGeneration"))
        assertEquals("recovery-a", ack.getString("recoveryId"))
        assertEquals(1L, ack.getLong("ackMessageSeq"))

        assertTrue(sender.transport.accept(JSONObject(ack.toString())))
        assertTrue(sender.faults.isEmpty())
        assertTrue(sender.transport.replayUnacknowledged())
        assertEquals(1, sender.outboundFrames().size)
    }

    @Test
    fun singleFragmentMessageNearLimitMatchesTsVector() {
        val sender = TransportHarness()
        val payload = patternBytes(600_000)
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(payload))

        val frame = sender.outboundFrames().single()
        assertEquals(1L, frame.getLong("seq"))
        assertEquals(1L, frame.getLong("messageSeq"))
        assertEquals(0, frame.getInt("fragmentIndex"))
        assertEquals(1, frame.getInt("fragmentCount"))
        assertEquals(600_000, frame.getInt("messageBytes"))
        assertEquals("ed8d9412", frame.getJSONObject("checksum").getString("value"))
        assertEquals(800_000, frame.getString("dataBase64").length)
        assertEquals(800_335, worstCaseEnvelopeBytes(frame))
        assertTrue(worstCaseEnvelopeBytes(frame) <= TEST_MAX_PHYSICAL_FRAME_BYTES)

        val receiver = TransportHarness()
        assertTrue(receiver.transport.accept(JSONObject(frame.toString())))
        assertEquals(1, receiver.delivered.size)
        assertArrayEquals(payload, receiver.delivered.single())
    }

    @Test
    fun messageNearOneMiBMatchesTsFragmentationVectorAndReassembles() {
        val sender = TransportHarness()
        val payload = patternBytes(1_000_000)
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(payload))

        val frames = sender.outboundFrames()
        assertEquals(2, frames.size)
        val expectedBase64Lengths = listOf(1_048_240, 285_096)
        val expectedEnvelopeBytes = listOf(1_048_576, 285_432)
        frames.forEachIndexed { index, frame ->
            assertEquals(listOf(1L, 2L)[index], frame.getLong("seq"))
            assertEquals(1L, frame.getLong("messageSeq"))
            assertEquals(index, frame.getInt("fragmentIndex"))
            assertEquals(2, frame.getInt("fragmentCount"))
            assertEquals(1_000_000, frame.getInt("messageBytes"))
            assertEquals("27c442b8", frame.getJSONObject("checksum").getString("value"))
            assertEquals(expectedBase64Lengths[index], frame.getString("dataBase64").length)
            assertEquals(expectedEnvelopeBytes[index], worstCaseEnvelopeBytes(frame))
            assertTrue(worstCaseEnvelopeBytes(frame) <= TEST_MAX_PHYSICAL_FRAME_BYTES)
        }

        val receiver = TransportHarness()
        assertTrue(receiver.transport.accept(JSONObject(frames[0].toString())))
        assertTrue(receiver.delivered.isEmpty())
        assertTrue(receiver.outboundAcks().isEmpty())
        assertTrue(receiver.transport.accept(JSONObject(frames[1].toString())))
        assertEquals(1, receiver.delivered.size)
        assertArrayEquals(payload, receiver.delivered.single())
        val ack = receiver.outboundAcks().single()
        assertEquals(1L, ack.getLong("ackMessageSeq"))
        assertTrue(sender.transport.accept(JSONObject(ack.toString())))
        assertTrue(sender.transport.replayUnacknowledged())
        assertEquals(2, sender.outboundFrames().size)
    }

    @Test
    fun logicalMessageOverOneMiBMatchesTsFragmentationVector() {
        val sender = TransportHarness()
        val payload = patternBytes(2_097_153)
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(payload))

        val frames = sender.outboundFrames()
        assertEquals(3, frames.size)
        val expectedBase64Lengths = listOf(1_048_240, 1_048_240, 699_724)
        val expectedEnvelopeBytes = listOf(1_048_576, 1_048_576, 700_060)
        frames.forEachIndexed { index, frame ->
            assertEquals(listOf(1L, 2L, 3L)[index], frame.getLong("seq"))
            assertEquals(1L, frame.getLong("messageSeq"))
            assertEquals(index, frame.getInt("fragmentIndex"))
            assertEquals(3, frame.getInt("fragmentCount"))
            assertEquals(2_097_153, frame.getInt("messageBytes"))
            assertEquals("79565cf1", frame.getJSONObject("checksum").getString("value"))
            assertEquals(expectedBase64Lengths[index], frame.getString("dataBase64").length)
            assertEquals(expectedEnvelopeBytes[index], worstCaseEnvelopeBytes(frame))
            assertTrue(worstCaseEnvelopeBytes(frame) <= TEST_MAX_PHYSICAL_FRAME_BYTES)
        }

        val receiver = TransportHarness()
        frames.forEachIndexed { index, frame ->
            assertTrue(receiver.transport.accept(JSONObject(frame.toString())))
            assertEquals(if (index == frames.lastIndex) 1 else 0, receiver.delivered.size)
        }
        assertArrayEquals(payload, receiver.delivered.single())
        assertTrue(receiver.faults.isEmpty())
    }

    @Test
    fun crcMismatchOnReassemblyFaultsAndDropsMessage() {
        val receiver = TransportHarness()
        val frames = manualFragmentedFrames()
        assertTrue(receiver.transport.accept(JSONObject(frames[0].toString())))
        assertTrue(receiver.delivered.isEmpty())
        assertTrue(receiver.faults.isEmpty())

        assertTrue(receiver.transport.accept(changeDecodedByte(frames[1])))
        assertTrue(receiver.delivered.isEmpty())
        assertEquals(listOf("remote.rpcFrame.checksumMismatch"), receiver.faults)

        assertFalse(receiver.transport.accept(JSONObject(frames[1].toString())))
        assertEquals(1, receiver.faults.size)
        assertEquals(RpcSendResult.Unavailable, receiver.transport.sendLogicalMessage(utf8("ok")))
        assertFalse(receiver.transport.replayUnacknowledged())
        assertTrue(receiver.outbound.isEmpty())
    }

    @Test
    fun duplicateFramesAreNotDeliveredTwiceAndRetriggerAck() {
        val receiver = TransportHarness()
        val frames = manualFragmentedFrames()
        assertTrue(receiver.transport.accept(JSONObject(frames[0].toString())))
        assertTrue(receiver.transport.accept(JSONObject(frames[0].toString())))
        assertTrue(receiver.delivered.isEmpty())
        assertTrue(receiver.faults.isEmpty())
        assertTrue(receiver.outboundAcks().isEmpty())

        assertTrue(receiver.transport.accept(JSONObject(frames[1].toString())))
        assertEquals(1, receiver.delivered.size)
        assertArrayEquals(utf8("hello world"), receiver.delivered[0])
        assertEquals(1L, receiver.outboundAcks().single().getLong("ackMessageSeq"))

        assertTrue(receiver.transport.accept(JSONObject(frames[0].toString())))
        assertEquals(1, receiver.delivered.size)
        assertEquals(listOf(1L, 1L), receiver.outboundAcks().map { it.getLong("ackMessageSeq") })
        assertTrue(receiver.faults.isEmpty())

        val conflicting = JSONObject(frames[0].toString())
            .put("dataBase64", Base64.getEncoder().encodeToString(utf8("HELLO")))
        assertTrue(receiver.transport.accept(conflicting))
        assertEquals(1, receiver.delivered.size)
        assertEquals(listOf("remote.rpcFrame.conflictingDuplicate"), receiver.faults)
    }

    @Test
    fun outOfOrderFramesFaultWithoutDelivery() {
        val physicalGap = TransportHarness()
        assertTrue(physicalGap.transport.accept(JSONObject(manualFragmentedFrames()[1].toString())))
        assertTrue(physicalGap.delivered.isEmpty())
        assertEquals(listOf("remote.rpcFrame.physicalGap"), physicalGap.faults)
        assertTrue(physicalGap.outbound.isEmpty())

        val messageGap = TransportHarness()
        assertTrue(messageGap.transport.accept(rawFrame(messageSeq = 2L)))
        assertTrue(messageGap.delivered.isEmpty())
        assertEquals(listOf("remote.rpcFrame.messageGap"), messageGap.faults)

        val fragmentGap = TransportHarness()
        val first = rawFrame(
            seq = 1L,
            messageSeq = 1L,
            fragmentIndex = 0,
            fragmentCount = 3,
            messageBytes = 11,
            checksum = "0d4a1185",
            dataBase64 = "aGVsbG8=",
        )
        val third = rawFrame(
            seq = 2L,
            messageSeq = 1L,
            fragmentIndex = 2,
            fragmentCount = 3,
            messageBytes = 11,
            checksum = "0d4a1185",
            dataBase64 = "IHdvcmxk",
        )
        assertTrue(fragmentGap.transport.accept(first))
        assertTrue(fragmentGap.transport.accept(third))
        assertTrue(fragmentGap.delivered.isEmpty())
        assertEquals(listOf("remote.rpcFrame.fragmentGap"), fragmentGap.faults)
    }

    @Test
    fun fragmentMetadataAndChecksumConflictsFault() {
        val frames = manualFragmentedFrames()

        val metadata = TransportHarness()
        assertTrue(metadata.transport.accept(JSONObject(frames[0].toString())))
        assertTrue(
            metadata.transport.accept(JSONObject(frames[1].toString()).put("messageBytes", 12)),
        )
        assertEquals(listOf("remote.rpcFrame.metadataMismatch"), metadata.faults)
        assertTrue(metadata.delivered.isEmpty())

        val checksum = TransportHarness()
        assertTrue(checksum.transport.accept(JSONObject(frames[0].toString())))
        val mismatchedChecksum = JSONObject(frames[1].toString()).apply {
            getJSONObject("checksum").put("value", "00000000")
        }
        assertTrue(checksum.transport.accept(mismatchedChecksum))
        assertEquals(listOf("remote.rpcFrame.checksumMismatch"), checksum.faults)
        assertTrue(checksum.delivered.isEmpty())
    }

    @Test
    fun sequenceNumbersIncrementAcrossFragmentsAndMessages() {
        val sender = TransportHarness()
        val first = utf8("one")
        val second = patternBytes(800_000)
        val third = utf8("three")
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(first))
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(second))
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(third))

        val frames = sender.outboundFrames()
        assertEquals(4, frames.size)
        assertEquals(listOf(1L, 2L, 3L, 4L), frames.map { it.getLong("seq") })
        assertEquals(listOf(1L, 2L, 2L, 3L), frames.map { it.getLong("messageSeq") })
        assertEquals(listOf(0, 0, 1, 0), frames.map { it.getInt("fragmentIndex") })
        assertEquals(listOf(1, 2, 2, 1), frames.map { it.getInt("fragmentCount") })
        assertEquals("7a6c86f1", frames[0].getJSONObject("checksum").getString("value"))
        assertEquals("33063ecd", frames[1].getJSONObject("checksum").getString("value"))
        assertEquals("46c5d8f5", frames[3].getJSONObject("checksum").getString("value"))
        assertEquals(1_048_575, worstCaseEnvelopeBytes(frames[1]))
        assertEquals(18_763, worstCaseEnvelopeBytes(frames[2]))
        frames.forEach { assertTrue(worstCaseEnvelopeBytes(it) <= TEST_MAX_PHYSICAL_FRAME_BYTES) }

        val receiver = TransportHarness()
        frames.forEachIndexed { index, frame ->
            assertTrue(receiver.transport.accept(JSONObject(frame.toString())))
            when (index) {
                0 -> {
                    assertEquals(1, receiver.delivered.size)
                    assertArrayEquals(first, receiver.delivered[0])
                }
                1 -> assertEquals(1, receiver.delivered.size)
                2 -> {
                    assertEquals(2, receiver.delivered.size)
                    assertArrayEquals(second, receiver.delivered[1])
                }
                3 -> {
                    assertEquals(3, receiver.delivered.size)
                    assertArrayEquals(third, receiver.delivered[2])
                }
            }
        }
        assertEquals(
            listOf(1L, 2L, 3L),
            receiver.outboundAcks().map { it.getLong("ackMessageSeq") },
        )
        assertTrue(receiver.faults.isEmpty())

        receiver.outboundAcks().forEach { ack ->
            assertTrue(sender.transport.accept(JSONObject(ack.toString())))
        }
        assertTrue(sender.faults.isEmpty())
        assertTrue(sender.transport.replayUnacknowledged())
        assertEquals(4, sender.outboundFrames().size)
    }

    @Test
    fun cumulativeAckReleasesConfirmedBatches() {
        val sender = TransportHarness()
        listOf(utf8("one"), utf8("ok"), utf8("three")).forEach {
            assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(it))
        }
        val originals = sender.outboundFrames()
        assertEquals(3, originals.size)

        assertTrue(sender.transport.accept(rawAck(ackMessageSeq = 1L)))
        assertTrue(sender.transport.replayUnacknowledged())
        var frames = sender.outboundFrames()
        assertEquals(5, frames.size)
        assertJsonContentEquals(originals[1], frames[3])
        assertJsonContentEquals(originals[2], frames[4])

        assertTrue(sender.transport.accept(rawAck(ackMessageSeq = 2L)))
        assertTrue(sender.transport.replayUnacknowledged())
        frames = sender.outboundFrames()
        assertEquals(6, frames.size)
        assertJsonContentEquals(originals[2], frames[5])

        assertTrue(sender.transport.accept(rawAck(ackMessageSeq = 1L)))
        assertTrue(sender.faults.isEmpty())
        assertTrue(sender.transport.replayUnacknowledged())
        frames = sender.outboundFrames()
        assertEquals(7, frames.size)
        assertJsonContentEquals(originals[2], frames[6])

        assertTrue(sender.transport.accept(rawAck(ackMessageSeq = 3L)))
        assertTrue(sender.transport.replayUnacknowledged())
        assertEquals(7, sender.outboundFrames().size)
        assertTrue(sender.faults.isEmpty())

        val future = TransportHarness()
        assertEquals(RpcSendResult.Sent, future.transport.sendLogicalMessage(utf8("one")))
        assertEquals(RpcSendResult.Sent, future.transport.sendLogicalMessage(utf8("ok")))
        assertTrue(future.transport.accept(rawAck(ackMessageSeq = 3L)))
        assertEquals(listOf("remote.rpcFrame.futureAck"), future.faults)
        assertFalse(future.transport.replayUnacknowledged())
        assertEquals(
            RpcSendResult.Unavailable,
            future.transport.sendLogicalMessage(utf8("three")),
        )
    }

    @Test
    fun replayUnacknowledgedReusesOriginalImmutableContentAndSequences() {
        val sender = TransportHarness()
        sender.sendResult = { payload ->
            payload.put("unexpectedMutation", true)
            true
        }
        val payload = patternBytes(800_000)
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(payload))
        val initial = sender.outboundFrames()
        assertEquals(2, initial.size)

        sender.clock.advance(1_000L)
        assertTrue(sender.transport.replayUnacknowledged())
        val all = sender.outboundFrames()
        assertEquals(4, all.size)
        val replayed = all.subList(2, 4)
        initial.zip(replayed).forEach { (expected, actual) ->
            assertJsonContentEquals(expected, actual)
            assertFalse(actual.has("unexpectedMutation"))
        }
        assertEquals(listOf(1L, 2L), replayed.map { it.getLong("seq") })
        assertEquals(listOf(1L, 1L), replayed.map { it.getLong("messageSeq") })
        assertEquals(
            setOf(
                "zcode_type",
                "bridgeSessionId",
                "bridgeGeneration",
                "recoveryId",
                "seq",
                "messageSeq",
                "fragmentIndex",
                "fragmentCount",
                "messageBytes",
                "checksum",
                "dataBase64",
            ),
            replayed[0].jsonKeys(),
        )

        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(utf8("ok")))
        val next = sender.outboundFrames()[4]
        assertEquals(3L, next.getLong("seq"))
        assertEquals(2L, next.getLong("messageSeq"))
        assertTrue(sender.faults.isEmpty())
    }

    @Test
    fun sendPayloadFailureReturnsUnavailableAndReplayRetries() {
        val sender = TransportHarness()
        sender.sendResult = { false }
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("one")))
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("ok")))
        val failedAttempts = sender.outboundFrames()
        assertEquals(2, failedAttempts.size)
        failedAttempts.forEach { frame ->
            assertEquals(1L, frame.getLong("seq"))
            assertEquals(1L, frame.getLong("messageSeq"))
        }
        assertTrue(sender.faults.isEmpty())

        sender.sendResult = { true }
        assertTrue(sender.transport.replayUnacknowledged())
        val attempts = sender.outboundFrames()
        assertEquals(4, attempts.size)
        assertJsonContentEquals(failedAttempts[0], attempts[2])
        assertEquals(2L, attempts[3].getLong("seq"))
        assertEquals(2L, attempts[3].getLong("messageSeq"))

        assertTrue(sender.transport.accept(rawAck(ackMessageSeq = 2L)))
        assertTrue(sender.transport.replayUnacknowledged())
        assertEquals(4, sender.outboundFrames().size)
        assertTrue(sender.faults.isEmpty())
    }

    @Test
    fun sendPayloadExceptionDegradesOnce() {
        val sender = TransportHarness()
        sender.sendResult = { throw IllegalStateException("socket gone") }
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("one")))
        assertEquals(1, sender.outboundFrames().size)
        assertEquals(listOf("remote.rpcFrame.sendFailed"), sender.faults)

        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("ok")))
        assertFalse(sender.transport.replayUnacknowledged())
        assertFalse(sender.transport.accept(rawFrame()))
        assertEquals(1, sender.faults.size)
        assertEquals(1, sender.outboundFrames().size)
    }

    @Test
    fun pendingAckIsRetriedByReplayUnacknowledged() {
        val receiver = TransportHarness()
        receiver.sendResult = { false }
        assertTrue(receiver.transport.accept(rawFrame()))
        assertEquals(1, receiver.delivered.size)
        assertArrayEquals(utf8("hello"), receiver.delivered.single())
        val firstAck = receiver.outboundAcks().single()
        assertEquals(1L, firstAck.getLong("ackMessageSeq"))
        assertTrue(receiver.faults.isEmpty())

        receiver.sendResult = { true }
        assertTrue(receiver.transport.replayUnacknowledged())
        val acks = receiver.outboundAcks()
        assertEquals(2, acks.size)
        assertJsonContentEquals(firstAck, acks[1])
        assertTrue(receiver.transport.replayUnacknowledged())
        assertEquals(2, receiver.outboundAcks().size)
    }

    @Test
    fun unacknowledgedBatchExpiresAfter45Seconds() {
        val clock = FakeClock(100_000L)
        val sender = TransportHarness(clock = clock)
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(utf8("one")))
        clock.advance(45_000L)
        assertTrue(sender.transport.replayUnacknowledged())
        assertEquals(2, sender.outboundFrames().size)
        assertTrue(sender.faults.isEmpty())

        clock.advance(1L)
        assertFalse(sender.transport.replayUnacknowledged())
        assertEquals(listOf("remote.rpcFrame.replayGraceExceeded"), sender.faults)
        clock.advance(100_000L)
        assertFalse(sender.transport.replayUnacknowledged())
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("ok")))
        assertEquals(1, sender.faults.size)

        val sendClock = FakeClock(200_000L)
        val sender2 = TransportHarness(clock = sendClock)
        assertEquals(RpcSendResult.Sent, sender2.transport.sendLogicalMessage(utf8("one")))
        sendClock.advance(45_001L)
        assertEquals(RpcSendResult.Unavailable, sender2.transport.sendLogicalMessage(utf8("ok")))
        assertEquals(listOf("remote.rpcFrame.replayGraceExceeded"), sender2.faults)
        assertEquals(1, sender2.outboundFrames().size)
    }

    @Test
    fun pendingAckExpiresAfter45Seconds() {
        val clock = FakeClock(300_000L)
        val receiver = TransportHarness(clock = clock)
        receiver.sendResult = { false }
        assertTrue(receiver.transport.accept(rawFrame()))
        assertEquals(1, receiver.delivered.size)
        clock.advance(45_001L)
        assertFalse(receiver.transport.replayUnacknowledged())
        assertEquals(listOf("remote.rpcFrame.ackGraceExceeded"), receiver.faults)
        assertEquals(1, receiver.outboundAcks().size)
        assertEquals(1, receiver.faults.size)
    }

    @Test
    fun partialAssemblyExpiresAfter30Seconds() {
        val clock = FakeClock(400_000L)
        val receiver = TransportHarness(clock = clock)
        val frames = manualFragmentedFrames()
        assertTrue(receiver.transport.accept(JSONObject(frames[0].toString())))
        assertTrue(receiver.faults.isEmpty())

        clock.advance(29_999L)
        assertTrue(receiver.transport.accept(JSONObject(frames[0].toString())))
        assertTrue(receiver.faults.isEmpty())

        clock.advance(1L)
        assertTrue(receiver.transport.accept(JSONObject(frames[1].toString())))
        assertEquals(listOf("remote.rpcFrame.assemblyTimeout"), receiver.faults)
        assertTrue(receiver.delivered.isEmpty())
    }

    @Test
    fun checkDeadlinesRaisesReplayGraceOnceWithoutInboundFrames() {
        val clock = FakeClock(600_000L)
        val sender = TransportHarness(clock = clock)
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(utf8("one")))
        val sentFrames = sender.outboundFrames().size

        clock.advance(45_000L)
        sender.transport.checkDeadlines()
        assertTrue(sender.faults.isEmpty())
        assertEquals(sentFrames, sender.outboundFrames().size)

        clock.advance(1L)
        sender.transport.checkDeadlines()
        assertEquals(listOf("remote.rpcFrame.replayGraceExceeded"), sender.faults)

        clock.advance(100_000L)
        sender.transport.checkDeadlines()
        sender.transport.checkDeadlines()
        assertEquals(1, sender.faults.size)
        assertEquals(sentFrames, sender.outboundFrames().size)
        assertFalse(sender.transport.accept(rawAck(ackMessageSeq = 1L)))
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("two")))
        assertFalse(sender.transport.replayUnacknowledged())
        assertEquals(sentFrames, sender.outboundFrames().size)
    }

    @Test
    fun checkDeadlinesRaisesAckGraceOnceWithoutInboundFrames() {
        val clock = FakeClock(650_000L)
        val receiver = TransportHarness(clock = clock)
        receiver.sendResult = { false }
        assertTrue(receiver.transport.accept(rawFrame()))
        assertEquals(1, receiver.delivered.size)

        clock.advance(45_000L)
        receiver.transport.checkDeadlines()
        assertTrue(receiver.faults.isEmpty())

        clock.advance(1L)
        receiver.transport.checkDeadlines()
        assertEquals(listOf("remote.rpcFrame.ackGraceExceeded"), receiver.faults)
        val ackAttempts = receiver.outboundAcks().size

        clock.advance(100_000L)
        receiver.transport.checkDeadlines()
        assertEquals(1, receiver.faults.size)
        assertEquals(ackAttempts, receiver.outboundAcks().size)
        assertFalse(receiver.transport.accept(rawFrame()))
        assertEquals(RpcSendResult.Unavailable, receiver.transport.sendLogicalMessage(utf8("ok")))
        assertFalse(receiver.transport.replayUnacknowledged())
        assertEquals(ackAttempts, receiver.outboundAcks().size)
    }

    @Test
    fun checkDeadlinesRaisesAssemblyTimeoutOnceWithoutNewFrames() {
        val clock = FakeClock(700_000L)
        val receiver = TransportHarness(clock = clock)
        val frames = manualFragmentedFrames()
        assertTrue(receiver.transport.accept(JSONObject(frames[0].toString())))

        clock.advance(29_999L)
        receiver.transport.checkDeadlines()
        assertTrue(receiver.faults.isEmpty())

        clock.advance(1L)
        receiver.transport.checkDeadlines()
        assertEquals(listOf("remote.rpcFrame.assemblyTimeout"), receiver.faults)
        assertTrue(receiver.delivered.isEmpty())

        clock.advance(1_000L)
        receiver.transport.checkDeadlines()
        assertEquals(1, receiver.faults.size)
        assertFalse(receiver.transport.accept(JSONObject(frames[1].toString())))
        assertTrue(receiver.delivered.isEmpty())
    }

    @Test
    fun checkDeadlinesRaisesSingleFaultWhenBothDeadlinesExpired() {
        val clock = FakeClock(900_000L)
        val transport = TransportHarness(clock = clock)
        assertEquals(RpcSendResult.Sent, transport.transport.sendLogicalMessage(utf8("one")))
        clock.advance(25_000L)
        assertTrue(transport.transport.accept(JSONObject(manualFragmentedFrames()[0].toString())))

        clock.advance(30_000L)
        transport.transport.checkDeadlines()
        assertEquals(listOf("remote.rpcFrame.replayGraceExceeded"), transport.faults)
        assertTrue(transport.delivered.isEmpty())
    }

    @Test
    fun checkDeadlinesContinuesUnsentFramesWithoutReplayingSentFrames() {
        val clock = FakeClock(750_000L)
        val sender = TransportHarness(clock = clock)
        sender.transport.checkDeadlines()
        assertTrue(sender.faults.isEmpty())
        assertTrue(sender.outbound.isEmpty())

        sender.sendResult = { payload -> payload.getLong("seq") == 1L }
        assertEquals(
            RpcSendResult.Unavailable,
            sender.transport.sendLogicalMessage(patternBytes(800_000)),
        )
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("two")))
        val failedAttempts = sender.outboundFrames()
        assertEquals(listOf(1L, 2L, 2L), failedAttempts.map { it.getLong("seq") })

        clock.advance(5_000L)
        sender.transport.checkDeadlines()
        val retriedWhileFailing = sender.outboundFrames()
        assertEquals(listOf(1L, 2L, 2L, 2L), retriedWhileFailing.map { it.getLong("seq") })

        sender.sendResult = { true }
        clock.advance(5_000L)
        sender.transport.checkDeadlines()
        val frames = sender.outboundFrames()
        assertEquals(listOf(1L, 2L, 2L, 2L, 2L, 3L), frames.map { it.getLong("seq") })
        assertEquals(listOf(1L, 1L, 1L, 1L, 1L, 2L), frames.map { it.getLong("messageSeq") })
        assertEquals(1, frames.count { it.getLong("seq") == 1L })
        assertJsonContentEquals(failedAttempts[1], frames[4])
        assertJsonContentEquals(retriedWhileFailing[3], frames[4])
        assertEquals("dHdv", frames[5].getString("dataBase64"))
        assertTrue(sender.faults.isEmpty())

        clock.advance(5_000L)
        sender.transport.checkDeadlines()
        assertEquals(6, sender.outboundFrames().size)

        assertTrue(sender.transport.replayUnacknowledged())
        assertEquals(
            listOf(1L, 2L, 2L, 2L, 2L, 3L, 1L, 2L, 3L),
            sender.outboundFrames().map { it.getLong("seq") },
        )
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(utf8("three")))
        val next = sender.outboundFrames().last()
        assertEquals(4L, next.getLong("seq"))
        assertEquals(3L, next.getLong("messageSeq"))
    }

    @Test
    fun checkDeadlinesRetriesPendingAck() {
        val receiver = TransportHarness(clock = FakeClock(800_000L))
        receiver.sendResult = { false }
        assertTrue(receiver.transport.accept(rawFrame()))
        assertEquals(1, receiver.delivered.size)
        val firstAck = receiver.outboundAcks().single()

        receiver.transport.checkDeadlines()
        assertEquals(2, receiver.outboundAcks().size)
        assertJsonContentEquals(firstAck, receiver.outboundAcks()[1])

        receiver.sendResult = { true }
        receiver.transport.checkDeadlines()
        assertEquals(3, receiver.outboundAcks().size)
        assertJsonContentEquals(firstAck, receiver.outboundAcks()[2])
        receiver.transport.checkDeadlines()
        assertEquals(3, receiver.outboundAcks().size)
        assertTrue(receiver.faults.isEmpty())
    }

    @Test
    fun checkDeadlinesIsSafeAfterDispose() {
        val clock = FakeClock(850_000L)
        val sender = TransportHarness(clock = clock)
        sender.sendResult = { payload -> payload.getLong("seq") == 1L }
        sender.transport.sendLogicalMessage(patternBytes(800_000))
        val senderAttempts = sender.outboundFrames().size
        val receiver = TransportHarness(clock = clock)
        assertTrue(receiver.transport.accept(JSONObject(manualFragmentedFrames()[0].toString())))
        val ackPending = TransportHarness(clock = clock)
        ackPending.sendResult = { false }
        assertTrue(ackPending.transport.accept(rawFrame()))
        val ackAttempts = ackPending.outboundAcks().size

        sender.transport.dispose()
        receiver.transport.dispose()
        ackPending.transport.dispose()
        clock.advance(100_000L)
        sender.transport.checkDeadlines()
        receiver.transport.checkDeadlines()
        ackPending.transport.checkDeadlines()

        assertTrue(sender.faults.isEmpty())
        assertTrue(receiver.faults.isEmpty())
        assertTrue(ackPending.faults.isEmpty())
        assertEquals(senderAttempts, sender.outboundFrames().size)
        assertTrue(receiver.delivered.isEmpty())
        assertEquals(ackAttempts, ackPending.outboundAcks().size)
    }

    @Test
    fun checkDeadlinesIsReentrantSafeFromCallbacks() {
        var nowMs = 1_000_000L
        var checksFromSend = 0
        var checksFromFault = 0
        val faults = mutableListOf<String>()
        lateinit var transport: RpcFrameTransport
        transport = RpcFrameTransport(
            identity = TEST_IDENTITY,
            sendPayload = { _ ->
                checksFromSend += 1
                // 重入的 checkDeadlines 不得引发重发，超出预期发送次数即判定重发环路并快速失败
                check(checksFromSend <= 3) { "reentrant checkDeadlines must not resend frames" }
                transport.checkDeadlines()
                true
            },
            onLogicalMessage = { _ -> transport.checkDeadlines() },
            onTransportFault = { reason ->
                checksFromFault += 1
                transport.checkDeadlines()
                faults.add(reason)
            },
            clock = { nowMs },
        )

        assertEquals(RpcSendResult.Sent, transport.sendLogicalMessage(utf8("one")))
        assertEquals(1, checksFromSend)
        assertTrue(transport.accept(rawFrame()))
        assertTrue(faults.isEmpty())
        assertEquals(RpcSendResult.Sent, transport.sendLogicalMessage(utf8("two")))
        assertEquals(3, checksFromSend)

        nowMs += 45_001L
        transport.checkDeadlines()
        assertEquals(1, checksFromFault)
        assertEquals(listOf("remote.rpcFrame.replayGraceExceeded"), faults)
        assertEquals(3, checksFromSend)
    }

    @Test
    fun oversizeLogicalMessageIsRejectedWithoutConsumingSequence() {
        val sender = TransportHarness()
        assertEquals(
            RpcSendResult.Oversize,
            sender.transport.sendLogicalMessage(ByteArray(TEST_MAX_MESSAGE_BYTES + 1)),
        )
        assertTrue(sender.outbound.isEmpty())
        assertTrue(sender.faults.isEmpty())

        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(utf8("ok")))
        val frame = sender.outboundFrames().single()
        assertEquals(1L, frame.getLong("seq"))
        assertEquals(1L, frame.getLong("messageSeq"))
        assertEquals(2, frame.getInt("messageBytes"))
        assertEquals("79dcdd47", frame.getJSONObject("checksum").getString("value"))
        assertEquals("b2s=", frame.getString("dataBase64"))
    }

    @Test
    fun emptyLogicalMessageFaultsWithoutSending() {
        val sender = TransportHarness()
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(ByteArray(0)))
        assertEquals(listOf("remote.rpcFrame.emptyMessage"), sender.faults)
        assertTrue(sender.outbound.isEmpty())
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("ok")))
        assertEquals(1, sender.faults.size)
    }

    @Test
    fun replayBufferBudgetRejectsBeforeSendingPartialRpc() {
        val sender = TransportHarness()
        val payload = patternBytes(800_000)
        var sentMessages = 0
        repeat(31) {
            assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(payload))
            sentMessages += 1
        }
        val framesBeforeRejection = sender.outboundFrames().size
        assertEquals(62, framesBeforeRejection)

        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(payload))
        assertEquals(listOf("remote.rpcFrame.replayBufferExceeded"), sender.faults)
        assertEquals(framesBeforeRejection, sender.outboundFrames().size)
        assertEquals(31, sentMessages)
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("ok")))
        assertFalse(sender.transport.replayUnacknowledged())
        assertEquals(1, sender.faults.size)
    }

    @Test
    fun disposeStopsSendingReceivingAndReplay() {
        val sender = TransportHarness()
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(utf8("one")))
        val attempted = sender.outboundFrames().size
        val receiver = TransportHarness()
        assertTrue(receiver.transport.accept(JSONObject(manualFragmentedFrames()[0].toString())))

        sender.transport.dispose()
        assertEquals(RpcSendResult.Unavailable, sender.transport.sendLogicalMessage(utf8("ok")))
        assertFalse(sender.transport.replayUnacknowledged())
        assertFalse(sender.transport.accept(JSONObject(manualFragmentedFrames()[0].toString())))
        assertEquals(attempted, sender.outboundFrames().size)
        assertTrue(sender.faults.isEmpty())
        sender.transport.dispose()

        receiver.transport.dispose()
        assertFalse(receiver.transport.accept(JSONObject(manualFragmentedFrames()[1].toString())))
        assertTrue(receiver.delivered.isEmpty())
        assertTrue(receiver.faults.isEmpty())
        assertEquals(RpcSendResult.Unavailable, receiver.transport.sendLogicalMessage(utf8("ok")))
        assertFalse(receiver.transport.replayUnacknowledged())
        receiver.transport.dispose()
    }

    @Test
    fun identityMismatchIsSilentlyDroppedPerSharedAdapter() {
        val receiver = TransportHarness()
        val valid = rawFrame()
        val foreign = listOf(
            JSONObject(valid.toString()).put("bridgeSessionId", "bridge-b"),
            JSONObject(valid.toString()).put("bridgeGeneration", 3),
            JSONObject(valid.toString()).put("recoveryId", "recovery-b"),
            JSONObject(valid.toString()).apply { remove("bridgeGeneration") },
            JSONObject(valid.toString()).apply { remove("recoveryId") },
            JSONObject(valid.toString()).put("bridgeGeneration", JSONObject.NULL),
            JSONObject(valid.toString()).put("bridgeGeneration", "2"),
        )
        foreign.forEach { candidate ->
            assertFalse(receiver.transport.accept(candidate))
        }
        // 身份不匹配有意静默丢弃：与 shared adapter 的 acceptPayload 一致，不触发 fault 或降级
        assertTrue(receiver.faults.isEmpty())
        assertTrue(receiver.delivered.isEmpty())
        assertTrue(receiver.outbound.isEmpty())

        assertFalse(receiver.transport.accept(JSONObject("""{"zcode_type":"bootstrap-request"}""")))
        assertFalse(receiver.transport.accept(JSONObject("""{"bridgeSessionId":"bridge-a"}""")))
        assertTrue(receiver.faults.isEmpty())

        assertTrue(receiver.transport.accept(JSONObject(valid.toString())))
        assertEquals(1, receiver.delivered.size)
        assertArrayEquals(utf8("hello"), receiver.delivered.single())
    }

    @Test
    fun identityWithoutOptionalFieldsOmitsThemFromFramesAndAcks() {
        val identity = RpcBridgeIdentity("bridge-only")
        val sender = TransportHarness(identity = identity)
        assertEquals(RpcSendResult.Sent, sender.transport.sendLogicalMessage(utf8("hello")))
        val frame = sender.outboundFrames().single()
        assertEquals(
            setOf(
                "zcode_type",
                "bridgeSessionId",
                "seq",
                "messageSeq",
                "fragmentIndex",
                "fragmentCount",
                "messageBytes",
                "checksum",
                "dataBase64",
            ),
            frame.jsonKeys(),
        )
        assertFalse(frame.has("bridgeGeneration"))
        assertFalse(frame.has("recoveryId"))
        assertEquals(294, worstCaseEnvelopeBytes(frame))

        val receiver = TransportHarness(identity = identity)
        assertTrue(receiver.transport.accept(JSONObject(frame.toString())))
        assertArrayEquals(utf8("hello"), receiver.delivered.single())
        val ack = receiver.outboundAcks().single()
        assertEquals(setOf("zcode_type", "bridgeSessionId", "ackMessageSeq"), ack.jsonKeys())
        assertFalse(receiver.transport.accept(rawFrame(identity = TEST_IDENTITY)))
        assertTrue(receiver.faults.isEmpty())
    }

    @Test
    fun malformedPayloadsWithMatchingIdentityFaultOnce() {
        val base = rawFrame()
        fun mutated(block: JSONObject.() -> Unit): JSONObject =
            JSONObject(base.toString()).apply(block)

        val malformed = listOf(
            "extra" to mutated { put("extra", true) },
            "missing messageSeq" to mutated { remove("messageSeq") },
            "zero seq" to mutated { put("seq", 0) },
            "negative seq" to mutated { put("seq", -1) },
            "string seq" to mutated { put("seq", "1") },
            "zero messageSeq" to mutated { put("messageSeq", 0) },
            "fragment index out of range" to mutated { put("fragmentIndex", 1) },
            "zero fragment count" to mutated { put("fragmentCount", 0) },
            "fragment count over limit" to mutated { put("fragmentCount", 65) },
            "fragment count over bytes" to mutated {
                put("messageBytes", 1)
                put("fragmentCount", 2)
            },
            "message bytes zero" to mutated { put("messageBytes", 0) },
            "message bytes over limit" to mutated {
                put("messageBytes", TEST_MAX_MESSAGE_BYTES + 1)
                put("fragmentCount", 1)
            },
            "fragment index not int" to mutated { put("fragmentIndex", 0.5) },
            "checksum algorithm" to mutated { getJSONObject("checksum").put("algorithm", "sha256") },
            "checksum uppercase" to mutated {
                getJSONObject("checksum").put("value", "CBF43926")
            },
            "checksum short" to mutated { getJSONObject("checksum").put("value", "cbf4392") },
            "checksum extra" to mutated { getJSONObject("checksum").put("extra", "x") },
            "checksum not object" to mutated { put("checksum", "crc32:cbf43926") },
            "missing dataBase64" to mutated { remove("dataBase64") },
            "bad dataBase64" to mutated { put("dataBase64", "not-base64!!") },
            "non canonical base64" to mutated { put("dataBase64", "aGVsbG8") },
            "short dataBase64" to mutated { put("dataBase64", "AA") },
            "whitespace dataBase64" to mutated { put("dataBase64", "aGVsbG8=\n") },
        )
        malformed.forEach { (label, payload) ->
            val receiver = TransportHarness()
            assertTrue("expected accept true for $label", receiver.transport.accept(payload))
            assertEquals(
                "expected invalidPayload for $label",
                listOf("remote.rpcFrame.invalidPayload"),
                receiver.faults,
            )
            assertTrue("expected no delivery for $label", receiver.delivered.isEmpty())
            assertTrue("expected no send for $label", receiver.outbound.isEmpty())
            assertFalse(
                "expected degraded for $label",
                receiver.transport.accept(JSONObject(payload.toString())),
            )
            assertEquals("expected single fault for $label", 1, receiver.faults.size)
        }

        val ackMalformed = listOf(
            "ack extra" to rawAck().put("extra", true),
            "ack missing" to JSONObject(
                """{"zcode_type":"rpc-frame-ack","bridgeSessionId":"bridge-a","bridgeGeneration":2,"recoveryId":"recovery-a"}""",
            ),
            "ack zero" to rawAck(ackMessageSeq = 0L),
            "ack string" to JSONObject(rawAck().toString()).put("ackMessageSeq", "1"),
            "ack null" to JSONObject(rawAck().toString()).apply {
                remove("ackMessageSeq")
                put("ackMessageSeq", JSONObject.NULL)
            },
        )
        ackMalformed.forEach { (label, payload) ->
            val receiver = TransportHarness()
            assertTrue("expected accept true for $label", receiver.transport.accept(payload))
            assertEquals(
                "expected invalidPayload for $label",
                listOf("remote.rpcFrame.invalidPayload"),
                receiver.faults,
            )
            assertTrue("expected no send for $label", receiver.outbound.isEmpty())
        }
    }

    @Test
    fun oversizedInboundEnvelopeFaults() {
        val bytes = ByteArray(786_432)
        val dataBase64 = Base64.getEncoder().encodeToString(bytes)
        assertEquals(1_048_576, dataBase64.length)
        val frame = rawFrame(
            messageBytes = bytes.size,
            checksum = crc32Hex(bytes),
            dataBase64 = dataBase64,
        )
        assertTrue(worstCaseEnvelopeBytes(frame) > TEST_MAX_PHYSICAL_FRAME_BYTES)

        val receiver = TransportHarness()
        assertTrue(receiver.transport.accept(frame))
        assertEquals(listOf("remote.rpcFrame.envelopeTooLarge"), receiver.faults)
        assertTrue(receiver.delivered.isEmpty())
    }

    @Test
    fun reentrantAckDuringSendIsQueuedUntilFrameIsSettled() {
        val outbound = mutableListOf<JSONObject>()
        val faults = mutableListOf<String>()
        lateinit var transport: RpcFrameTransport
        var acceptedAck: Boolean? = null
        transport = RpcFrameTransport(
            identity = TEST_IDENTITY,
            sendPayload = { payload ->
                outbound.add(JSONObject(payload.toString()))
                if (payload.optString("zcode_type") == "rpc-frame") {
                    acceptedAck = transport.accept(rawAck(ackMessageSeq = 1L))
                }
                true
            },
            onLogicalMessage = { _ -> },
            onTransportFault = { reason -> faults.add(reason) },
            clock = { 500_000L },
        )

        assertEquals(RpcSendResult.Sent, transport.sendLogicalMessage(utf8("one")))
        assertEquals(true, acceptedAck)
        assertEquals(1, outbound.size)
        assertTrue(faults.isEmpty())
        assertTrue(transport.replayUnacknowledged())
        assertEquals(1, outbound.size)
    }

    @Test
    fun lengthMismatchFaults() {
        val receiver = TransportHarness()
        val first = rawFrame(
            seq = 1L,
            messageSeq = 1L,
            fragmentIndex = 0,
            fragmentCount = 2,
            messageBytes = 11,
            checksum = "0d4a1185",
            dataBase64 = "aGVsbG8=",
        )
        val second = rawFrame(
            seq = 2L,
            messageSeq = 1L,
            fragmentIndex = 1,
            fragmentCount = 2,
            messageBytes = 11,
            checksum = "0d4a1185",
            dataBase64 = "d29ybGQ=",
        )
        assertTrue(receiver.transport.accept(first))
        assertTrue(receiver.transport.accept(second))
        assertTrue(receiver.delivered.isEmpty())
        assertEquals(listOf("remote.rpcFrame.lengthMismatch"), receiver.faults)
    }

    @Test
    fun invalidIdentityIsRejected() {
        val invalid = listOf(
            RpcBridgeIdentity(""),
            RpcBridgeIdentity("bad id"),
            RpcBridgeIdentity("bridge-a", -1),
            RpcBridgeIdentity("bridge-a", 1, "bad id"),
            RpcBridgeIdentity("x".repeat(257)),
        )
        invalid.forEach { identity ->
            var threw = false
            try {
                RpcFrameTransport(identity, { _ -> true }, { _ -> }, { _ -> })
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("expected rejection for $identity", threw)
        }
    }
}
