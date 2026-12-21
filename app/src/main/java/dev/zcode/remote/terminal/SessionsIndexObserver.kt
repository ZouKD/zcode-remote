package dev.zcode.remote.terminal

import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.zip.CRC32
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class PendingInteractionAutoResolution(
    val state: String,
    val startedAt: Long,
    val visibleAt: Long? = null,
    val deadlineAt: Long? = null,
    val snoozedAt: Long? = null,
)

data class PendingInteractionSnapshot(
    val interactionId: String,
    val kind: String,
    val toolName: String? = null,
    val autoResolution: PendingInteractionAutoResolution? = null,
)

data class SessionStatus(
    val sessionId: String,
    val workspaceId: String,
    val title: String,
    val phase: String,
    val lastOutcome: String?,
    val lastActivityAt: Long,
    val pendingInteraction: PendingInteractionSnapshot?,
    val permissionCount: Int,
    val userInputCount: Int,
    val activeInputClientId: String?,
)

/**
 * 单连接观察器回调。`reconnect=false` 仅表示本观察器冷基线或 `logEpoch` 重置；跨观察器实例重连
 * 由 Task 8 `NotificationClassifier` 保存进程级旧基线、Task 9 将新观察器首份 snapshot 以
 * `reconnect=true` 交给 classifier（本观察器不持久化基线）。
 */
interface SessionsIndexListener {
    fun onSnapshot(sessions: List<SessionStatus>, reconnect: Boolean = false)

    fun onUpserted(session: SessionStatus)

    fun onRemoved(sessionId: String)

    fun onInteractionResolved(sessionId: String, interactionId: String) {}

    fun onFault(reason: String) {}
}

internal data class SessionsIndexWatermark(
    val logEpoch: String,
    val seq: Long,
)

internal data class SessionsIndexFrame(
    val topic: String,
    val subscriptionId: String,
    val fromSeq: Long,
    val toSeq: Long,
    val deliveryKind: String,
    val payload: SessionsIndexPayload,
)

internal sealed interface SessionsIndexPayload {
    data class Snapshot(
        val workspaceId: String,
        val logEpoch: String,
        val sessions: List<SessionStatus>,
    ) : SessionsIndexPayload

    data class Deltas(val deltas: List<SessionsIndexDelta>) : SessionsIndexPayload
}

internal sealed interface SessionsIndexDelta {
    data class Upserted(val session: SessionStatus) : SessionsIndexDelta

    data class Removed(val sessionId: String) : SessionsIndexDelta
}

internal sealed interface SessionsIndexDecodeResult {
    data class Delivered(val frame: SessionsIndexFrame) : SessionsIndexDecodeResult

    data class Fault(val reasonCode: String) : SessionsIndexDecodeResult
}

private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
private const val MAX_TOPIC_ASSEMBLY_BYTES = 16 * 1024 * 1024
private const val MAX_TOPIC_FRAGMENTS = 1024
private const val MAX_CONCURRENT_ASSEMBLIES = 32
private const val MAX_STAGED_DECODED_BYTES = 32 * 1024 * 1024
private const val TOPIC_ASSEMBLY_TIMEOUT_MS = 30_000L
private const val MAX_PRE_ACTIVATION_FRAMES = 512

private val SESSION_PHASES = setOf(
    "draft",
    "prewarming",
    "running",
    "completedSuccess",
    "completedInterrupted",
    "error",
)
private val LAST_OUTCOMES = setOf("completed", "error", "interrupted")
private val TITLE_SOURCES = setOf("default", "generated", "custom")
private val GOAL_STATUSES = setOf(
    "active",
    "paused",
    "verifying",
    "verified",
    "notSatisfied",
    "failed",
)
private val PENDING_INTERACTION_KINDS = setOf("permission", "userInput")
private val DELIVERY_KINDS = setOf("initial", "online", "recovery")
private val CHECKSUM_VALUE_PATTERN = Regex("^[0-9a-f]{8}$")
private val BASE64_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
private val BASE64_VALUES = IntArray(128) { -1 }.also { table ->
    BASE64_ALPHABET.forEachIndexed { index, char -> table[char.code] = index }
}
private val TOPIC_COMPLETE_KEYS = setOf(
    "wireVersion",
    "kind",
    "deliveryKind",
    "logicalFrameId",
    "logicalFrameOrdinal",
    "topic",
    "subscriptionId",
    "frame",
)
private val TOPIC_FRAGMENT_KEYS = setOf(
    "wireVersion",
    "kind",
    "deliveryKind",
    "logicalFrameId",
    "logicalFrameOrdinal",
    "topic",
    "subscriptionId",
    "fragmentIndex",
    "fragmentCount",
    "logicalBytes",
    "checksum",
    "dataBase64",
)
private val CHECKSUM_KEYS = setOf("algorithm", "value")

private class InvalidSessionsIndexPayload : Exception()

private fun invalidPayload(): Nothing = throw InvalidSessionsIndexPayload()

private class SettledLogicalFrame(
    val logicalFrameId: String,
    val logicalFrameOrdinal: Long,
)

private class FragmentAssembly(
    val deliveryKind: String,
    val logicalFrameId: String,
    val logicalFrameOrdinal: Long,
    val topic: String,
    val subscriptionId: String,
    val fragmentCount: Int,
    val logicalBytes: Int,
    val checksumValue: String,
    val firstSeenAt: Long,
) {
    val fragments: Array<ByteArray?> = arrayOfNulls(fragmentCount)
    var receivedCount: Int = 0
    var decodedBytes: Int = 0
}

private sealed interface TopicAssemblerEvent {
    val topic: String
    val subscriptionId: String
    val logicalFrameId: String
    val logicalFrameOrdinal: Long
    val deliveryKind: String?

    data class Complete(
        val frame: SessionsIndexFrame,
        override val topic: String,
        override val subscriptionId: String,
        override val logicalFrameId: String,
        override val logicalFrameOrdinal: Long,
        override val deliveryKind: String,
    ) : TopicAssemblerEvent

    data class Fault(
        val reasonCode: String,
        override val topic: String,
        override val subscriptionId: String,
        override val logicalFrameId: String,
        override val logicalFrameOrdinal: Long,
        override val deliveryKind: String?,
    ) : TopicAssemblerEvent
}

internal class SessionsIndexWireDecoder(
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val settledByRoute = HashMap<String, SettledLogicalFrame>()
    private val assemblies = HashMap<String, FragmentAssembly>()
    private val faultedRoutes = HashSet<String>()
    private var stagedDecodedBytes = 0

    fun accept(wire: RpcValue): List<SessionsIndexDecodeResult> = synchronized(lock) {
        val root = wire as? RpcValue.Obj ?: return@synchronized listOf(metadataFaultOnUnroutableWire())
        val fields = root.fields
        val topic = (fields["topic"] as? RpcValue.Str)?.value
        val subscriptionId = (fields["subscriptionId"] as? RpcValue.Str)?.value
        val logicalFrameId = (fields["logicalFrameId"] as? RpcValue.Str)?.value
        if (
            topic.isNullOrEmpty() ||
            subscriptionId.isNullOrEmpty() ||
            logicalFrameId.isNullOrEmpty()
        ) {
            return@synchronized listOf(metadataFaultOnUnroutableWire())
        }
        val deliveryKind = (fields["deliveryKind"] as? RpcValue.Str)?.value
            ?.takeIf { it in DELIVERY_KINDS }
        val key = routeKey(topic, subscriptionId)
        if (faultedRoutes.contains(key)) {
            if (deliveryKind != "recovery") return@synchronized emptyList()
            faultedRoutes.remove(key)
            abortLocked(key)
        }
        val events = ArrayList<TopicAssemblerEvent>()
        events.addAll(expireLocked(now()))
        val ordinal = positiveSafeLong(fields["logicalFrameOrdinal"])
        if (ordinal == null) {
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyMetadataMismatch",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = 0L,
                    deliveryKind = deliveryKind,
                ),
            )
            return@synchronized processEventsLocked(events)
        }
        if (rpcInteger(fields["wireVersion"]) != 3L) {
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyMetadataMismatch",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return@synchronized processEventsLocked(events)
        }
        val kind = (fields["kind"] as? RpcValue.Str)?.value
        if (kind != "complete" && kind != "fragment") {
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyMetadataMismatch",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return@synchronized processEventsLocked(events)
        }

        // ordinal 淘汰检查必须早于 envelope/base64，迟到旧帧不得释放正在组装的新帧
        val settled = settledByRoute[key]
        if (settled != null) {
            if (ordinal < settled.logicalFrameOrdinal) {
                return@synchronized processEventsLocked(events)
            }
            if (ordinal == settled.logicalFrameOrdinal) {
                if (logicalFrameId != settled.logicalFrameId) {
                    events.add(
                        TopicAssemblerEvent.Fault(
                            reasonCode = "proto.frameAssemblyOrdinalConflict",
                            topic = topic,
                            subscriptionId = subscriptionId,
                            logicalFrameId = logicalFrameId,
                            logicalFrameOrdinal = ordinal,
                            deliveryKind = deliveryKind,
                        ),
                    )
                }
                return@synchronized processEventsLocked(events)
            }
        }
        if (deliveryKind == "recovery") {
            // recovery 首片同批到达时，旧 assembly 的 timeout fault 不得关闭 route
            events.removeAll { event ->
                event is TopicAssemblerEvent.Fault &&
                    event.topic == topic &&
                    event.subscriptionId == subscriptionId &&
                    event.logicalFrameOrdinal < ordinal
            }
        }
        val current = assemblies[key]
        if (current != null) {
            if (ordinal < current.logicalFrameOrdinal) {
                return@synchronized processEventsLocked(events)
            }
            if (ordinal == current.logicalFrameOrdinal) {
                if (logicalFrameId != current.logicalFrameId) {
                    releaseAssembly(key, current)
                    settleLocked(key, current.logicalFrameId, current.logicalFrameOrdinal)
                    events.add(
                        TopicAssemblerEvent.Fault(
                            reasonCode = "proto.frameAssemblyOrdinalConflict",
                            topic = topic,
                            subscriptionId = subscriptionId,
                            logicalFrameId = logicalFrameId,
                            logicalFrameOrdinal = ordinal,
                            deliveryKind = deliveryKind,
                        ),
                    )
                    return@synchronized processEventsLocked(events)
                }
            } else {
                releaseAssembly(key, current)
                settleLocked(key, current.logicalFrameId, current.logicalFrameOrdinal)
                if (deliveryKind != "recovery") {
                    events.add(
                        TopicAssemblerEvent.Fault(
                            reasonCode = "proto.frameAssemblySuperseded",
                            topic = current.topic,
                            subscriptionId = current.subscriptionId,
                            logicalFrameId = current.logicalFrameId,
                            logicalFrameOrdinal = current.logicalFrameOrdinal,
                            deliveryKind = current.deliveryKind,
                        ),
                    )
                }
            }
        }
        if (deliveryKind == null) {
            releaseAndSettleLocked(key, topic, subscriptionId, logicalFrameId, ordinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyMetadataMismatch",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = null,
                ),
            )
            return@synchronized processEventsLocked(events)
        }
        if (kind == "complete") {
            acceptCompleteLocked(
                key,
                fields,
                topic,
                subscriptionId,
                logicalFrameId,
                ordinal,
                deliveryKind,
                events,
            )
        } else {
            acceptFragmentLocked(
                key,
                fields,
                topic,
                subscriptionId,
                logicalFrameId,
                ordinal,
                deliveryKind,
                events,
                now(),
            )
        }
        processEventsLocked(events)
    }

    fun expire(now: Long = this.now()): List<SessionsIndexDecodeResult> = synchronized(lock) {
        processEventsLocked(expireLocked(now))
    }

    fun recover(topic: String, subscriptionId: String) {
        synchronized(lock) {
            val key = routeKey(topic, subscriptionId)
            faultedRoutes.remove(key)
            abortLocked(key)
        }
    }

    fun discard(topic: String, subscriptionId: String) {
        synchronized(lock) {
            val key = routeKey(topic, subscriptionId)
            faultedRoutes.remove(key)
            assemblies.remove(key)?.let { stagedDecodedBytes -= it.decodedBytes }
            settledByRoute.remove(key)
        }
    }

    fun clear() {
        synchronized(lock) {
            assemblies.clear()
            settledByRoute.clear()
            faultedRoutes.clear()
            stagedDecodedBytes = 0
        }
    }

    private fun acceptCompleteLocked(
        key: String,
        fields: Map<String, RpcValue>,
        topic: String,
        subscriptionId: String,
        logicalFrameId: String,
        ordinal: Long,
        deliveryKind: String,
        events: MutableList<TopicAssemblerEvent>,
    ) {
        if (fields.keys != TOPIC_COMPLETE_KEYS || !fields.containsKey("frame")) {
            releaseAndSettleLocked(key, topic, subscriptionId, logicalFrameId, ordinal)
            events.add(metadataFault(topic, subscriptionId, logicalFrameId, ordinal, deliveryKind))
            return
        }
        val active = assemblies[key]
        if (active != null) {
            releaseAssembly(key, active)
            settleLocked(key, active.logicalFrameId, active.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyMetadataMismatch",
                    topic = active.topic,
                    subscriptionId = active.subscriptionId,
                    logicalFrameId = active.logicalFrameId,
                    logicalFrameOrdinal = active.logicalFrameOrdinal,
                    deliveryKind = active.deliveryKind,
                ),
            )
            return
        }
        val frameValue = fields["frame"]
        if (frameValue !is RpcValue.Obj) {
            settleLocked(key, logicalFrameId, ordinal)
            events.add(metadataFault(topic, subscriptionId, logicalFrameId, ordinal, deliveryKind))
            return
        }
        val frameTopic = (frameValue.fields["topic"] as? RpcValue.Str)?.value
        val frameSubscriptionId = (frameValue.fields["subscriptionId"] as? RpcValue.Str)?.value
        if (frameTopic != topic || frameSubscriptionId != subscriptionId) {
            settleLocked(key, logicalFrameId, ordinal)
            events.add(metadataFault(topic, subscriptionId, logicalFrameId, ordinal, deliveryKind))
            return
        }
        val frame = parseLogicalFrame(frameValue, topic, subscriptionId, deliveryKind)
        if (frame == null) {
            settleLocked(key, logicalFrameId, ordinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyInvalidPayload",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return
        }
        settleLocked(key, logicalFrameId, ordinal)
        events.add(
            TopicAssemblerEvent.Complete(
                frame = frame,
                topic = topic,
                subscriptionId = subscriptionId,
                logicalFrameId = logicalFrameId,
                logicalFrameOrdinal = ordinal,
                deliveryKind = deliveryKind,
            ),
        )
    }

    private fun acceptFragmentLocked(
        key: String,
        fields: Map<String, RpcValue>,
        topic: String,
        subscriptionId: String,
        logicalFrameId: String,
        ordinal: Long,
        deliveryKind: String,
        events: MutableList<TopicAssemblerEvent>,
        currentTime: Long,
    ) {
        if (fields.keys != TOPIC_FRAGMENT_KEYS) {
            releaseAndFaultLocked(
                key,
                topic,
                subscriptionId,
                logicalFrameId,
                ordinal,
                deliveryKind,
                events,
                "proto.frameAssemblyMetadataMismatch",
            )
            return
        }
        val fragmentIndexNumber = numericDouble(fields["fragmentIndex"])
        val fragmentCountNumber = numericDouble(fields["fragmentCount"])
        val logicalBytesNumber = numericDouble(fields["logicalBytes"])
        val dataBase64 = (fields["dataBase64"] as? RpcValue.Str)?.value
        val checksum = fields["checksum"] as? RpcValue.Obj
        val checksumAlgorithm = (checksum?.fields?.get("algorithm") as? RpcValue.Str)?.value
        val checksumValue = (checksum?.fields?.get("value") as? RpcValue.Str)?.value
        if (
            fragmentIndexNumber == null ||
            fragmentCountNumber == null ||
            logicalBytesNumber == null ||
            dataBase64 == null ||
            checksum == null ||
            checksum.fields.keys != CHECKSUM_KEYS ||
            checksumAlgorithm == null ||
            checksumValue == null
        ) {
            releaseAndFaultLocked(
                key,
                topic,
                subscriptionId,
                logicalFrameId,
                ordinal,
                deliveryKind,
                events,
                "proto.frameAssemblyMetadataMismatch",
            )
            return
        }
        if (fragmentCountNumber > MAX_TOPIC_FRAGMENTS.toDouble()) {
            releaseAndFaultLocked(
                key,
                topic,
                subscriptionId,
                logicalFrameId,
                ordinal,
                deliveryKind,
                events,
                "proto.frameFragmentCountExceeded",
            )
            return
        }
        if (logicalBytesNumber > MAX_TOPIC_ASSEMBLY_BYTES.toDouble()) {
            releaseAndFaultLocked(
                key,
                topic,
                subscriptionId,
                logicalFrameId,
                ordinal,
                deliveryKind,
                events,
                "proto.frameAssemblyTooLarge",
            )
            return
        }
        val fragmentIndex = rpcLong(fields["fragmentIndex"])
        val fragmentCount = rpcLong(fields["fragmentCount"])
        val logicalBytes = rpcLong(fields["logicalBytes"])
        if (
            fragmentIndex == null ||
            fragmentCount == null ||
            logicalBytes == null ||
            fragmentCount < 1 ||
            fragmentIndex < 0 ||
            fragmentIndex >= fragmentCount ||
            logicalBytes < 1 ||
            fragmentCount > logicalBytes ||
            checksumAlgorithm != "crc32" ||
            !CHECKSUM_VALUE_PATTERN.matches(checksumValue)
        ) {
            releaseAndFaultLocked(
                key,
                topic,
                subscriptionId,
                logicalFrameId,
                ordinal,
                deliveryKind,
                events,
                "proto.frameAssemblyMetadataMismatch",
            )
            return
        }
        val decoded = decodeCanonicalBase64(dataBase64)
        if (decoded == null) {
            releaseAndFaultLocked(
                key,
                topic,
                subscriptionId,
                logicalFrameId,
                ordinal,
                deliveryKind,
                events,
                "proto.frameAssemblyInvalidBase64",
            )
            return
        }

        val existing = assemblies[key]
        val assembly: FragmentAssembly
        if (existing != null) {
            if (
                existing.fragmentCount != fragmentCount.toInt() ||
                existing.deliveryKind != deliveryKind ||
                existing.logicalBytes != logicalBytes.toInt() ||
                existing.checksumValue != checksumValue
            ) {
                releaseAssembly(key, existing)
                settleLocked(key, existing.logicalFrameId, existing.logicalFrameOrdinal)
                events.add(
                    TopicAssemblerEvent.Fault(
                        reasonCode = "proto.frameAssemblyMetadataMismatch",
                        topic = topic,
                        subscriptionId = subscriptionId,
                        logicalFrameId = logicalFrameId,
                        logicalFrameOrdinal = ordinal,
                        deliveryKind = deliveryKind,
                    ),
                )
                return
            }
            assembly = existing
        } else {
            if (assemblies.size >= MAX_CONCURRENT_ASSEMBLIES) {
                settleLocked(key, logicalFrameId, ordinal)
                events.add(
                    TopicAssemblerEvent.Fault(
                        reasonCode = "proto.frameAssemblyConcurrentLimit",
                        topic = topic,
                        subscriptionId = subscriptionId,
                        logicalFrameId = logicalFrameId,
                        logicalFrameOrdinal = ordinal,
                        deliveryKind = deliveryKind,
                    ),
                )
                return
            }
            if (stagedDecodedBytes + decoded.size > MAX_STAGED_DECODED_BYTES) {
                settleLocked(key, logicalFrameId, ordinal)
                events.add(
                    TopicAssemblerEvent.Fault(
                        reasonCode = "proto.frameAssemblyBudgetExceeded",
                        topic = topic,
                        subscriptionId = subscriptionId,
                        logicalFrameId = logicalFrameId,
                        logicalFrameOrdinal = ordinal,
                        deliveryKind = deliveryKind,
                    ),
                )
                return
            }
            assembly = FragmentAssembly(
                deliveryKind = deliveryKind,
                logicalFrameId = logicalFrameId,
                logicalFrameOrdinal = ordinal,
                topic = topic,
                subscriptionId = subscriptionId,
                fragmentCount = fragmentCount.toInt(),
                logicalBytes = logicalBytes.toInt(),
                checksumValue = checksumValue,
                firstSeenAt = currentTime,
            )
            assemblies[key] = assembly
        }

        val fragmentIndexInt = fragmentIndex.toInt()
        val previous = assembly.fragments[fragmentIndexInt]
        if (previous != null) {
            if (!previous.contentEquals(decoded)) {
                releaseAssembly(key, assembly)
                settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
                events.add(
                    TopicAssemblerEvent.Fault(
                        reasonCode = "proto.frameAssemblyFragmentConflict",
                        topic = topic,
                        subscriptionId = subscriptionId,
                        logicalFrameId = logicalFrameId,
                        logicalFrameOrdinal = ordinal,
                        deliveryKind = deliveryKind,
                    ),
                )
            }
            return
        }
        if (stagedDecodedBytes + decoded.size > MAX_STAGED_DECODED_BYTES) {
            releaseAssembly(key, assembly)
            settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyBudgetExceeded",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return
        }
        if (assembly.decodedBytes + decoded.size > assembly.logicalBytes) {
            releaseAssembly(key, assembly)
            settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyLengthMismatch",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return
        }
        assembly.fragments[fragmentIndexInt] = decoded
        assembly.receivedCount += 1
        assembly.decodedBytes += decoded.size
        stagedDecodedBytes += decoded.size
        if (assembly.receivedCount != assembly.fragmentCount) {
            return
        }

        releaseAssembly(key, assembly)
        if (assembly.decodedBytes != assembly.logicalBytes) {
            settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyLengthMismatch",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return
        }
        val logical = ByteArray(assembly.decodedBytes)
        var offset = 0
        for (fragment in assembly.fragments) {
            if (fragment == null) {
                settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
                events.add(
                    TopicAssemblerEvent.Fault(
                        reasonCode = "proto.frameAssemblyLengthMismatch",
                        topic = topic,
                        subscriptionId = subscriptionId,
                        logicalFrameId = logicalFrameId,
                        logicalFrameOrdinal = ordinal,
                        deliveryKind = deliveryKind,
                    ),
                )
                return
            }
            fragment.copyInto(logical, offset)
            offset += fragment.size
        }
        if (crc32Hex(logical) != assembly.checksumValue) {
            settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyChecksumMismatch",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return
        }
        val jsonText = decodeUtf8Strict(logical)
        if (jsonText == null) {
            settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyInvalidUtf8",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return
        }
        val logicalValue = parseJsonObject(jsonText)
        if (logicalValue == null) {
            settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyInvalidJson",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return
        }
        val frameTopic = (logicalValue.fields["topic"] as? RpcValue.Str)?.value
        val frameSubscriptionId = (logicalValue.fields["subscriptionId"] as? RpcValue.Str)?.value
        if (frameTopic != topic || frameSubscriptionId != subscriptionId) {
            settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(metadataFault(topic, subscriptionId, logicalFrameId, ordinal, deliveryKind))
            return
        }
        val frame = parseLogicalFrame(logicalValue, topic, subscriptionId, deliveryKind)
        if (frame == null) {
            settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyInvalidPayload",
                    topic = topic,
                    subscriptionId = subscriptionId,
                    logicalFrameId = logicalFrameId,
                    logicalFrameOrdinal = ordinal,
                    deliveryKind = deliveryKind,
                ),
            )
            return
        }
        settleLocked(key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
        events.add(
            TopicAssemblerEvent.Complete(
                frame = frame,
                topic = topic,
                subscriptionId = subscriptionId,
                logicalFrameId = logicalFrameId,
                logicalFrameOrdinal = ordinal,
                deliveryKind = assembly.deliveryKind,
            ),
        )
    }

    private fun processEventsLocked(events: List<TopicAssemblerEvent>): List<SessionsIndexDecodeResult> {
        if (events.isEmpty()) return emptyList()
        val healingRoutes = HashSet<String>()
        for (event in events) {
            if (event is TopicAssemblerEvent.Complete && event.deliveryKind == "recovery") {
                healingRoutes.add(routeKey(event.topic, event.subscriptionId))
            }
        }
        val failedInBatch = HashSet<String>()
        val results = ArrayList<SessionsIndexDecodeResult>(events.size)
        for (event in events) {
            if (event !is TopicAssemblerEvent.Fault) continue
            val key = routeKey(event.topic, event.subscriptionId)
            if (healingRoutes.contains(key)) continue
            failedInBatch.add(key)
            faultedRoutes.add(key)
            abortLocked(key)
            results.add(SessionsIndexDecodeResult.Fault(event.reasonCode))
        }
        for (event in events) {
            if (event !is TopicAssemblerEvent.Complete) continue
            val key = routeKey(event.topic, event.subscriptionId)
            if (event.deliveryKind == "recovery") faultedRoutes.remove(key)
            if (failedInBatch.contains(key) || faultedRoutes.contains(key)) continue
            results.add(SessionsIndexDecodeResult.Delivered(event.frame))
        }
        return results
    }

    private fun releaseAndFaultLocked(
        key: String,
        topic: String,
        subscriptionId: String,
        logicalFrameId: String,
        ordinal: Long,
        deliveryKind: String?,
        events: MutableList<TopicAssemblerEvent>,
        reasonCode: String,
    ) {
        releaseAndSettleLocked(key, topic, subscriptionId, logicalFrameId, ordinal)
        events.add(
            TopicAssemblerEvent.Fault(
                reasonCode = reasonCode,
                topic = topic,
                subscriptionId = subscriptionId,
                logicalFrameId = logicalFrameId,
                logicalFrameOrdinal = ordinal,
                deliveryKind = deliveryKind,
            ),
        )
    }

    private fun releaseAndSettleLocked(
        key: String,
        topic: String,
        subscriptionId: String,
        logicalFrameId: String,
        ordinal: Long,
    ) {
        val active = assemblies[key]
        if (
            active != null &&
            active.logicalFrameOrdinal == ordinal &&
            active.logicalFrameId == logicalFrameId
        ) {
            releaseAssembly(key, active)
        }
        settleLocked(key, logicalFrameId, ordinal)
    }

    private fun abortLocked(key: String) {
        val active = assemblies[key] ?: return
        releaseAssembly(key, active)
        settleLocked(key, active.logicalFrameId, active.logicalFrameOrdinal)
    }

    private fun releaseAssembly(key: String, assembly: FragmentAssembly) {
        if (assemblies[key] === assembly) {
            assemblies.remove(key)
            stagedDecodedBytes -= assembly.decodedBytes
        }
    }

    private fun settleLocked(
        key: String,
        logicalFrameId: String,
        logicalFrameOrdinal: Long,
    ) {
        val previous = settledByRoute[key]
        if (previous != null && previous.logicalFrameOrdinal > logicalFrameOrdinal) return
        settledByRoute[key] = SettledLogicalFrame(logicalFrameId, logicalFrameOrdinal)
    }

    private fun expireLocked(currentTime: Long): List<TopicAssemblerEvent> {
        val events = ArrayList<TopicAssemblerEvent>()
        val iterator = assemblies.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val assembly = entry.value
            if (currentTime - assembly.firstSeenAt < TOPIC_ASSEMBLY_TIMEOUT_MS) continue
            iterator.remove()
            stagedDecodedBytes -= assembly.decodedBytes
            settleLocked(entry.key, assembly.logicalFrameId, assembly.logicalFrameOrdinal)
            events.add(
                TopicAssemblerEvent.Fault(
                    reasonCode = "proto.frameAssemblyTimedOut",
                    topic = assembly.topic,
                    subscriptionId = assembly.subscriptionId,
                    logicalFrameId = assembly.logicalFrameId,
                    logicalFrameOrdinal = assembly.logicalFrameOrdinal,
                    deliveryKind = assembly.deliveryKind,
                ),
            )
        }
        return events
    }

    private fun metadataFault(
        topic: String,
        subscriptionId: String,
        logicalFrameId: String,
        ordinal: Long,
        deliveryKind: String?,
    ): TopicAssemblerEvent.Fault = TopicAssemblerEvent.Fault(
        reasonCode = "proto.frameAssemblyMetadataMismatch",
        topic = topic,
        subscriptionId = subscriptionId,
        logicalFrameId = logicalFrameId,
        logicalFrameOrdinal = ordinal,
        deliveryKind = deliveryKind,
    )

    private fun metadataFaultOnUnroutableWire(): SessionsIndexDecodeResult.Fault =
        SessionsIndexDecodeResult.Fault("proto.frameAssemblyMetadataMismatch")
}

private fun routeKey(topic: String, subscriptionId: String): String = "$topic\u0000$subscriptionId"

private fun isSessionsIndexTopic(topic: String): Boolean =
    topic.startsWith("sessions-index/") && topic.length > "sessions-index/".length

private fun parseLogicalFrame(
    root: RpcValue.Obj,
    expectedTopic: String,
    expectedSubscriptionId: String,
    deliveryKind: String,
): SessionsIndexFrame? = try {
    val fields = root.fields
    val topic = fields.requireString("topic")
    if (topic != expectedTopic || !isSessionsIndexTopic(topic)) invalidPayload()
    val subscriptionId = fields.requireString("subscriptionId")
    if (subscriptionId != expectedSubscriptionId) invalidPayload()
    val fromSeq = fields.requireNonNegativeLong("fromSeq")
    val toSeq = fields.requireNonNegativeLong("toSeq")
    if (!fields.containsKey("sentAt")) invalidPayload()
    fields.requireFiniteNumber("sentAt")
    val payload = fields.requireObject("payload")
    val kind = payload.fields.requireString("kind")
    val parsedPayload = when (kind) {
        "snapshot" -> parseSnapshotPayload(payload.fields)
        "deltas" -> parseDeltasPayload(payload.fields)
        else -> invalidPayload()
    }
    SessionsIndexFrame(
        topic = topic,
        subscriptionId = subscriptionId,
        fromSeq = fromSeq,
        toSeq = toSeq,
        deliveryKind = deliveryKind,
        payload = parsedPayload,
    )
} catch (_: InvalidSessionsIndexPayload) {
    null
}

private fun parseSnapshotPayload(fields: Map<String, RpcValue>): SessionsIndexPayload.Snapshot {
    val snapshot = fields.requireObject("snapshot")
    val snapshotFields = snapshot.fields
    if (snapshotFields.requireInt("protocolVersion") != 1) invalidPayload()
    val workspaceId = snapshotFields.requireString("workspaceId")
    val logEpoch = snapshotFields.requireString("logEpoch")
    val sessionsArray = snapshotFields.requireArray("sessions")
    val sessions = ArrayList<SessionStatus>(sessionsArray.values.size)
    for (value in sessionsArray.values) {
        val sessionObj = value as? RpcValue.Obj ?: invalidPayload()
        sessions.add(parseSessionStatus(sessionObj))
    }
    return SessionsIndexPayload.Snapshot(workspaceId, logEpoch, sessions)
}

private fun parseDeltasPayload(fields: Map<String, RpcValue>): SessionsIndexPayload.Deltas {
    val array = fields.requireArray("deltas")
    val deltas = ArrayList<SessionsIndexDelta>(array.values.size)
    for (value in array.values) {
        val delta = value as? RpcValue.Obj ?: invalidPayload()
        val op = delta.fields.requireString("op")
        when (op) {
            "session.upserted" -> {
                val session = delta.fields.requireObject("session")
                deltas.add(SessionsIndexDelta.Upserted(parseSessionStatus(session)))
            }
            "session.removed" -> {
                val sessionId = delta.fields.requireString("sessionId")
                deltas.add(SessionsIndexDelta.Removed(sessionId))
            }
            else -> invalidPayload()
        }
    }
    return SessionsIndexPayload.Deltas(deltas)
}

private fun parseSessionStatus(root: RpcValue.Obj): SessionStatus {
    val fields = root.fields
    val sessionId = fields.requireString("sessionId")
    val workspaceId = fields.requireString("workspaceId")
    val title = fields.requireString("title")
    val phase = fields.requireString("phase")
    if (phase !in SESSION_PHASES) invalidPayload()
    fields.requireBoolean("sessionEnded")
    fields.requireBoolean("hasBackgroundWork")
    val lastActivityAt = fields.requireIntegralLong("lastActivityAt")
    fields.requireIntegralLong("createdAt")
    if (fields.containsKey("parentSessionId")) fields.requireString("parentSessionId")
    if (fields.containsKey("titleSource")) {
        val titleSource = fields.requireString("titleSource")
        if (titleSource !in TITLE_SOURCES) invalidPayload()
    }
    val lastOutcome = if (fields.containsKey("lastOutcome")) {
        val value = fields.requireString("lastOutcome")
        if (value !in LAST_OUTCOMES) invalidPayload()
        value
    } else {
        null
    }
    if (fields.containsKey("hasCompactWork")) fields.requireBoolean("hasCompactWork")
    if (fields.containsKey("workflowActivity")) fields.requireObject("workflowActivity")
    val pendingInteraction = if (fields.containsKey("pendingInteraction")) {
        parsePendingInteraction(fields.requireObject("pendingInteraction"))
    } else {
        null
    }
    var permissionCount = 0
    var userInputCount = 0
    if (fields.containsKey("pendingInteractionSummary")) {
        val summary = fields.requireObject("pendingInteractionSummary").fields
        permissionCount = summary.requireNonNegativeInt("permissionCount")
        userInputCount = summary.requireNonNegativeInt("userInputCount")
    }
    if (fields.containsKey("goalStatus")) {
        val goalStatus = fields.requireString("goalStatus")
        if (goalStatus !in GOAL_STATUSES) invalidPayload()
    }
    val activeInputClientId = if (fields.containsKey("activeInputClientId")) {
        val value = fields.requireString("activeInputClientId")
        if (value.isEmpty()) invalidPayload()
        value
    } else {
        null
    }
    if (fields.containsKey("lastAssistantPreview")) fields.requireString("lastAssistantPreview")
    return SessionStatus(
        sessionId = sessionId,
        workspaceId = workspaceId,
        title = title,
        phase = phase,
        lastOutcome = lastOutcome,
        lastActivityAt = lastActivityAt,
        pendingInteraction = pendingInteraction,
        permissionCount = permissionCount,
        userInputCount = userInputCount,
        activeInputClientId = activeInputClientId,
    )
}

private fun parsePendingInteraction(root: RpcValue.Obj): PendingInteractionSnapshot {
    val fields = root.fields
    val interactionId = fields.requireString("interactionId")
    val kind = fields.requireString("kind")
    if (kind !in PENDING_INTERACTION_KINDS) invalidPayload()
    val toolName = if (fields.containsKey("toolName")) fields.requireString("toolName") else null
    val autoResolution = if (fields.containsKey("autoResolution")) {
        parseAutoResolution(fields.requireObject("autoResolution"))
    } else {
        null
    }
    return PendingInteractionSnapshot(
        interactionId = interactionId,
        kind = kind,
        toolName = toolName,
        autoResolution = autoResolution,
    )
}

private fun parseAutoResolution(root: RpcValue.Obj): PendingInteractionAutoResolution {
    val fields = root.fields
    val state = fields.requireString("state")
    val startedAt = fields.requireIntegralLong("startedAt")
    return when (state) {
        "hiddenGrace", "visibleCountdown" -> PendingInteractionAutoResolution(
            state = state,
            startedAt = startedAt,
            visibleAt = fields.requireIntegralLong("visibleAt"),
            deadlineAt = fields.requireIntegralLong("deadlineAt"),
        )
        "snoozed" -> PendingInteractionAutoResolution(
            state = state,
            startedAt = startedAt,
            snoozedAt = fields.requireIntegralLong("snoozedAt"),
        )
        else -> invalidPayload()
    }
}

private fun Map<String, RpcValue>.requireString(name: String): String =
    (this[name] as? RpcValue.Str)?.value ?: invalidPayload()

private fun Map<String, RpcValue>.requireBoolean(name: String): Boolean =
    (this[name] as? RpcValue.Bool)?.value ?: invalidPayload()

private fun Map<String, RpcValue>.requireObject(name: String): RpcValue.Obj =
    this[name] as? RpcValue.Obj ?: invalidPayload()

private fun Map<String, RpcValue>.requireArray(name: String): RpcValue.Arr =
    this[name] as? RpcValue.Arr ?: invalidPayload()

private fun Map<String, RpcValue>.requireInt(name: String): Int {
    val value = requireIntegralLong(name)
    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) invalidPayload()
    return value.toInt()
}

private fun Map<String, RpcValue>.requireNonNegativeInt(name: String): Int {
    val value = requireIntegralLong(name)
    if (value < 0 || value > Int.MAX_VALUE) invalidPayload()
    return value.toInt()
}

private fun Map<String, RpcValue>.requireIntegralLong(name: String): Long {
    if (!containsKey(name)) invalidPayload()
    return rpcLong(this[name]) ?: invalidPayload()
}

private fun Map<String, RpcValue>.requireNonNegativeLong(name: String): Long {
    val value = requireIntegralLong(name)
    if (value < 0 || value > MAX_SAFE_INTEGER) invalidPayload()
    return value
}

private fun Map<String, RpcValue>.requireFiniteNumber(name: String) {
    if (!containsKey(name)) invalidPayload()
    val value = this[name]
    when (value) {
        is RpcValue.IntValue, is RpcValue.LongValue -> Unit
        is RpcValue.DoubleValue -> if (!value.value.isFinite()) invalidPayload()
        else -> invalidPayload()
    }
}

private fun numericDouble(value: RpcValue?): Double? = when (value) {
    is RpcValue.IntValue -> value.value.toDouble()
    is RpcValue.LongValue -> value.value.toDouble()
    is RpcValue.DoubleValue -> if (value.value.isFinite()) value.value else null
    else -> null
}

private fun rpcLong(value: RpcValue?): Long? = when (value) {
    is RpcValue.IntValue -> value.value.toLong()
    is RpcValue.LongValue -> value.value
    is RpcValue.DoubleValue -> {
        val doubleValue = value.value
        if (
            !doubleValue.isFinite() ||
            floor(doubleValue) != doubleValue ||
            doubleValue < Long.MIN_VALUE.toDouble() ||
            doubleValue >= Long.MAX_VALUE.toDouble()
        ) {
            null
        } else {
            doubleValue.toLong()
        }
    }
    else -> null
}

private fun rpcInteger(value: RpcValue?): Long? = rpcLong(value)

private fun positiveSafeLong(value: RpcValue?): Long? {
    val result = rpcLong(value) ?: return null
    return if (result in 1L..MAX_SAFE_INTEGER) result else null
}

private fun parseJsonObject(text: String): RpcValue.Obj? = try {
    jsonObjectToRpc(JSONObject(text))
} catch (_: Exception) {
    null
}

private fun jsonObjectToRpc(json: JSONObject): RpcValue.Obj {
    val fields = LinkedHashMap<String, RpcValue>()
    val keys = json.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val raw = if (json.isNull(key)) null else json.opt(key)
        fields[key] = jsonValueToRpc(raw)
    }
    return RpcValue.Obj(fields)
}

private fun jsonValueToRpc(value: Any?): RpcValue = when (value) {
    is RpcValue -> value
    null, JSONObject.NULL -> RpcValue.Null
    is JSONObject -> jsonObjectToRpc(value)
    is JSONArray -> {
        val values = ArrayList<RpcValue>(value.length())
        for (index in 0 until value.length()) {
            values.add(jsonValueToRpc(if (value.isNull(index)) null else value.opt(index)))
        }
        RpcValue.Arr(values)
    }
    is String -> RpcValue.Str(value)
    is Boolean -> RpcValue.Bool(value)
    is Int -> RpcValue.IntValue(value)
    is Long -> RpcValue.LongValue(value)
    is Short -> RpcValue.IntValue(value.toInt())
    is Byte -> RpcValue.IntValue(value.toInt())
    is Double -> RpcValue.DoubleValue(value)
    is Float -> RpcValue.DoubleValue(value.toDouble())
    is BigInteger -> when {
        value.bitLength() <= 31 -> RpcValue.IntValue(value.toInt())
        value.bitLength() <= 63 -> RpcValue.LongValue(value.toLong())
        else -> RpcValue.DoubleValue(value.toDouble())
    }
    is BigDecimal -> try {
        val exact = value.longValueExact()
        if (exact in Int.MIN_VALUE..Int.MAX_VALUE) {
            RpcValue.IntValue(exact.toInt())
        } else {
            RpcValue.LongValue(exact)
        }
    } catch (_: ArithmeticException) {
        RpcValue.DoubleValue(value.toDouble())
    }
    else -> RpcValue.DoubleValue(value.toString().toDouble())
}

private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (_: Exception) {
    null
}

private fun crc32Hex(bytes: ByteArray): String {
    val crc = CRC32()
    crc.update(bytes)
    return String.format(Locale.US, "%08x", crc.value)
}

private fun decodeCanonicalBase64(value: String): ByteArray? {
    if (value.isEmpty() || value.length % 4 != 0) return null
    val padding = when {
        value.endsWith("==") -> 2
        value.endsWith("=") -> 1
        else -> 0
    }
    val contentLength = value.length - padding
    if (contentLength <= 0) return null
    for (index in 0 until contentLength) {
        val code = value[index].code
        if (code >= BASE64_VALUES.size || BASE64_VALUES[code] < 0) return null
    }
    for (index in contentLength until value.length) {
        if (value[index] != '=') return null
    }
    if (contentLength % 4 != (4 - padding) % 4) return null
    if (padding > 0 && contentLength % 4 == 0) return null
    val output = ByteArray((value.length / 4) * 3 - padding)
    var writeOffset = 0
    var offset = 0
    while (offset < value.length) {
        val a = base64Value(value[offset])
        val b = base64Value(value[offset + 1])
        val c = if (value[offset + 2] == '=') 0 else base64Value(value[offset + 2])
        val d = if (value[offset + 3] == '=') 0 else base64Value(value[offset + 3])
        if (a == null || b == null || c == null || d == null) return null
        val combined = (a shl 18) or (b shl 12) or (c shl 6) or d
        if (writeOffset < output.size) output[writeOffset++] = (combined ushr 16).toByte()
        if (writeOffset < output.size) output[writeOffset++] = ((combined ushr 8) and 0xff).toByte()
        if (writeOffset < output.size) output[writeOffset++] = (combined and 0xff).toByte()
        offset += 4
    }
    return if (output.isNotEmpty()) output else null
}

private fun base64Value(char: Char): Int? {
    val code = char.code
    if (code >= BASE64_VALUES.size) return null
    val value = BASE64_VALUES[code]
    return if (value >= 0) value else null
}

class SessionsIndexObserver(
    private val bridge: BridgeContext,
    private val sessionClient: RemoteControlSessionClient,
    private val listener: SessionsIndexListener,
) {
    private val lock = Any()
    private val callbackLock = Any()
    private var active = false
    private var stopped = true
    private var generation = 0
    private var frameSubscription: RpcSubscription? = null
    private var faultListener: RemoteBridgeFaultListener? = null
    private var subscriptionId: String? = null
    private var operationScope: CoroutineScope? = null
    private var callbackExecutor: ExecutorService? = null
    private var preActivationFault = false
    private val preActivationFrames = ArrayList<SessionsIndexFrame>()
    private val sessions = LinkedHashMap<String, SessionStatus>()
    private var workspaceId: String? = null
    private var logEpoch: String? = null
    private var seq = 0L
    private var autoResyncInFlight = false

    suspend fun start() {
        val currentGeneration: Int
        synchronized(lock) {
            if (active && !stopped) return
            stopped = false
            active = true
            generation += 1
            currentGeneration = generation
            subscriptionId = null
            preActivationFrames.clear()
            sessions.clear()
            workspaceId = null
            logEpoch = null
            seq = 0L
            autoResyncInFlight = false
            preActivationFault = false
            operationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            callbackExecutor = createCallbackExecutor()
        }
        val bridgeFaultListener = object : RemoteBridgeFaultListener {
            override fun onBridgeFault(reason: String) {
                handleBridgeFault(reason, currentGeneration)
            }
        }
        var frameSub: RpcSubscription? = null
        try {
            synchronized(lock) {
                if (!isCurrentLocked(currentGeneration)) return
                faultListener = bridgeFaultListener
                sessionClient.addBridgeFaultListener(bridgeFaultListener)
            }
            sessionClient.ensureConversationHandshake(bridge)
            if (!isCurrent(currentGeneration)) return
            frameSub = sessionClient.listenSessionsIndexFrames(
                bridge,
                onFrame = { frame -> handleFrame(frame, currentGeneration) },
                onFault = { reason -> handleWireFault(reason, currentGeneration) },
            )
            val listenActive = synchronized(lock) {
                if (isCurrentLocked(currentGeneration)) {
                    frameSubscription = frameSub
                    true
                } else {
                    false
                }
            }
            if (!listenActive) {
                runCatching { frameSub.dispose() }
                return
            }
            val ack = sessionClient.subscribeSessionsIndex(
                bridge,
                base = null,
                visibility = "background",
            )
            val pendingFrames = ArrayList<SessionsIndexFrame>()
            var shouldUnsubscribe = false
            var shouldResyncForPreActivationFault = false
            synchronized(lock) {
                if (!isCurrentLocked(currentGeneration)) {
                    shouldUnsubscribe = true
                } else {
                    subscriptionId = ack.subscriptionId
                    shouldResyncForPreActivationFault = preActivationFault
                    preActivationFault = false
                    val expectedTopic = "sessions-index/${bridge.workspaceKey}"
                    for (frame in preActivationFrames) {
                        if (frame.subscriptionId == ack.subscriptionId && frame.topic == expectedTopic) {
                            pendingFrames.add(frame)
                        }
                    }
                    preActivationFrames.clear()
                }
            }
            if (shouldUnsubscribe) {
                runCatching { frameSub?.dispose() }
                runCatching { sessionClient.launchUnsubscribeSessionsIndex(bridge, ack.subscriptionId) }
                return
            }
            for (frame in pendingFrames) {
                handleFrame(frame, currentGeneration)
            }
            if (shouldResyncForPreActivationFault) {
                scheduleAutoResync(currentGeneration, forceSnapshot = true)
            }
        } catch (error: Throwable) {
            var cleanupSub: RpcSubscription? = null
            var cleanupFault: RemoteBridgeFaultListener? = null
            var cleanupExecutor: ExecutorService? = null
            var needsLocalCleanup = false
            synchronized(lock) {
                if (generation == currentGeneration) {
                    stopped = true
                    active = false
                    cleanupSub = frameSubscription
                    frameSubscription = null
                    cleanupFault = faultListener
                    faultListener = null
                    cleanupExecutor = callbackExecutor
                    callbackExecutor = null
                    subscriptionId = null
                    preActivationFault = false
                    operationScope?.cancel()
                    operationScope = null
                    preActivationFrames.clear()
                    needsLocalCleanup = true
                }
            }
            if (needsLocalCleanup) {
                cleanupExecutor?.shutdownNow()
                cleanupSub?.let { runCatching { it.dispose() } }
                cleanupFault?.let { runCatching { sessionClient.removeBridgeFaultListener(it) } }
            } else if (frameSub != null) {
                runCatching { frameSub.dispose() }
            }
            throw error
        }
    }

    suspend fun requestResync(forceSnapshot: Boolean = true) {
        val currentGeneration: Int
        val currentSubscriptionId: String
        val base: SessionsIndexWatermark?
        synchronized(lock) {
            if (!active || stopped) return
            currentGeneration = generation
            currentSubscriptionId = subscriptionId ?: throw RemoteControlSessionException(
                "protocol-error",
                "sessions-index subscription is not active.",
            )
            base = if (logEpoch != null) SessionsIndexWatermark(logEpoch!!, seq) else null
        }
        val ack = sessionClient.resyncSessionsIndex(
            bridge = bridge,
            subscriptionId = currentSubscriptionId,
            base = base,
            forceSnapshot = forceSnapshot,
        )
        if (ack.subscriptionId != currentSubscriptionId) {
            throw RemoteControlSessionException(
                "protocol-error",
                "Resync subscription generation mismatch.",
            )
        }
        synchronized(lock) {
            if (generation == currentGeneration) autoResyncInFlight = false
        }
    }

    fun stop() {
        val frameSub: RpcSubscription?
        val fault: RemoteBridgeFaultListener?
        val subscription: String?
        val scope: CoroutineScope?
        val executor: ExecutorService?
        val wasActive: Boolean
        synchronized(lock) {
            wasActive = active || !stopped
            if (wasActive) {
                stopped = true
                active = false
                generation += 1
                subscription = subscriptionId
                subscriptionId = null
                frameSub = frameSubscription
                frameSubscription = null
                fault = faultListener
                faultListener = null
                scope = operationScope
                operationScope = null
                executor = callbackExecutor
                callbackExecutor = null
                autoResyncInFlight = false
                preActivationFault = false
                preActivationFrames.clear()
                sessions.clear()
                workspaceId = null
                logEpoch = null
                seq = 0L
            } else {
                subscription = null
                frameSub = null
                fault = null
                scope = null
                executor = null
            }
        }
        synchronized(callbackLock) {}
        if (!wasActive) return
        executor?.shutdownNow()
        scope?.cancel()
        fault?.let { runCatching { sessionClient.removeBridgeFaultListener(it) } }
        frameSub?.let { runCatching { it.dispose() } }
        if (subscription != null) {
            runCatching { sessionClient.launchUnsubscribeSessionsIndex(bridge, subscription) }
        }
    }

    // 点击校验读取当前有效快照，观察停止或桥接失效清空后返回 null 拒绝跳转
    fun currentSessionWorkspaceKey(sessionId: String): String? = synchronized(lock) {
        if (!active || stopped) return@synchronized null
        sessions[sessionId]?.workspaceId
    }

    internal suspend fun awaitDispatchIdle() {
        val executor = synchronized(lock) { callbackExecutor } ?: return
        val done = CompletableDeferred<Unit>()
        try {
            executor.execute { done.complete(Unit) }
        } catch (_: RejectedExecutionException) {
            return
        }
        done.await()
    }

    private fun isCurrentLocked(expectedGeneration: Int): Boolean =
        generation == expectedGeneration && active && !stopped

    private fun isCurrent(expectedGeneration: Int): Boolean =
        synchronized(lock) { isCurrentLocked(expectedGeneration) }

    private fun handleFrame(frame: SessionsIndexFrame, expectedGeneration: Int) {
        var events: List<ListenerEvent> = emptyList()
        var needResync = false
        synchronized(lock) {
            if (!isCurrentLocked(expectedGeneration)) return
            val expectedTopic = "sessions-index/${bridge.workspaceKey}"
            if (frame.topic != expectedTopic) return
            val currentSubscriptionId = subscriptionId
            if (currentSubscriptionId == null) {
                if (preActivationFrames.size < MAX_PRE_ACTIVATION_FRAMES) {
                    preActivationFrames.add(frame)
                }
                return
            }
            if (frame.subscriptionId != currentSubscriptionId) return
            when (val payload = frame.payload) {
                is SessionsIndexPayload.Snapshot -> {
                    val oldSessions = if (logEpoch != null) LinkedHashMap(sessions) else emptyMap()
                    val sameEpoch = logEpoch != null && logEpoch == payload.logEpoch
                    val newSessions = LinkedHashMap<String, SessionStatus>()
                    for (session in payload.sessions) {
                        newSessions[session.sessionId] = session
                    }
                    val resolved = resolveCleanupEvents(oldSessions, newSessions)
                    sessions.clear()
                    sessions.putAll(newSessions)
                    workspaceId = payload.workspaceId
                    logEpoch = payload.logEpoch
                    seq = frame.toSeq
                    autoResyncInFlight = false
                    events = ArrayList<ListenerEvent>(resolved.size + 1).apply {
                        addAll(resolved)
                        add(ListenerEvent.Snapshot(newSessions.values.toList(), sameEpoch))
                    }
                }
                is SessionsIndexPayload.Deltas -> {
                    if (logEpoch == null) {
                        needResync = true
                    } else if (frame.toSeq <= seq) {
                        return
                    } else if (frame.fromSeq != seq) {
                        needResync = true
                    } else {
                        val deltaEvents = ArrayList<ListenerEvent>()
                        for (delta in payload.deltas) {
                            when (delta) {
                                is SessionsIndexDelta.Upserted -> {
                                    val previous = sessions[delta.session.sessionId]
                                    val previousPending = previous?.pendingInteraction
                                    if (
                                        previousPending != null &&
                                        previousPending.interactionId !=
                                        delta.session.pendingInteraction?.interactionId
                                    ) {
                                        deltaEvents.add(
                                            ListenerEvent.Resolved(
                                                previous.sessionId,
                                                previousPending.interactionId,
                                            ),
                                        )
                                    }
                                    sessions[delta.session.sessionId] = delta.session
                                    deltaEvents.add(ListenerEvent.Upserted(delta.session))
                                }
                                is SessionsIndexDelta.Removed -> {
                                    val previous = sessions.remove(delta.sessionId)
                                    val previousPending = previous?.pendingInteraction
                                    if (previousPending != null) {
                                        deltaEvents.add(
                                            ListenerEvent.Resolved(
                                                delta.sessionId,
                                                previousPending.interactionId,
                                            ),
                                        )
                                    }
                                    deltaEvents.add(ListenerEvent.Removed(delta.sessionId))
                                }
                            }
                        }
                        seq = frame.toSeq
                        events = deltaEvents
                    }
                }
            }
            if (needResync && (subscriptionId == null || autoResyncInFlight)) {
                needResync = false
            }
        }
        if (events.isNotEmpty()) dispatch(expectedGeneration, events)
        if (needResync) scheduleAutoResync(expectedGeneration, forceSnapshot = true)
    }

    private fun resolveCleanupEvents(
        previous: Map<String, SessionStatus>,
        next: Map<String, SessionStatus>,
    ): List<ListenerEvent> {
        val events = ArrayList<ListenerEvent>()
        for ((sessionId, previousSession) in previous) {
            val previousInteractionId = previousSession.pendingInteraction?.interactionId ?: continue
            val nextInteractionId = next[sessionId]?.pendingInteraction?.interactionId
            if (previousInteractionId != nextInteractionId) {
                events.add(ListenerEvent.Resolved(sessionId, previousInteractionId))
            }
        }
        return events
    }

    private fun handleWireFault(reason: String, expectedGeneration: Int) {
        var shouldSchedule = false
        synchronized(lock) {
            if (!isCurrentLocked(expectedGeneration)) return
            if (subscriptionId == null) {
                preActivationFault = true
                return
            }
            shouldSchedule = true
        }
        if (shouldSchedule) scheduleAutoResync(expectedGeneration, forceSnapshot = true)
    }

    private fun scheduleAutoResync(expectedGeneration: Int, forceSnapshot: Boolean) {
        val scope = synchronized(lock) {
            if (!isCurrentLocked(expectedGeneration) || subscriptionId == null) return
            if (autoResyncInFlight) return
            autoResyncInFlight = true
            operationScope
        } ?: return
        scope.launch {
            var failure: Throwable? = null
            try {
                var currentSubscription: String? = null
                var base: SessionsIndexWatermark? = null
                synchronized(lock) {
                    if (isCurrentLocked(expectedGeneration)) {
                        currentSubscription = subscriptionId
                        base = if (logEpoch != null) SessionsIndexWatermark(logEpoch!!, seq) else null
                    }
                }
                val subscription = currentSubscription ?: return@launch
                val ack = sessionClient.resyncSessionsIndex(
                    bridge = bridge,
                    subscriptionId = subscription,
                    base = base,
                    forceSnapshot = forceSnapshot,
                )
                if (ack.subscriptionId != subscription) {
                    failure = RemoteControlSessionException(
                        "protocol-error",
                        "Resync subscription generation mismatch.",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                failure = error
            } finally {
                synchronized(lock) {
                    if (generation == expectedGeneration) autoResyncInFlight = false
                }
            }
            val resyncFailure = failure
            if (resyncFailure != null) {
                val reason = (resyncFailure as? RemoteControlSessionException)?.reason
                    ?: resyncFailure.message
                    ?: "resync-failed"
                synchronized(callbackLock) {
                    val allowed = synchronized(lock) {
                        isCurrentLocked(expectedGeneration)
                    }
                    if (allowed) {
                        try {
                            listener.onFault(reason)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    private fun handleBridgeFault(reason: String, expectedGeneration: Int) {
        synchronized(callbackLock) {
            var frameSub: RpcSubscription? = null
            var fault: RemoteBridgeFaultListener? = null
            var operationScopeToCancel: CoroutineScope? = null
            var executorToShutdown: ExecutorService? = null
            var shouldNotify = false
            synchronized(lock) {
                if (isCurrentLocked(expectedGeneration)) {
                    active = false
                    stopped = true
                    generation += 1
                    subscriptionId = null
                    frameSub = frameSubscription
                    frameSubscription = null
                    fault = faultListener
                    faultListener = null
                    operationScopeToCancel = operationScope
                    operationScope = null
                    executorToShutdown = callbackExecutor
                    callbackExecutor = null
                    preActivationFault = false
                    preActivationFrames.clear()
                    sessions.clear()
                    workspaceId = null
                    logEpoch = null
                    seq = 0L
                    autoResyncInFlight = false
                    shouldNotify = true
                }
            }
            if (!shouldNotify) return
            executorToShutdown?.shutdownNow()
            operationScopeToCancel?.cancel()
            frameSub?.let { runCatching { it.dispose() } }
            fault?.let { runCatching { sessionClient.removeBridgeFaultListener(it) } }
            try {
                listener.onFault(reason)
            } catch (_: Exception) {
            }
        }
    }

    private fun dispatch(expectedGeneration: Int, events: List<ListenerEvent>) {
        if (events.isEmpty()) return
        val executor = synchronized(lock) {
            if (!isCurrentLocked(expectedGeneration)) return
            callbackExecutor
        } ?: return
        try {
            executor.execute {
                synchronized(callbackLock) {
                    if (synchronized(lock) { isCurrentLocked(expectedGeneration) }) {
                        for (event in events) {
                            try {
                                when (event) {
                                    is ListenerEvent.Snapshot ->
                                        listener.onSnapshot(event.sessions, event.reconnect)
                                    is ListenerEvent.Resolved ->
                                        listener.onInteractionResolved(event.sessionId, event.interactionId)
                                    is ListenerEvent.Upserted -> listener.onUpserted(event.session)
                                    is ListenerEvent.Removed -> listener.onRemoved(event.sessionId)
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun createCallbackExecutor(): ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "sessions-index-observer-callbacks").apply { isDaemon = true }
        }

    private sealed interface ListenerEvent {
        data class Snapshot(val sessions: List<SessionStatus>, val reconnect: Boolean) : ListenerEvent

        data class Resolved(val sessionId: String, val interactionId: String) : ListenerEvent

        data class Upserted(val session: SessionStatus) : ListenerEvent

        data class Removed(val sessionId: String) : ListenerEvent
    }
}
