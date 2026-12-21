package dev.zcode.remote.terminal

import java.math.BigDecimal
import java.math.BigInteger
import java.util.Locale
import java.util.zip.CRC32
import org.json.JSONObject

data class RpcBridgeIdentity(
    val bridgeSessionId: String,
    val bridgeGeneration: Int? = null,
    val recoveryId: String? = null,
)

sealed interface RpcSendResult {
    data object Sent : RpcSendResult

    data object Oversize : RpcSendResult

    data object Unavailable : RpcSendResult
}

/** rpc-frame 双向传输：分片、CRC32 重组、cumulative ACK、重放与 45 秒期限。 */
class RpcFrameTransport(
    private val identity: RpcBridgeIdentity,
    private val sendPayload: (JSONObject) -> Boolean,
    private val onLogicalMessage: (ByteArray) -> Unit,
    private val onTransportFault: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    private var disposed = false
    private var degraded = false

    private val outboundBatches = ArrayDeque<OutboundBatch>()
    private val queuedInbound = ArrayDeque<JSONObject>()
    private var pendingAckMessageSeq: Long? = null
    private var pendingAckQueuedAt: Long? = null
    private var nextPhysicalSeq = 1L
    private var nextMessageSeq = 1L
    private var highestFullySentMessageSeq = 0L
    private var lastAckedMessageSeq = 0L
    private var unacknowledgedByteCount = 0L
    private var flushing = false
    private var outboundCallDepth = 0

    private var expectedPhysicalSeq = 1L
    private var expectedMessageSeq = 1L
    private var lastCompletedMessageSeq = 0L
    private var physicalSequenceExhausted = false
    private var messageSequenceExhausted = false
    private var settledFrameFingerprintsBySeq: Map<Long, FrameFingerprint> = emptyMap()
    private var activeAssembly: ActiveAssembly? = null

    init {
        require(validTransportId(identity.bridgeSessionId)) {
            "remote.rpcFrame.invalidIdentity"
        }
        identity.bridgeGeneration?.let { generation ->
            require(generation >= 0) { "remote.rpcFrame.invalidIdentity" }
        }
        identity.recoveryId?.let { recoveryId ->
            require(validTransportId(recoveryId)) { "remote.rpcFrame.invalidIdentity" }
        }
    }

    fun accept(payload: JSONObject): Boolean = synchronized(lock) { acceptLocked(payload) }

    fun sendLogicalMessage(bytes: ByteArray): RpcSendResult =
        synchronized(lock) { sendLogicalMessageLocked(bytes) }

    fun replayUnacknowledged(): Boolean = synchronized(lock) { replayUnacknowledgedLocked() }

    fun dispose() {
        synchronized(lock) {
            if (disposed) return
            disposed = true
            outboundBatches.clear()
            queuedInbound.clear()
            pendingAckMessageSeq = null
            pendingAckQueuedAt = null
            unacknowledgedByteCount = 0L
            activeAssembly = null
        }
    }

    private fun acceptLocked(payload: JSONObject): Boolean {
        if (disposed || degraded) return false
        val type = payload.opt("zcode_type") as? String
        if (type != "rpc-frame" && type != "rpc-frame-ack") return false
        // 身份不匹配有意静默丢弃且不 fault/降级，与 shared adapter 的 acceptPayload -> rawIdentityMatches 一致
        if (!rawIdentityMatches(payload)) return false
        if (checkDeadline()) return true
        if (outboundCallDepth > 0) {
            queuedInbound.addLast(payload)
            return true
        }
        processInbound(payload)
        return true
    }

    private fun sendLogicalMessageLocked(bytes: ByteArray): RpcSendResult {
        if (disposed || degraded) return RpcSendResult.Unavailable
        if (checkDeadline()) return RpcSendResult.Unavailable
        if (bytes.isEmpty()) {
            enterDegraded("remote.rpcFrame.emptyMessage")
            return RpcSendResult.Unavailable
        }
        if (bytes.size > MAX_MESSAGE_BYTES) return RpcSendResult.Oversize
        val frames = try {
            encodeMessage(bytes, nextPhysicalSeq, nextMessageSeq)
        } catch (error: EncodingFailure) {
            enterDegraded(error.reasonCode)
            return RpcSendResult.Unavailable
        } catch (_: Exception) {
            enterDegraded("remote.rpcFrame.encodingFailed")
            return RpcSendResult.Unavailable
        }
        val outerBytes = frames.fold(0L) { total, frame ->
            total + frame.envelopeBytes(identity).toLong()
        }
        // 首片发送前对整批 outer bytes 做 admission，避免对端留下半条 RPC
        if (unacknowledgedByteCount + outerBytes > REPLAY_BUFFER_MAX_BYTES) {
            enterDegraded("remote.rpcFrame.replayBufferExceeded")
            return RpcSendResult.Unavailable
        }
        outboundBatches.addLast(
            OutboundBatch(
                messageSeq = nextMessageSeq,
                frames = frames,
                outerBytes = outerBytes,
                queuedAt = clock(),
            ),
        )
        unacknowledgedByteCount += outerBytes
        nextMessageSeq += 1
        nextPhysicalSeq = frames.last().seq + 1
        val flushed = flushPendingFrames()
        return if (!disposed && !degraded && flushed) {
            RpcSendResult.Sent
        } else {
            RpcSendResult.Unavailable
        }
    }

    private fun replayUnacknowledgedLocked(): Boolean {
        if (disposed || degraded) return false
        if (checkDeadline()) return false
        for (batch in outboundBatches) {
            batch.nextFrameIndex = 0
        }
        return flushPendingFrames()
    }

    /** 由心跳周期驱动：检查 45 秒期限与 30 秒装配超时，并续发未发完的帧（已发帧不重放） */
    fun checkDeadlines() {
        synchronized(lock) {
            if (disposed || degraded) return
            if (checkDeadline()) return
            if (assemblyExpired(clock())) {
                enterDegraded("remote.rpcFrame.assemblyTimeout")
                return
            }
            flushPendingFrames()
        }
    }

    private fun flushPendingFrames(): Boolean {
        if (disposed || degraded || checkDeadline()) return false
        if (flushing) return false
        flushing = true
        var locallyDrained = true
        try {
            while (!disposed && !degraded) {
                if (checkDeadline()) {
                    locallyDrained = false
                    break
                }
                val pendingAck = pendingAckMessageSeq
                if (pendingAck != null) {
                    val accepted = invokeSend(ackPayload(pendingAck))
                    if (!accepted || degraded || disposed) {
                        locallyDrained = false
                        break
                    }
                    if (pendingAckMessageSeq == pendingAck) {
                        pendingAckMessageSeq = null
                        pendingAckQueuedAt = null
                    }
                    drainQueuedInbound()
                    continue
                }
                val batch = nextUnsentBatch() ?: break
                val frame = batch.frames[batch.nextFrameIndex]
                val accepted = invokeSend(frame.toJson(identity))
                if (!accepted || degraded || disposed) {
                    locallyDrained = false
                    break
                }
                batch.nextFrameIndex += 1
                if (batch.nextFrameIndex == batch.frames.size) {
                    highestFullySentMessageSeq =
                        maxOf(highestFullySentMessageSeq, batch.messageSeq)
                }
                drainQueuedInbound()
            }
        } finally {
            flushing = false
        }
        if (!disposed && !degraded) {
            drainQueuedInbound()
        }
        return locallyDrained && pendingAckMessageSeq == null
    }

    private fun nextUnsentBatch(): OutboundBatch? {
        for (batch in outboundBatches) {
            if (batch.nextFrameIndex < batch.frames.size) return batch
        }
        return null
    }

    private fun invokeSend(payload: JSONObject): Boolean {
        outboundCallDepth += 1
        return try {
            sendPayload(payload)
        } catch (_: Exception) {
            enterDegraded("remote.rpcFrame.sendFailed")
            false
        } finally {
            outboundCallDepth -= 1
        }
    }

    private fun drainQueuedInbound() {
        if (outboundCallDepth > 0 || disposed || degraded) return
        while (queuedInbound.isNotEmpty() && !disposed && !degraded) {
            processInbound(queuedInbound.removeFirst())
        }
    }

    private fun processInbound(candidate: JSONObject) {
        val parsed = parseInbound(candidate)
        if (parsed == null) {
            enterDegraded("remote.rpcFrame.invalidPayload")
            return
        }
        when (parsed) {
            is ParsedInbound.Ack -> processAck(parsed.ackMessageSeq)
            is ParsedInbound.Frame -> handleInboundResult(acceptInboundFrame(parsed))
        }
    }

    private fun handleInboundResult(result: InboundResult) {
        when (result) {
            is InboundResult.Fault -> if (result.terminal) enterDegraded(result.reasonCode)
            InboundResult.Incomplete -> Unit
            is InboundResult.Duplicate -> result.ackMessageSeq?.let { queueAck(it) }
            is InboundResult.Complete -> {
                try {
                    onLogicalMessage(result.bytes)
                } catch (_: Exception) {
                    enterDegraded("remote.rpcFrame.deliveryFailed")
                    return
                }
                queueAck(result.messageSeq)
            }
        }
    }

    private fun acceptInboundFrame(frame: ParsedInbound.Frame): InboundResult {
        if (!sameIdentity(frame)) {
            return InboundResult.Fault("remote.rpcFrame.identityMismatch", terminal = false)
        }
        val now = clock()
        if (assemblyExpired(now)) {
            return InboundResult.Fault("remote.rpcFrame.assemblyTimeout", terminal = true)
        }
        if (
            measureEnvelopeBytes(
                identity = identity,
                seq = frame.seq,
                messageSeq = frame.messageSeq,
                fragmentIndex = frame.fragmentIndex,
                fragmentCount = frame.fragmentCount,
                messageBytes = frame.messageBytes,
                checksumValue = frame.checksumValue,
                dataBase64Length = frame.dataBase64Length,
            ) > MAX_PHYSICAL_FRAME_BYTES
        ) {
            return InboundResult.Fault("remote.rpcFrame.envelopeTooLarge", terminal = true)
        }
        val decoded = frame.decodedBytes
        if (decoded.isEmpty()) {
            return InboundResult.Fault("remote.rpcFrame.invalidBase64", terminal = true)
        }
        val fingerprint = frameFingerprint(frame)

        val active = activeAssembly
        val activeFingerprint = active?.frameFingerprintsBySeq?.get(frame.seq)
        if (activeFingerprint != null) {
            if (activeFingerprint != fingerprint) {
                return InboundResult.Fault("remote.rpcFrame.conflictingDuplicate", terminal = true)
            }
            return duplicateResult()
        }
        val settledFingerprint = settledFrameFingerprintsBySeq[frame.seq]
        if (settledFingerprint != null) {
            if (settledFingerprint == fingerprint) return duplicateResult()
            if (
                physicalSequenceExhausted &&
                frame.messageSeq != settledFingerprint.messageSeq
            ) {
                return InboundResult.Fault("remote.rpcFrame.physicalSequenceExhausted", terminal = true)
            }
            return InboundResult.Fault("remote.rpcFrame.conflictingDuplicate", terminal = true)
        }

        if (frame.seq < expectedPhysicalSeq) return duplicateResult()
        if (physicalSequenceExhausted) {
            return InboundResult.Fault("remote.rpcFrame.physicalSequenceExhausted", terminal = true)
        }
        if (messageSequenceExhausted && activeAssembly == null) {
            return InboundResult.Fault("remote.rpcFrame.messageSequenceExhausted", terminal = true)
        }
        if (frame.seq > expectedPhysicalSeq) {
            return InboundResult.Fault("remote.rpcFrame.physicalGap", terminal = true)
        }
        if (frame.messageSeq != expectedMessageSeq) {
            return InboundResult.Fault("remote.rpcFrame.messageGap", terminal = true)
        }
        if (
            frame.seq == MAX_SAFE_INTEGER &&
            frame.fragmentIndex + 1 < frame.fragmentCount
        ) {
            return InboundResult.Fault("remote.rpcFrame.physicalSequenceExhausted", terminal = true)
        }
        val expectedFragmentIndex = activeAssembly?.fragments?.size ?: 0
        if (frame.fragmentIndex != expectedFragmentIndex) {
            return InboundResult.Fault("remote.rpcFrame.fragmentGap", terminal = true)
        }
        val currentAssembly = activeAssembly
        if (currentAssembly != null) {
            if (
                frame.fragmentCount != currentAssembly.fragmentCount ||
                frame.messageBytes != currentAssembly.messageBytes
            ) {
                return InboundResult.Fault("remote.rpcFrame.metadataMismatch", terminal = true)
            }
            if (frame.checksumValue != currentAssembly.checksumValue) {
                return InboundResult.Fault("remote.rpcFrame.checksumMismatch", terminal = true)
            }
        }
        val target = currentAssembly ?: ActiveAssembly(
            messageSeq = frame.messageSeq,
            fragmentCount = frame.fragmentCount,
            messageBytes = frame.messageBytes,
            checksumValue = frame.checksumValue,
            firstSeenAt = now,
        ).also { activeAssembly = it }
        if (target.stagedBytes + decoded.size > target.messageBytes) {
            return InboundResult.Fault("remote.rpcFrame.lengthMismatch", terminal = true)
        }
        target.fragments.add(decoded)
        target.frameFingerprintsBySeq[frame.seq] = fingerprint
        target.stagedBytes += decoded.size
        if (frame.seq == MAX_SAFE_INTEGER) {
            physicalSequenceExhausted = true
        } else {
            expectedPhysicalSeq += 1
        }
        if (target.fragments.size < target.fragmentCount) {
            return InboundResult.Incomplete
        }
        if (target.stagedBytes != target.messageBytes) {
            return InboundResult.Fault("remote.rpcFrame.lengthMismatch", terminal = true)
        }
        val completedBytes = ByteArray(target.messageBytes)
        var offset = 0
        for (fragment in target.fragments) {
            fragment.copyInto(completedBytes, offset)
            offset += fragment.size
        }
        if (crc32Hex(completedBytes) != target.checksumValue) {
            return InboundResult.Fault("remote.rpcFrame.checksumMismatch", terminal = true)
        }
        val completedAssembly = target
        val completedMessageSeq = completedAssembly.messageSeq
        settledFrameFingerprintsBySeq = HashMap(completedAssembly.frameFingerprintsBySeq)
        activeAssembly = null
        lastCompletedMessageSeq = completedMessageSeq
        if (completedMessageSeq == MAX_SAFE_INTEGER) {
            messageSequenceExhausted = true
        } else {
            expectedMessageSeq += 1
        }
        return InboundResult.Complete(completedMessageSeq, completedBytes)
    }

    private fun duplicateResult(): InboundResult.Duplicate =
        InboundResult.Duplicate(if (lastCompletedMessageSeq > 0L) lastCompletedMessageSeq else null)

    private fun queueAck(messageSeq: Long) {
        if (disposed || degraded) return
        val current = pendingAckMessageSeq
        if (current == null) {
            pendingAckMessageSeq = messageSeq
            pendingAckQueuedAt = clock()
        } else if (messageSeq > current) {
            pendingAckMessageSeq = messageSeq
        }
        flushPendingFrames()
    }

    private fun processAck(ackMessageSeq: Long) {
        if (ackMessageSeq <= lastAckedMessageSeq) return
        if (ackMessageSeq > highestFullySentMessageSeq) {
            enterDegraded("remote.rpcFrame.futureAck")
            return
        }
        val releasedBytes = releaseThrough(ackMessageSeq)
        unacknowledgedByteCount = maxOf(0L, unacknowledgedByteCount - releasedBytes)
        lastAckedMessageSeq = ackMessageSeq
    }

    private fun releaseThrough(ackMessageSeq: Long): Long {
        var releasedBytes = 0L
        while (outboundBatches.isNotEmpty()) {
            val first = outboundBatches.first()
            if (first.messageSeq > ackMessageSeq) break
            outboundBatches.removeFirst()
            releasedBytes += first.outerBytes
        }
        return releasedBytes
    }

    private fun checkDeadline(): Boolean {
        if (disposed || degraded) return false
        val oldest = outboundBatches.firstOrNull()
        val pendingAck = pendingAckMessageSeq
        val pendingAckQueuedAt = pendingAckQueuedAt
        val deadline: Long
        val reason: String
        if (
            pendingAck != null &&
            pendingAckQueuedAt != null &&
            (oldest == null || pendingAckQueuedAt <= oldest.queuedAt)
        ) {
            deadline = pendingAckQueuedAt + REPLAY_BUFFER_GRACE_MS + 1L
            reason = "remote.rpcFrame.ackGraceExceeded"
        } else if (oldest != null) {
            deadline = oldest.queuedAt + REPLAY_BUFFER_GRACE_MS + 1L
            reason = "remote.rpcFrame.replayGraceExceeded"
        } else {
            return false
        }
        if (clock() < deadline) return false
        enterDegraded(reason)
        return true
    }

    private fun assemblyExpired(now: Long): Boolean {
        val assembly = activeAssembly ?: return false
        return now - assembly.firstSeenAt >= ASSEMBLY_TIMEOUT_MS
    }

    private fun enterDegraded(reasonCode: String) {
        if (disposed || degraded) return
        degraded = true
        outboundBatches.clear()
        queuedInbound.clear()
        pendingAckMessageSeq = null
        pendingAckQueuedAt = null
        unacknowledgedByteCount = 0L
        activeAssembly = null
        onTransportFault(reasonCode)
    }

    private fun rawIdentityMatches(payload: JSONObject): Boolean {
        if (payload.opt("bridgeSessionId") != identity.bridgeSessionId) return false
        if (
            !optionalIdentityNumberMatches(
                payload,
                "bridgeGeneration",
                identity.bridgeGeneration?.toLong(),
            )
        ) {
            return false
        }
        return optionalIdentityStringMatches(payload, "recoveryId", identity.recoveryId)
    }

    private fun optionalIdentityNumberMatches(
        payload: JSONObject,
        key: String,
        expected: Long?,
    ): Boolean {
        if (expected == null) return !payload.has(key)
        if (!payload.has(key)) return false
        return integralLong(payload.opt(key)) == expected
    }

    private fun optionalIdentityStringMatches(
        payload: JSONObject,
        key: String,
        expected: String?,
    ): Boolean {
        if (expected == null) return !payload.has(key)
        if (!payload.has(key)) return false
        return payload.opt(key) == expected
    }

    private fun sameIdentity(frame: ParsedInbound.Frame): Boolean =
        frame.bridgeSessionId == identity.bridgeSessionId &&
            frame.bridgeGeneration == identity.bridgeGeneration?.toLong() &&
            frame.recoveryId == identity.recoveryId

    private fun parseInbound(candidate: JSONObject): ParsedInbound? {
        return try {
            val type = candidate.opt("zcode_type") as? String ?: return null
            if (type != "rpc-frame" && type != "rpc-frame-ack") return null
            val keys = candidate.keys().asSequence().toSet()
            val bridgeSessionId = candidate.opt("bridgeSessionId") as? String ?: return null
            if (!validTransportId(bridgeSessionId)) return null
            val bridgeGeneration = if (candidate.has("bridgeGeneration")) {
                nonNegativeSafeLong(candidate, "bridgeGeneration") ?: return null
            } else {
                null
            }
            val recoveryId = if (candidate.has("recoveryId")) {
                val value = candidate.opt("recoveryId") as? String ?: return null
                if (!validTransportId(value)) return null
                value
            } else {
                null
            }
            if (type == "rpc-frame-ack") {
                if (!keys.all { it in ACK_ALLOWED_KEYS } ||
                    !keys.containsAll(ACK_REQUIRED_KEYS)
                ) {
                    return null
                }
                val ackMessageSeq = positiveSafeLong(candidate, "ackMessageSeq") ?: return null
                return ParsedInbound.Ack(ackMessageSeq)
            }
            if (!keys.all { it in FRAME_ALLOWED_KEYS } ||
                !keys.containsAll(FRAME_REQUIRED_KEYS)
            ) {
                return null
            }
            val seq = positiveSafeLong(candidate, "seq") ?: return null
            val messageSeq = positiveSafeLong(candidate, "messageSeq") ?: return null
            val fragmentIndexLong = nonNegativeSafeLong(candidate, "fragmentIndex") ?: return null
            if (fragmentIndexLong > MAX_FRAGMENTS - 1L) return null
            val fragmentCountLong = positiveSafeLong(candidate, "fragmentCount") ?: return null
            if (fragmentCountLong > MAX_FRAGMENTS.toLong()) return null
            val messageBytesLong = positiveSafeLong(candidate, "messageBytes") ?: return null
            if (messageBytesLong > MAX_MESSAGE_BYTES.toLong()) return null
            val fragmentIndex = fragmentIndexLong.toInt()
            val fragmentCount = fragmentCountLong.toInt()
            val messageBytes = messageBytesLong.toInt()
            if (fragmentIndex >= fragmentCount) return null
            if (fragmentCount > messageBytes) return null
            val checksum = candidate.opt("checksum") as? JSONObject ?: return null
            if (checksum.keys().asSequence().toSet() != CHECKSUM_KEYS) return null
            if ((checksum.opt("algorithm") as? String) != CHECKSUM_ALGORITHM) return null
            val checksumValue = checksum.opt("value") as? String ?: return null
            if (!CRC32_VALUE_PATTERN.matches(checksumValue)) return null
            val dataBase64 = candidate.opt("dataBase64") as? String ?: return null
            val decodedBytes = decodeCanonicalBase64(dataBase64) ?: return null
            ParsedInbound.Frame(
                bridgeSessionId = bridgeSessionId,
                bridgeGeneration = bridgeGeneration,
                recoveryId = recoveryId,
                seq = seq,
                messageSeq = messageSeq,
                fragmentIndex = fragmentIndex,
                fragmentCount = fragmentCount,
                messageBytes = messageBytes,
                checksumValue = checksumValue,
                dataBase64Length = dataBase64.length,
                decodedBytes = decodedBytes,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun frameFingerprint(frame: ParsedInbound.Frame): FrameFingerprint =
        FrameFingerprint(
            bridgeSessionId = frame.bridgeSessionId,
            bridgeGeneration = frame.bridgeGeneration,
            recoveryId = frame.recoveryId,
            seq = frame.seq,
            messageSeq = frame.messageSeq,
            fragmentIndex = frame.fragmentIndex,
            fragmentCount = frame.fragmentCount,
            messageBytes = frame.messageBytes,
            checksumAlgorithm = CHECKSUM_ALGORITHM,
            checksumValue = frame.checksumValue,
            decodedLength = frame.decodedBytes.size,
            decodedCrc32 = crc32Hex(frame.decodedBytes),
        )

    private fun ackPayload(ackMessageSeq: Long): JSONObject {
        val payload = JSONObject()
            .put("zcode_type", "rpc-frame-ack")
            .put("bridgeSessionId", identity.bridgeSessionId)
        identity.bridgeGeneration?.let { payload.put("bridgeGeneration", it) }
        identity.recoveryId?.let { payload.put("recoveryId", it) }
        payload.put("ackMessageSeq", ackMessageSeq)
        return payload
    }

    private fun encodeMessage(
        bytes: ByteArray,
        firstPhysicalSeq: Long,
        messageSeq: Long,
    ): List<OutboundFrame> {
        if (firstPhysicalSeq !in 1L..MAX_SAFE_INTEGER) {
            throw EncodingFailure("remote.rpcFrame.invalidPhysicalSeq")
        }
        if (messageSeq !in 1L..MAX_SAFE_INTEGER) {
            throw EncodingFailure("remote.rpcFrame.invalidMessageSeq")
        }
        if (bytes.isEmpty()) throw EncodingFailure("remote.rpcFrame.emptyMessage")
        if (bytes.size > MAX_MESSAGE_BYTES) {
            throw EncodingFailure("remote.rpcFrame.messageTooLarge")
        }
        val checksumValue = crc32Hex(bytes)
        var fragmentCount = 1
        var decodedBudget: Int
        while (true) {
            val endSeq = firstPhysicalSeq + fragmentCount - 1L
            if (endSeq > MAX_SAFE_INTEGER) {
                throw EncodingFailure("remote.rpcFrame.sequenceOverflow")
            }
            decodedBudget = findDecodedBudget(
                identity = identity,
                endSeq = endSeq,
                messageSeq = messageSeq,
                fragmentCount = fragmentCount,
                messageBytes = bytes.size,
                checksumValue = checksumValue,
            )
            if (decodedBudget < 1) {
                throw EncodingFailure("remote.rpcFrame.envelopeTooLarge")
            }
            val required = (bytes.size + decodedBudget - 1) / decodedBudget
            if (required > MAX_FRAGMENTS) {
                throw EncodingFailure("remote.rpcFrame.fragmentLimitExceeded")
            }
            if (required <= fragmentCount) break
            fragmentCount = required
        }
        val frames = ArrayList<OutboundFrame>(fragmentCount)
        for (fragmentIndex in 0 until fragmentCount) {
            val start = fragmentIndex * decodedBudget
            val end = minOf(bytes.size, start + decodedBudget)
            val frame = OutboundFrame(
                seq = firstPhysicalSeq + fragmentIndex,
                messageSeq = messageSeq,
                fragmentIndex = fragmentIndex,
                fragmentCount = fragmentCount,
                messageBytes = bytes.size,
                checksumValue = checksumValue,
                dataBase64 = encodeBase64(bytes, start, end - start),
            )
            if (frame.envelopeBytes(identity) > MAX_PHYSICAL_FRAME_BYTES) {
                throw EncodingFailure("remote.rpcFrame.internalEnvelopeError")
            }
            frames.add(frame)
        }
        return frames
    }

    private fun findDecodedBudget(
        identity: RpcBridgeIdentity,
        endSeq: Long,
        messageSeq: Long,
        fragmentCount: Int,
        messageBytes: Int,
        checksumValue: String,
    ): Int {
        val fixedBytes = measureEnvelopeBytes(
            identity = identity,
            seq = endSeq,
            messageSeq = messageSeq,
            fragmentIndex = fragmentCount - 1,
            fragmentCount = fragmentCount,
            messageBytes = messageBytes,
            checksumValue = checksumValue,
            dataBase64Length = 0,
        )
        var low = 0
        var high = messageBytes
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (fixedBytes + base64Length(middle) <= MAX_PHYSICAL_FRAME_BYTES) {
                low = middle
            } else {
                high = middle - 1
            }
        }
        return low
    }

    private fun validTransportId(value: String): Boolean =
        value.length in 1..MAX_TRANSPORT_ID_LENGTH && TRANSPORT_ID_PATTERN.matches(value)

    private fun positiveSafeLong(payload: JSONObject, key: String): Long? {
        val value = integralLong(payload.opt(key)) ?: return null
        return if (value in 1L..MAX_SAFE_INTEGER) value else null
    }

    private fun nonNegativeSafeLong(payload: JSONObject, key: String): Long? {
        val value = integralLong(payload.opt(key)) ?: return null
        return if (value in 0L..MAX_SAFE_INTEGER) value else null
    }

    private fun integralLong(value: Any?): Long? {
        if (value == null || value === JSONObject.NULL || value !is Number) return null
        return try {
            val decimal = when (value) {
                is BigDecimal -> value
                is BigInteger -> BigDecimal(value)
                else -> BigDecimal(value.toString())
            }
            if (decimal.stripTrailingZeros().scale() > 0) return null
            decimal.longValueExact()
        } catch (_: NumberFormatException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    private data class OutboundFrame(
        val seq: Long,
        val messageSeq: Long,
        val fragmentIndex: Int,
        val fragmentCount: Int,
        val messageBytes: Int,
        val checksumValue: String,
        val dataBase64: String,
    ) {
        fun toJson(identity: RpcBridgeIdentity): JSONObject {
            val payload = JSONObject()
                .put("zcode_type", "rpc-frame")
                .put("bridgeSessionId", identity.bridgeSessionId)
            identity.bridgeGeneration?.let { payload.put("bridgeGeneration", it) }
            identity.recoveryId?.let { payload.put("recoveryId", it) }
            payload
                .put("seq", seq)
                .put("messageSeq", messageSeq)
                .put("fragmentIndex", fragmentIndex)
                .put("fragmentCount", fragmentCount)
                .put("messageBytes", messageBytes)
                .put(
                    "checksum",
                    JSONObject()
                        .put("algorithm", CHECKSUM_ALGORITHM)
                        .put("value", checksumValue),
                )
                .put("dataBase64", dataBase64)
            return payload
        }

        fun envelopeBytes(identity: RpcBridgeIdentity): Int =
            measureEnvelopeBytes(
                identity = identity,
                seq = seq,
                messageSeq = messageSeq,
                fragmentIndex = fragmentIndex,
                fragmentCount = fragmentCount,
                messageBytes = messageBytes,
                checksumValue = checksumValue,
                dataBase64Length = dataBase64.length,
            )
    }

    private class OutboundBatch(
        val messageSeq: Long,
        val frames: List<OutboundFrame>,
        val outerBytes: Long,
        val queuedAt: Long,
        var nextFrameIndex: Int = 0,
    )

    private data class FrameFingerprint(
        val bridgeSessionId: String,
        val bridgeGeneration: Long?,
        val recoveryId: String?,
        val seq: Long,
        val messageSeq: Long,
        val fragmentIndex: Int,
        val fragmentCount: Int,
        val messageBytes: Int,
        val checksumAlgorithm: String,
        val checksumValue: String,
        val decodedLength: Int,
        val decodedCrc32: String,
    )

    private class ActiveAssembly(
        val messageSeq: Long,
        val fragmentCount: Int,
        val messageBytes: Int,
        val checksumValue: String,
        val firstSeenAt: Long,
    ) {
        var stagedBytes: Int = 0
        val fragments: MutableList<ByteArray> = mutableListOf()
        val frameFingerprintsBySeq: MutableMap<Long, FrameFingerprint> = mutableMapOf()
    }

    private sealed interface ParsedInbound {
        class Frame(
            val bridgeSessionId: String,
            val bridgeGeneration: Long?,
            val recoveryId: String?,
            val seq: Long,
            val messageSeq: Long,
            val fragmentIndex: Int,
            val fragmentCount: Int,
            val messageBytes: Int,
            val checksumValue: String,
            val dataBase64Length: Int,
            val decodedBytes: ByteArray,
        ) : ParsedInbound

        data class Ack(val ackMessageSeq: Long) : ParsedInbound
    }

    private sealed interface InboundResult {
        data object Incomplete : InboundResult

        data class Duplicate(val ackMessageSeq: Long?) : InboundResult

        data class Complete(val messageSeq: Long, val bytes: ByteArray) : InboundResult

        data class Fault(val reasonCode: String, val terminal: Boolean) : InboundResult
    }

    private class EncodingFailure(val reasonCode: String) : Exception(reasonCode)

    private companion object {
        const val MAX_PHYSICAL_FRAME_BYTES = 1024 * 1024
        const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024
        const val MAX_FRAGMENTS = 64
        const val ASSEMBLY_TIMEOUT_MS = 30_000L
        const val REPLAY_BUFFER_GRACE_MS = 45_000L
        const val REPLAY_BUFFER_MAX_BYTES = 33_554_432L
        const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
        const val MAX_TRANSPORT_ID_LENGTH = 256
        const val CHECKSUM_ALGORITHM = "crc32"
        const val BASE64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        const val ENVELOPE_SUFFIX =
            "\"},\"client_ts\":9007199254740991,\"server_ts\":9007199254740991}"

        val TRANSPORT_ID_PATTERN = Regex("^[A-Za-z0-9._~-]+$")
        val CRC32_VALUE_PATTERN = Regex("^[0-9a-f]{8}$")
        val BASE64_CHARS = BASE64_ALPHABET.toCharArray()
        val BASE64_VALUES = IntArray(128) { -1 }.also { table ->
            BASE64_ALPHABET.forEachIndexed { index, char -> table[char.code] = index }
        }
        val FRAME_REQUIRED_KEYS = setOf(
            "zcode_type",
            "bridgeSessionId",
            "seq",
            "messageSeq",
            "fragmentIndex",
            "fragmentCount",
            "messageBytes",
            "checksum",
            "dataBase64",
        )
        val FRAME_ALLOWED_KEYS = FRAME_REQUIRED_KEYS + setOf("bridgeGeneration", "recoveryId")
        val ACK_REQUIRED_KEYS = setOf("zcode_type", "bridgeSessionId", "ackMessageSeq")
        val ACK_ALLOWED_KEYS = ACK_REQUIRED_KEYS + setOf("bridgeGeneration", "recoveryId")
        val CHECKSUM_KEYS = setOf("algorithm", "value")

        fun measureEnvelopeBytes(
            identity: RpcBridgeIdentity,
            seq: Long,
            messageSeq: Long,
            fragmentIndex: Int,
            fragmentCount: Int,
            messageBytes: Int,
            checksumValue: String,
            dataBase64Length: Int,
        ): Int {
            val prefix = buildString {
                append("{\"type\":\"data\",\"payload\":{\"zcode_type\":\"rpc-frame\",\"bridgeSessionId\":\"")
                append(identity.bridgeSessionId)
                append('"')
                identity.bridgeGeneration?.let { append(",\"bridgeGeneration\":").append(it) }
                identity.recoveryId?.let { append(",\"recoveryId\":\"").append(it).append('"') }
                append(",\"seq\":").append(seq)
                append(",\"messageSeq\":").append(messageSeq)
                append(",\"fragmentIndex\":").append(fragmentIndex)
                append(",\"fragmentCount\":").append(fragmentCount)
                append(",\"messageBytes\":").append(messageBytes)
                append(",\"checksum\":{\"algorithm\":\"crc32\",\"value\":\"").append(checksumValue)
                append("\"},\"dataBase64\":\"")
            }
            return prefix.length + dataBase64Length + ENVELOPE_SUFFIX.length
        }

        fun crc32Hex(bytes: ByteArray): String {
            val crc = CRC32()
            crc.update(bytes)
            return String.format(Locale.US, "%08x", crc.value)
        }

        fun base64Length(decodedBytes: Int): Int = 4 * ((decodedBytes + 2) / 3)

        fun encodeBase64(bytes: ByteArray, offset: Int, length: Int): String {
            if (length <= 0) return ""
            val builder = StringBuilder(((length + 2) / 3) * 4)
            val end = offset + length
            var index = offset
            while (index < end) {
                val a = bytes[index].toInt() and 0xff
                val hasB = index + 1 < end
                val hasC = index + 2 < end
                val b = if (hasB) bytes[index + 1].toInt() and 0xff else 0
                val c = if (hasC) bytes[index + 2].toInt() and 0xff else 0
                builder.append(BASE64_CHARS[a ushr 2])
                builder.append(BASE64_CHARS[((a and 0x03) shl 4) or (b ushr 4)])
                if (hasB) {
                    builder.append(BASE64_CHARS[((b and 0x0f) shl 2) or (c ushr 6)])
                } else {
                    builder.append('=')
                }
                if (hasC) {
                    builder.append(BASE64_CHARS[c and 0x3f])
                } else {
                    builder.append('=')
                }
                index += 3
            }
            return builder.toString()
        }

        fun decodeBase64(value: String): ByteArray? {
            if (value.isEmpty() || value.length % 4 != 0) return null
            val padding = when {
                value.endsWith("==") -> 2
                value.endsWith("=") -> 1
                else -> 0
            }
            val contentLength = value.length - padding
            for (index in 0 until contentLength) {
                val code = value[index].code
                if (code >= BASE64_VALUES.size || BASE64_VALUES[code] < 0) return null
            }
            for (index in contentLength until value.length) {
                if (value[index] != '=') return null
            }
            if (contentLength % 4 != (4 - padding) % 4) return null
            val output = ByteArray((value.length / 4) * 3 - padding)
            var writeOffset = 0
            var offset = 0
            while (offset < value.length) {
                val a = base64Value(value[offset]) ?: return null
                val b = base64Value(value[offset + 1]) ?: return null
                val c = if (value[offset + 2] == '=') {
                    0
                } else {
                    base64Value(value[offset + 2]) ?: return null
                }
                val d = if (value[offset + 3] == '=') {
                    0
                } else {
                    base64Value(value[offset + 3]) ?: return null
                }
                val combined = (a shl 18) or (b shl 12) or (c shl 6) or d
                if (writeOffset < output.size) {
                    output[writeOffset++] = (combined ushr 16).toByte()
                }
                if (writeOffset < output.size) {
                    output[writeOffset++] = ((combined ushr 8) and 0xff).toByte()
                }
                if (writeOffset < output.size) {
                    output[writeOffset++] = (combined and 0xff).toByte()
                }
                offset += 4
            }
            return output
        }

        fun base64Value(char: Char): Int? {
            val code = char.code
            if (code >= BASE64_VALUES.size) return null
            val value = BASE64_VALUES[code]
            return if (value >= 0) value else null
        }

        fun decodeCanonicalBase64(value: String): ByteArray? {
            if (value.length < 4 || value.length > MAX_PHYSICAL_FRAME_BYTES) return null
            val decoded = decodeBase64(value) ?: return null
            if (decoded.isEmpty()) return null
            if (encodeBase64(decoded, 0, decoded.size) != value) return null
            return decoded
        }
    }
}
