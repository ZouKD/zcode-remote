package dev.zcode.remote.terminal

import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

internal class TestRelayEndpoint(initialPaired: Boolean = true) : RemoteRelayEndpoint {
    var paired: Boolean = initialPaired
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<RelayTerminalListener>()
    private val outboundPayloads = ArrayList<JSONObject>()
    private val rpcQueue = ArrayDeque<JSONObject>()

    override fun addListener(listener: RelayTerminalListener) {
        listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: RelayTerminalListener) {
        listeners.remove(listener)
    }

    override fun isPaired(): Boolean = paired

    override fun sendAppPayload(payload: JSONObject): Boolean {
        if (!paired) return false
        val copy = JSONObject(payload.toString())
        synchronized(lock) {
            outboundPayloads.add(copy)
            val type = copy.opt("zcode_type") as? String
            if (type == "rpc-frame" || type == "rpc-frame-ack") {
                rpcQueue.addLast(copy)
            }
        }
        return true
    }

    fun deliverInbound(payload: JSONObject) {
        val copy = JSONObject(payload.toString())
        for (listener in listeners) {
            listener.onAppPayload(copy)
        }
    }

    fun updatePaired(value: Boolean) {
        paired = value
        val state = if (value) RelayState.Paired else RelayState.Reconnecting(1)
        for (listener in listeners) {
            listener.onStateChanged(state)
        }
    }

    fun outbound(): List<JSONObject> = synchronized(lock) { outboundPayloads.toList() }

    fun drainRpc(handler: (JSONObject) -> Unit) {
        while (true) {
            val next = synchronized(lock) {
                if (rpcQueue.isEmpty()) null else rpcQueue.removeFirst()
            } ?: return
            handler(next)
        }
    }

    fun listenerCount(): Int = listeners.size
}

internal class TestRequestIds(private val prefix: String = "req") {
    private var next = 0

    fun next(): String {
        next += 1
        return "$prefix-$next"
    }
}

internal data class TestHostRequest(
    val type: Int,
    val id: Int,
    val channel: String,
    val name: String,
    val arg: RpcValue,
) {
    fun callArgs(): List<RpcValue> = (arg as? RpcValue.Arr)?.values ?: emptyList()
}

internal class TestBridgeHost(
    val relay: TestRelayEndpoint,
    val bridge: BridgeContext,
) {
    private val hostOutbox = ArrayDeque<JSONObject>()
    val requests = ArrayList<TestHostRequest>()
    val listens = ArrayList<TestHostRequest>()
    val cancels = ArrayList<Int>()
    val disposes = ArrayList<Int>()
    var fault: String? = null
    var onRequest: ((TestHostRequest) -> Unit)? = null

    val transport: RpcFrameTransport = RpcFrameTransport(
        identity = RpcBridgeIdentity(
            bridge.bridgeSessionId,
            bridge.bridgeGeneration,
            bridge.recoveryId,
        ),
        sendPayload = { payload ->
            hostOutbox.addLast(JSONObject(payload.toString()))
            true
        },
        onLogicalMessage = { bytes -> handleLogical(bytes) },
        onTransportFault = { fault = it },
    )

    private fun handleLogical(bytes: ByteArray) {
        val values = VqlCodec.deserializeValues(bytes)
        val header = values.getOrNull(0) as? RpcValue.Arr ?: return
        val type = (header.values.getOrNull(0) as? RpcValue.IntValue)?.value ?: return
        val id = (header.values.getOrNull(1) as? RpcValue.IntValue)?.value ?: return
        when (type) {
            100, 102 -> {
                val channel = (header.values.getOrNull(2) as? RpcValue.Str)?.value ?: return
                val name = (header.values.getOrNull(3) as? RpcValue.Str)?.value ?: return
                val arg = values.getOrNull(1) ?: RpcValue.Undefined
                val request = TestHostRequest(type, id, channel, name, arg)
                requests.add(request)
                if (type == 102) listens.add(request)
                onRequest?.invoke(request)
            }
            101 -> cancels.add(id)
            103 -> disposes.add(id)
        }
    }

    fun pump() {
        var guard = 0
        while (guard++ < 2000) {
            var progressed = false
            relay.drainRpc { payload ->
                if (transport.accept(payload)) {
                    progressed = true
                }
            }
            while (hostOutbox.isNotEmpty()) {
                val payload = hostOutbox.removeFirst()
                relay.deliverInbound(payload)
                progressed = true
            }
            if (!progressed) return
        }
        fail("rpc pump did not settle")
    }

    fun sendLogical(values: List<RpcValue>) {
        val result = transport.sendLogicalMessage(VqlCodec.serializeValues(values))
        assertEquals(RpcSendResult.Sent, result)
    }

    fun sendInitialize() {
        sendLogical(listOf(RpcValue.Arr(listOf(RpcValue.IntValue(200))), RpcValue.Undefined))
    }

    fun respondSuccess(request: TestHostRequest, body: RpcValue) {
        sendLogical(
            listOf(
                RpcValue.Arr(listOf(RpcValue.IntValue(201), RpcValue.IntValue(request.id))),
                body,
            ),
        )
    }

    fun respondError(
        request: TestHostRequest,
        message: String,
        name: String = "Error",
        passthrough: Map<String, RpcValue> = emptyMap(),
    ) {
        val fields = LinkedHashMap<String, RpcValue>()
        fields["message"] = RpcValue.Str(message)
        fields["name"] = RpcValue.Str(name)
        fields.putAll(passthrough)
        sendLogical(
            listOf(
                RpcValue.Arr(listOf(RpcValue.IntValue(202), RpcValue.IntValue(request.id))),
                RpcValue.Obj(fields),
            ),
        )
    }

    fun fireEvent(listenId: Int, body: RpcValue) {
        sendLogical(
            listOf(
                RpcValue.Arr(listOf(RpcValue.IntValue(204), RpcValue.IntValue(listenId))),
                body,
            ),
        )
    }
}

internal suspend fun drive(
    host: TestBridgeHost,
    timeoutMs: Long = 3_000,
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (!condition()) {
        host.pump()
        yield()
        delay(1)
        if (System.nanoTime() > deadline) {
            fail("condition was not met within ${timeoutMs}ms")
        }
    }
    host.pump()
}

internal suspend fun openBridgeForTest(
    client: RemoteControlSessionClient,
    relay: TestRelayEndpoint,
    workspaceKey: String = "wk",
    workspacePath: String = "/$workspaceKey",
    workspaceIdentity: String? = null,
    taskId: String? = null,
): Pair<BridgeContext, JSONObject> = coroutineScope {
    val before = relay.outbound().size
    val deferred = async(start = CoroutineStart.UNDISPATCHED) {
        client.openBridge(workspaceKey, taskId)
    }
    val request = relay.outbound()
        .drop(before)
        .last { it.opt("zcode_type") == "workspace-bridge-open" }
    val ready = workspaceBridgeReadyJson(
        request,
        workspacePath = workspacePath,
        workspaceIdentity = workspaceIdentity,
    )
    relay.deliverInbound(ready)
    deferred.await() to ready
}

internal fun testObj(vararg pairs: Pair<String, Any?>): JSONObject {
    val obj = JSONObject()
    for ((key, value) in pairs) {
        obj.put(key, value)
    }
    return obj
}

internal fun testRpc(value: Any?): RpcValue = when (value) {
    is RpcValue -> value
    null -> RpcValue.Null
    is JSONObject -> {
        val fields = LinkedHashMap<String, RpcValue>()
        val keys = value.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val raw = if (value.isNull(key)) null else value.opt(key)
            fields[key] = testRpc(raw)
        }
        RpcValue.Obj(fields)
    }
    is JSONArray -> {
        val values = ArrayList<RpcValue>()
        for (index in 0 until value.length()) {
            values.add(testRpc(if (value.isNull(index)) null else value.opt(index)))
        }
        RpcValue.Arr(values)
    }
    is String -> RpcValue.Str(value)
    is Boolean -> RpcValue.Bool(value)
    is Int -> RpcValue.IntValue(value)
    is Long -> RpcValue.LongValue(value)
    is Double -> RpcValue.DoubleValue(value)
    is Map<*, *> -> {
        val fields = LinkedHashMap<String, RpcValue>()
        for ((key, nested) in value) {
            fields[key as String] = testRpc(nested)
        }
        RpcValue.Obj(fields)
    }
    is List<*> -> RpcValue.Arr(value.map { testRpc(it) })
    else -> error("unsupported test rpc value: ${value::class}")
}

internal fun testRpcObject(vararg pairs: Pair<String, Any?>): RpcValue.Obj {
    val fields = LinkedHashMap<String, RpcValue>()
    for ((key, value) in pairs) {
        fields[key] = testRpc(value)
    }
    return RpcValue.Obj(fields)
}

internal fun workspaceTargetJson(
    workspacePath: String,
    label: String = workspacePath,
    kind: String = "local",
    workspaceIdentity: String? = null,
    remoteSessionId: String? = null,
    connectionState: String? = null,
): JSONObject {
    val obj = JSONObject()
        .put("workspacePath", workspacePath)
        .put("label", label)
        .put("kind", kind)
    if (workspaceIdentity != null) obj.put("workspaceIdentity", workspaceIdentity)
    if (remoteSessionId != null) obj.put("remoteSessionId", remoteSessionId)
    if (connectionState != null) obj.put("connectionState", connectionState)
    return obj
}

internal fun bootstrapResponseJson(
    requestId: String,
    windowControlSessionId: String = "wc-1",
    desktopAppVersion: String? = "1.2.3",
    workspaces: List<JSONObject> = emptyList(),
    mobileViewState: JSONObject? = null,
): JSONObject {
    val result = JSONObject()
        .put("windowControlSessionId", windowControlSessionId)
        .put("workspaces", JSONArray(workspaces))
    if (desktopAppVersion != null) result.put("desktopAppVersion", desktopAppVersion)
    if (mobileViewState != null) result.put("mobileViewState", mobileViewState)
    return JSONObject()
        .put("zcode_type", "bootstrap-response")
        .put("requestId", requestId)
        .put("success", true)
        .put("result", result)
}

internal fun workspaceListResponseJson(
    requestId: String,
    workspaces: List<JSONObject> = emptyList(),
    activeWorkspaceKey: String? = null,
    activeTaskId: String? = null,
): JSONObject {
    val result = JSONObject().put("workspaces", JSONArray(workspaces))
    if (activeWorkspaceKey != null) result.put("activeWorkspaceKey", activeWorkspaceKey)
    if (activeTaskId != null) result.put("activeTaskId", activeTaskId)
    return JSONObject()
        .put("zcode_type", "workspace-list-response")
        .put("requestId", requestId)
        .put("success", true)
        .put("result", result)
}

internal fun appErrorJson(
    requestId: String?,
    reason: String,
    error: String = "failed",
    bridgeSessionId: String? = null,
): JSONObject {
    val obj = JSONObject()
        .put("zcode_type", "app-error")
        .put("reason", reason)
        .put("error", error)
    if (requestId != null) obj.put("requestId", requestId)
    if (bridgeSessionId != null) obj.put("bridgeSessionId", bridgeSessionId)
    return obj
}

internal fun workspaceBridgeErrorJson(
    requestId: String,
    reason: String,
    error: String = "bridge failed",
    bridgeSessionId: String? = null,
    bridgeGeneration: Int? = null,
    recoveryId: String? = null,
): JSONObject {
    val obj = JSONObject()
        .put("zcode_type", "workspace-bridge-error")
        .put("requestId", requestId)
        .put("reason", reason)
        .put("error", error)
    if (bridgeSessionId != null) obj.put("bridgeSessionId", bridgeSessionId)
    if (bridgeGeneration != null) obj.put("bridgeGeneration", bridgeGeneration)
    if (recoveryId != null) obj.put("recoveryId", recoveryId)
    return obj
}

internal fun workspaceBridgeReadyJson(
    request: JSONObject,
    workspacePath: String = "/${request.getString("workspaceKey")}",
    workspaceIdentity: String? = null,
    bridgeToken: String? = "bridge-token",
    topLevelBridgeSessionId: String = request.getString("bridgeSessionId"),
    nestedBridgeSessionId: String = request.getString("bridgeSessionId"),
    topLevelGeneration: Int? = request.opt("bridgeGeneration") as? Int,
    nestedGeneration: Int? = topLevelGeneration,
    includeNestedGeneration: Boolean = nestedGeneration != null,
    topLevelRecoveryId: String? = request.opt("recoveryId") as? String,
    nestedRecoveryId: String? = topLevelRecoveryId,
    includeNestedRecoveryId: Boolean = nestedRecoveryId != null,
    initialTaskId: String? = request.opt("taskId") as? String,
): JSONObject {
    val bridge = JSONObject().put("bridgeSessionId", nestedBridgeSessionId)
    if (includeNestedGeneration && nestedGeneration != null) {
        bridge.put("bridgeGeneration", nestedGeneration)
    }
    if (includeNestedRecoveryId && nestedRecoveryId != null) {
        bridge.put("recoveryId", nestedRecoveryId)
    }
    if (bridgeToken != null) bridge.put("bridgeToken", bridgeToken)
    if (workspaceIdentity != null) {
        bridge
            .put("kind", "remote")
            .put("workspaceKey", request.getString("workspaceKey"))
            .put("workspacePath", workspacePath)
            .put("workspaceIdentity", workspaceIdentity)
            .put("remoteSessionId", "remote-1")
    } else {
        bridge
            .put("kind", "local")
            .put("workspaceKey", request.getString("workspaceKey"))
            .put("workspacePath", workspacePath)
    }
    if (initialTaskId != null) bridge.put("initialTaskId", initialTaskId)
    val ready = JSONObject()
        .put("zcode_type", "workspace-bridge-ready")
        .put("requestId", request.getString("requestId"))
        .put("bridgeSessionId", topLevelBridgeSessionId)
    if (topLevelGeneration != null) ready.put("bridgeGeneration", topLevelGeneration)
    if (topLevelRecoveryId != null) ready.put("recoveryId", topLevelRecoveryId)
    ready.put("bridge", bridge)
    return ready
}

internal fun bridgeDegradedJson(
    bridgeSessionId: String,
    reason: String = "terminal-owner-ended",
    bridgeGeneration: Int? = null,
    recoveryId: String? = null,
): JSONObject {
    val obj = JSONObject()
        .put("zcode_type", "bridge-degraded")
        .put("bridgeSessionId", bridgeSessionId)
        .put("reason", reason)
    if (bridgeGeneration != null) obj.put("bridgeGeneration", bridgeGeneration)
    if (recoveryId != null) obj.put("recoveryId", recoveryId)
    return obj
}

internal fun sessionSummaryFrameJson(
    sessionId: String,
    workspaceId: String = "wk",
    title: String = "Session $sessionId",
    phase: String = "running",
    lastOutcome: String? = null,
    lastActivityAt: Long = 1_700_000_000_000L,
    pendingInteraction: JSONObject? = null,
    permissionCount: Int? = null,
    userInputCount: Int? = null,
    activeInputClientId: String? = null,
    extra: Map<String, Any?> = emptyMap(),
): JSONObject {
    val obj = JSONObject()
        .put("sessionId", sessionId)
        .put("workspaceId", workspaceId)
        .put("title", title)
        .put("phase", phase)
        .put("sessionEnded", phase.startsWith("completed"))
        .put("hasBackgroundWork", false)
        .put("lastActivityAt", lastActivityAt)
        .put("createdAt", 1_699_999_000_000L)
    if (lastOutcome != null) obj.put("lastOutcome", lastOutcome)
    if (pendingInteraction != null) obj.put("pendingInteraction", pendingInteraction)
    if (permissionCount != null || userInputCount != null) {
        obj.put(
            "pendingInteractionSummary",
            JSONObject()
                .put("permissionCount", permissionCount ?: 0)
                .put("userInputCount", userInputCount ?: 0),
        )
    }
    if (activeInputClientId != null) obj.put("activeInputClientId", activeInputClientId)
    for ((key, value) in extra) obj.put(key, value)
    return obj
}

internal fun snapshotLogicalFrameJson(
    workspaceKey: String,
    subscriptionId: String,
    logEpoch: String,
    fromSeq: Long,
    toSeq: Long,
    sessions: List<JSONObject>,
    topic: String = "sessions-index/$workspaceKey",
): JSONObject = JSONObject()
    .put("topic", topic)
    .put("subscriptionId", subscriptionId)
    .put("fromSeq", fromSeq)
    .put("toSeq", toSeq)
    .put("sentAt", 1_700_000_000_000L)
    .put(
        "payload",
        JSONObject()
            .put("kind", "snapshot")
            .put(
                "snapshot",
                JSONObject()
                    .put("protocolVersion", 1)
                    .put("workspaceId", workspaceKey)
                    .put("logEpoch", logEpoch)
                    .put("sessions", JSONArray(sessions)),
            ),
    )

internal fun deltasLogicalFrameJson(
    workspaceKey: String,
    subscriptionId: String,
    fromSeq: Long,
    toSeq: Long,
    deltas: List<JSONObject>,
    topic: String = "sessions-index/$workspaceKey",
): JSONObject = JSONObject()
    .put("topic", topic)
    .put("subscriptionId", subscriptionId)
    .put("fromSeq", fromSeq)
    .put("toSeq", toSeq)
    .put("sentAt", 1_700_000_000_000L)
    .put(
        "payload",
        JSONObject()
            .put("kind", "deltas")
            .put("deltas", JSONArray(deltas)),
    )

internal fun upsertDeltaJson(session: JSONObject): JSONObject =
    JSONObject().put("op", "session.upserted").put("session", session)

internal fun removedDeltaJson(sessionId: String): JSONObject =
    JSONObject().put("op", "session.removed").put("sessionId", sessionId)

internal fun testCrc32Hex(bytes: ByteArray): String {
    val crc = CRC32()
    crc.update(bytes)
    return String.format(Locale.US, "%08x", crc.value)
}

internal fun completeWireCandidate(
    topic: String,
    subscriptionId: String,
    deliveryKind: String = "online",
    logicalFrameId: String = "logical-1",
    logicalFrameOrdinal: Int = 1,
    frame: JSONObject,
): RpcValue.Obj = testRpcObject(
    "wireVersion" to 3,
    "kind" to "complete",
    "deliveryKind" to deliveryKind,
    "logicalFrameId" to logicalFrameId,
    "logicalFrameOrdinal" to logicalFrameOrdinal,
    "topic" to topic,
    "subscriptionId" to subscriptionId,
    "frame" to testRpc(frame),
)

internal fun fragmentWireCandidates(
    topic: String,
    subscriptionId: String,
    deliveryKind: String = "online",
    logicalFrameId: String = "logical-frag-1",
    logicalFrameOrdinal: Int = 1,
    frame: JSONObject,
    fragmentCount: Int = 2,
): List<RpcValue.Obj> {
    val bytes = frame.toString().toByteArray(Charsets.UTF_8)
    val checksum = testCrc32Hex(bytes)
    val chunkSize = (bytes.size + fragmentCount - 1) / fragmentCount
    val candidates = ArrayList<RpcValue.Obj>()
    for (index in 0 until fragmentCount) {
        val start = minOf(bytes.size, index * chunkSize)
        val end = minOf(bytes.size, start + chunkSize)
        val slice = bytes.copyOfRange(start, end)
        val dataBase64 = Base64.getEncoder().encodeToString(slice)
        candidates.add(
            testRpcObject(
                "wireVersion" to 3,
                "kind" to "fragment",
                "deliveryKind" to deliveryKind,
                "logicalFrameId" to logicalFrameId,
                "logicalFrameOrdinal" to logicalFrameOrdinal,
                "topic" to topic,
                "subscriptionId" to subscriptionId,
                "fragmentIndex" to index,
                "fragmentCount" to fragmentCount,
                "logicalBytes" to bytes.size,
                "checksum" to mapOf("algorithm" to "crc32", "value" to checksum),
                "dataBase64" to dataBase64,
            ),
        )
    }
    return candidates
}

internal fun hostHelloValue(): RpcValue.Obj = testRpcObject(
    "kind" to "hello",
    "protocolVersion" to 3,
    "connectionId" to "conn-1",
    "clientMode" to "web-remote-replayable",
    "deliveryProfile" to "replayable",
    "serverTime" to 1_700_000_000_000L,
    "capabilities" to mapOf(
        "nativeDialogs" to true,
        "localTerminal" to true,
        "binaryFrames" to false,
        "compression" to "none",
        "workflowRunDeltas" to true,
    ),
    "auth" to emptyMap<String, Any?>(),
)

internal fun subscribeAckValue(
    subscriptionId: String,
    mode: String = "snapshot",
    logEpoch: String = "epoch-1",
): RpcValue.Obj = testRpcObject(
    "ack" to mapOf(
        "subscriptionId" to subscriptionId,
        "mode" to mode,
        "logEpoch" to logEpoch,
    ),
)

internal class TestObserverResponder(val host: TestBridgeHost) {
    var subscriptionId = "sub-1"
    var logEpoch = "epoch-1"
    var subscribeMode = "snapshot"
    var listenId: Int? = null

    fun handle(request: TestHostRequest) {
        when {
            request.channel == "zcode-agent" && request.name == "helloConversationV4" ->
                host.respondSuccess(request, hostHelloValue())
            request.channel == "zcode-agent" && request.name == "initializeConversationV4" ->
                host.respondSuccess(request, RpcValue.Undefined)
            request.channel == "zcode-agent" && request.name == "onDynamicSessionsIndexFrame" -> {
                listenId = request.id
            }
            request.channel == "zcode-agent" && request.name == "subscribeSessionsIndexV4" ->
                host.respondSuccess(
                    request,
                    subscribeAckValue(subscriptionId, subscribeMode, logEpoch),
                )
            request.channel == "zcode-agent" && request.name == "resyncSessionsIndexV4" ->
                host.respondSuccess(request, subscribeAckValue(subscriptionId, "snapshot", logEpoch))
            request.channel == "zcode-agent" && request.name == "unsubscribeSessionsIndexV4" ->
                host.respondSuccess(request, RpcValue.Undefined)
            else -> error("unexpected host request: ${request.channel}.${request.name}")
        }
    }
}

internal class RecordingSessionsIndexListener : SessionsIndexListener {
    val snapshots = ArrayList<Pair<List<SessionStatus>, Boolean>>()
    val upserted = ArrayList<SessionStatus>()
    val removed = ArrayList<String>()
    val resolved = ArrayList<Pair<String, String>>()
    val faults = ArrayList<String>()

    override fun onSnapshot(sessions: List<SessionStatus>, reconnect: Boolean) {
        snapshots.add(sessions to reconnect)
    }

    override fun onUpserted(session: SessionStatus) {
        upserted.add(session)
    }

    override fun onRemoved(sessionId: String) {
        removed.add(sessionId)
    }

    override fun onInteractionResolved(sessionId: String, interactionId: String) {
        resolved.add(sessionId to interactionId)
    }

    override fun onFault(reason: String) {
        faults.add(reason)
    }
}

internal class ObserverTestScript(
    val relay: TestRelayEndpoint,
    val client: RemoteControlSessionClient,
    val bridge: BridgeContext,
    val host: TestBridgeHost,
    val listener: RecordingSessionsIndexListener,
    val responder: TestObserverResponder,
    val observer: SessionsIndexObserver,
) {
    private var nextOrdinal = 0
    private var nextFrameId = 0
    val topic: String get() = "sessions-index/${bridge.workspaceKey}"
    val subscriptionId: String get() = responder.subscriptionId

    fun listenId(): Int = responder.listenId ?: run {
        fail("listen was not registered")
        throw AssertionError("unreachable")
    }

    fun callRequests(name: String): List<TestHostRequest> =
        host.requests.filter { it.name == name }

    suspend fun fireWire(wire: RpcValue.Obj) {
        host.fireEvent(listenId(), wire)
        host.pump()
        observer.awaitDispatchIdle()
    }

    suspend fun fireLogicalFrame(
        frame: JSONObject,
        deliveryKind: String = "online",
        topic: String = this.topic,
        subscriptionId: String = this.subscriptionId,
        logicalFrameId: String? = null,
        logicalFrameOrdinal: Int? = null,
    ) {
        val ordinal = logicalFrameOrdinal ?: (++nextOrdinal)
        val id = logicalFrameId ?: "logical-${++nextFrameId}"
        fireWire(
            completeWireCandidate(
                topic = topic,
                subscriptionId = subscriptionId,
                deliveryKind = deliveryKind,
                logicalFrameId = id,
                logicalFrameOrdinal = ordinal,
                frame = frame,
            ),
        )
    }

    suspend fun requestResync(forceSnapshot: Boolean = true) {
        coroutineScope {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) {
                observer.requestResync(forceSnapshot)
            }
            drive(host) { deferred.isCompleted }
            deferred.await()
        }
    }
}

internal suspend fun startObserverTestScript(
    workspaceKey: String = "wk",
    workspacePath: String = "/$workspaceKey",
    workspaceIdentity: String? = null,
): ObserverTestScript = coroutineScope {
    val relay = TestRelayEndpoint()
    val requestIds = TestRequestIds()
    val client = RemoteControlSessionClient(
        endpoint = relay,
        terminalClientSessionId = "terminal-1",
        requestIdFactory = { requestIds.next() },
        requestTimeoutMs = 2_000L,
        deadlineTickIntervalMs = 60_000L,
    )
    val (bridge, _) = openBridgeForTest(
        client,
        relay,
        workspaceKey = workspaceKey,
        workspacePath = workspacePath,
        workspaceIdentity = workspaceIdentity,
    )
    val listener = RecordingSessionsIndexListener()
    val observer = SessionsIndexObserver(bridge, client, listener)
    val host = TestBridgeHost(relay, bridge)
    val responder = TestObserverResponder(host)
    host.onRequest = { responder.handle(it) }
    host.sendInitialize()
    val start = async(start = CoroutineStart.UNDISPATCHED) { observer.start() }
    drive(host) { start.isCompleted }
    start.await()
    ObserverTestScript(relay, client, bridge, host, listener, responder, observer)
}

internal fun runTerminalStateTest(block: suspend CoroutineScope.() -> Unit) {
    runBlocking {
        supervisorScope {
            block()
        }
    }
}

internal suspend fun expectSessionFailure(block: suspend () -> Unit): RemoteControlSessionException {
    try {
        block()
    } catch (error: RemoteControlSessionException) {
        return error
    } catch (error: Throwable) {
        fail("expected RemoteControlSessionException but got $error")
        throw AssertionError("unreachable")
    }
    fail("expected RemoteControlSessionException")
    throw AssertionError("unreachable")
}

class RemoteControlSessionClientTest {
    @Test
    fun bootstrapMatchesRequestIdAndEncodesTerminalClientSessionId() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val call = async(start = CoroutineStart.UNDISPATCHED) { client.bootstrap() }
        val request = relay.outbound().single()
        assertEquals("bootstrap-request", request.getString("zcode_type"))
        assertEquals("req-1", request.getString("requestId"))
        assertEquals("terminal-1", request.getString("terminalClientSessionId"))

        relay.deliverInbound(
            bootstrapResponseJson(
                requestId = "other-request",
                windowControlSessionId = "wc-other",
            ),
        )
        assertFalse(call.isCompleted)

        val workspaces = listOf(
            workspaceTargetJson("/local", label = "Local"),
            workspaceTargetJson(
                "/remote",
                label = "Remote",
                kind = "remote",
                workspaceIdentity = "id-remote",
                remoteSessionId = "remote-1",
                connectionState = "connected",
            ),
        )
        relay.deliverInbound(
            bootstrapResponseJson(
                requestId = "req-1",
                windowControlSessionId = "wc-1",
                desktopAppVersion = "1.2.3",
                workspaces = workspaces,
                mobileViewState = JSONObject()
                    .put("activeWorkspaceKey", "/local")
                    .put("activeTaskId", "task-1")
                    .put("updatedAt", 100L),
            ),
        )
        val result = call.await()
        assertEquals("wc-1", result.windowControlSessionId)
        assertEquals("1.2.3", result.desktopAppVersion)
        assertEquals(2, result.workspaces.size)
        assertEquals("id-remote", result.workspaces[1].workspaceIdentity)
        assertEquals("remote-1", result.workspaces[1].remoteSessionId)
        assertEquals("/local", result.mobileViewState?.activeWorkspaceKey)
        assertEquals("task-1", result.mobileViewState?.activeTaskId)
        assertEquals(100L, result.mobileViewState?.updatedAt)
        client.disconnect()
    }

    @Test
    fun bootstrapClassifiesAppErrorResponseWithoutConsumingOtherRequestIds() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val call = async(start = CoroutineStart.UNDISPATCHED) { client.bootstrap() }
        val requestId = relay.outbound().single().getString("requestId")

        relay.deliverInbound(appErrorJson("foreign", "session-expired", "not ours"))
        assertFalse(call.isCompleted)
        relay.deliverInbound(appErrorJson(requestId, "session-expired", "expired"))
        val error = expectSessionFailure { call.await() }
        assertEquals("session-expired", error.reason)
        assertEquals("expired", error.message)
        assertEquals(requestId, error.requestId)
        client.disconnect()
    }

    @Test
    fun bootstrapTimeoutAndUnavailableRelayAreClassified() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { TestRequestIds().next() },
            requestTimeoutMs = 40L,
            deadlineTickIntervalMs = 60_000L,
        )
        val timeout = expectSessionFailure { client.bootstrap() }
        assertEquals("desktop-bootstrap-timeout", timeout.reason)
        assertEquals(1, relay.outbound().size)

        val pairedRelay = TestRelayEndpoint(initialPaired = false)
        val unpairedClient = RemoteControlSessionClient(
            endpoint = pairedRelay,
            terminalClientSessionId = "terminal-2",
            requestIdFactory = { TestRequestIds().next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val unavailable = expectSessionFailure { unpairedClient.bootstrap() }
        assertEquals("relay-unavailable", unavailable.reason)
        client.disconnect()
        unpairedClient.disconnect()
    }

    @Test
    fun listWorkspacesMatchesRequestIdAndClassifiesErrors() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val call = async(start = CoroutineStart.UNDISPATCHED) { client.listWorkspaces() }
        val request = relay.outbound().single()
        assertEquals("workspace-list-request", request.getString("zcode_type"))
        assertEquals("req-1", request.getString("requestId"))

        relay.deliverInbound(
            workspaceListResponseJson(
                requestId = "req-1",
                workspaces = listOf(workspaceTargetJson("/local")),
                activeWorkspaceKey = "/local",
                activeTaskId = "task-1",
            ),
        )
        val result = call.await()
        assertEquals("/local", result.activeWorkspaceKey)
        assertEquals("task-1", result.activeTaskId)
        assertEquals(1, result.workspaces.size)

        val errorCall = async(start = CoroutineStart.UNDISPATCHED) { client.listWorkspaces() }
        val errorRequest = relay.outbound().last()
        assertEquals("req-2", errorRequest.getString("requestId"))
        relay.deliverInbound(
            appErrorJson("req-2", "unsupported-action", "Desktop does not recognize payload"),
        )
        val error = expectSessionFailure { errorCall.await() }
        assertEquals("unsupported-action", error.reason)
        assertEquals("Desktop does not recognize payload", error.message)
        client.disconnect()
    }

    @Test
    fun openBridgeEncodesFreshIdentityAndParsesTopLevelAndNestedReadyFields() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val first = coroutineScope {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) {
                client.openBridgeDetailed("wk")
            }
            val request = relay.outbound().single()
            assertEquals("workspace-bridge-open", request.getString("zcode_type"))
            assertEquals("req-1", request.getString("requestId"))
            assertEquals("terminal-1", request.getString("terminalClientSessionId"))
            assertEquals("req-2", request.getString("bridgeSessionId"))
            assertEquals(1, request.getInt("bridgeGeneration"))
            assertEquals("wk", request.getString("workspaceKey"))
            assertFalse(request.has("taskId"))
            assertFalse(request.has("recoveryId"))

            relay.deliverInbound(
                workspaceBridgeReadyJson(
                    request,
                    workspacePath = "/workspace/wk",
                    bridgeToken = "token-1",
                    topLevelGeneration = 5,
                    nestedGeneration = 5,
                    topLevelRecoveryId = "recovery-1",
                    nestedRecoveryId = "recovery-1",
                ),
            )
            deferred.await()
        }
        assertEquals("wk", first.context.workspaceKey)
        assertEquals("req-2", first.context.bridgeSessionId)
        assertEquals(5, first.context.bridgeGeneration)
        assertEquals("recovery-1", first.context.recoveryId)
        assertEquals("terminal-1", first.context.terminalClientSessionId)
        assertEquals("req-2", first.ready.bridgeSessionId)
        assertEquals("token-1", first.ready.bridgeToken)
        assertEquals("/workspace/wk", first.ready.workspacePath)

        val second = coroutineScope {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) {
                client.openBridge("wk", taskId = "task-9")
            }
            val request = relay.outbound().last()
            assertEquals("req-3", request.getString("requestId"))
            assertEquals("req-4", request.getString("bridgeSessionId"))
            assertEquals(2, request.getInt("bridgeGeneration"))
            assertEquals("terminal-1", request.getString("terminalClientSessionId"))
            assertEquals("wk", request.getString("workspaceKey"))
            assertEquals("task-9", request.getString("taskId"))
            relay.deliverInbound(workspaceBridgeReadyJson(request, workspacePath = "/workspace/wk"))
            deferred.await()
        }
        assertEquals("req-4", second.bridgeSessionId)
        assertEquals(2, second.bridgeGeneration)
        assertEquals("terminal-1", second.terminalClientSessionId)
        client.disconnect()
    }

    @Test
    fun openBridgeValidatesTopLevelAgainstNestedReadyIdentity() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )

        val sessionMismatch = async(start = CoroutineStart.UNDISPATCHED) { client.openBridge("wk") }
        val firstRequest = relay.outbound().last()
        relay.deliverInbound(
            workspaceBridgeReadyJson(
                firstRequest,
                nestedBridgeSessionId = "different-session",
                topLevelGeneration = 1,
                nestedGeneration = 1,
            ),
        )
        val mismatchError = expectSessionFailure { sessionMismatch.await() }
        assertEquals("protocol-error", mismatchError.reason)

        val generationMismatch = async(start = CoroutineStart.UNDISPATCHED) { client.openBridge("wk") }
        val secondRequest = relay.outbound().last()
        relay.deliverInbound(
            workspaceBridgeReadyJson(
                secondRequest,
                topLevelGeneration = 2,
                nestedGeneration = 9,
            ),
        )
        val generationError = expectSessionFailure { generationMismatch.await() }
        assertEquals("protocol-error", generationError.reason)
        client.disconnect()
    }

    @Test
    fun openBridgeIgnoresUnmatchedReadyAndClassifiesBridgeError() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val call = async(start = CoroutineStart.UNDISPATCHED) { client.openBridge("wk") }
        val request = relay.outbound().single()
        val wrongReady = workspaceBridgeReadyJson(request).apply {
            put("requestId", "other-request")
        }
        relay.deliverInbound(wrongReady)
        assertFalse(call.isCompleted)

        relay.deliverInbound(
            workspaceBridgeErrorJson(
                requestId = request.getString("requestId"),
                reason = "workspace-closed",
                error = "workspace is closed",
                bridgeSessionId = request.getString("bridgeSessionId"),
            ),
        )
        val error = expectSessionFailure { call.await() }
        assertEquals("workspace-closed", error.reason)
        assertEquals("workspace is closed", error.message)
        client.disconnect()
    }

    @Test
    fun bridgeDegradedReportsFaultAndDisposesActiveBridge() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val faults = ArrayList<String>()
        val listener = object : RemoteBridgeFaultListener {
            override fun onBridgeFault(reason: String) {
                faults.add(reason)
            }
        }
        client.addBridgeFaultListener(listener)
        val (bridge, _) = openBridgeForTest(client, relay, workspaceKey = "wk")

        relay.deliverInbound(bridgeDegradedJson("foreign-bridge", reason = "buffer-timeout"))
        assertTrue(faults.isEmpty())

        relay.deliverInbound(
            bridgeDegradedJson(
                bridge.bridgeSessionId,
                reason = "terminal-owner-ended",
                bridgeGeneration = bridge.bridgeGeneration,
            ),
        )
        assertEquals(listOf("terminal-owner-ended"), faults)
        val error = expectSessionFailure {
            client.ensureConversationHandshake(bridge)
        }
        assertEquals("protocol-error", error.reason)
        client.removeBridgeFaultListener(listener)
        client.disconnect()
    }

    @Test
    fun handshakeUsesHostCapabilitiesAndClientHelloContract() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val requestIds = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { requestIds.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val (bridge, _) = openBridgeForTest(client, relay, workspaceKey = "wk")
        val host = TestBridgeHost(relay, bridge)
        host.onRequest = { request ->
            when (request.name) {
                "helloConversationV4" -> host.respondSuccess(request, hostHelloValue())
                "initializeConversationV4" -> host.respondSuccess(request, RpcValue.Undefined)
                else -> error("unexpected request ${request.name}")
            }
        }
        host.sendInitialize()
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            client.ensureConversationHandshake(bridge)
        }
        drive(host) { handshake.isCompleted }
        val hello = handshake.await()
        assertEquals(3, hello.protocolVersion)
        assertEquals("web-remote-replayable", hello.clientMode)

        val helloRequest = host.requests.single { it.name == "helloConversationV4" }
        assertEquals(100, helloRequest.type)
        assertEquals("zcode-agent", helloRequest.channel)
        assertTrue(helloRequest.callArgs().isEmpty())

        val initializeRequest = host.requests.single { it.name == "initializeConversationV4" }
        assertEquals(100, initializeRequest.type)
        assertEquals("zcode-agent", initializeRequest.channel)
        val clientHello = initializeRequest.callArgs().single() as RpcValue.Obj
        assertEquals(RpcValue.Str("clientHello"), clientHello.fields["kind"])
        assertEquals(RpcValue.IntValue(3), clientHello.fields["protocolVersion"])
        assertEquals(RpcValue.Str("terminal-1"), clientHello.fields["clientId"])
        assertEquals(RpcValue.Str("web"), clientHello.fields["clientKind"])
        assertEquals(RpcValue.Str("unknown"), clientHello.fields["appVersion"])
        val capabilities = clientHello.fields["capabilities"] as RpcValue.Obj
        assertEquals(
            setOf("workspaceHookReviewUi", "workflowRunDeltas"),
            capabilities.fields.keys,
        )
        assertEquals(RpcValue.Bool(true), capabilities.fields["workspaceHookReviewUi"])
        assertEquals(RpcValue.Bool(true), capabilities.fields["workflowRunDeltas"])
        assertNull(host.fault)
        client.disconnect()
    }

    @Test
    fun sessionsIndexRpcListenSubscribeResyncUnsubscribeMatchTsContract() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val requestIds = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { requestIds.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val (bridge, _) = openBridgeForTest(
            client,
            relay,
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
            workspaceIdentity = "identity-1",
        )
        val host = TestBridgeHost(relay, bridge)
        val responder = TestObserverResponder(host)
        host.onRequest = { responder.handle(it) }
        host.sendInitialize()

        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            client.ensureConversationHandshake(bridge)
        }
        drive(host) { handshake.isCompleted }
        handshake.await()

        val frames = ArrayList<SessionsIndexFrame>()
        val faults = ArrayList<String>()
        val subscription = client.listenSessionsIndexFrames(
            bridge,
            onFrame = { frames.add(it) },
            onFault = { faults.add(it) },
        )
        host.pump()
        val listenRequest = host.listens.single { it.name == "onDynamicSessionsIndexFrame" }
        assertEquals("zcode-agent", listenRequest.channel)
        val listenArg = listenRequest.arg as RpcValue.Obj
        assertEquals(
            setOf("workspacePath", "workspaceIdentity"),
            listenArg.fields.keys,
        )
        assertEquals(RpcValue.Str("/workspace/wk"), listenArg.fields["workspacePath"])
        assertEquals(RpcValue.Str("identity-1"), listenArg.fields["workspaceIdentity"])

        val subscribe = async(start = CoroutineStart.UNDISPATCHED) {
            client.subscribeSessionsIndex(bridge, base = null, visibility = "background")
        }
        drive(host) { subscribe.isCompleted }
        val ack = subscribe.await()
        assertEquals("sub-1", ack.subscriptionId)
        assertEquals("snapshot", ack.mode)
        assertEquals("epoch-1", ack.logEpoch)
        val subscribeRequest = host.requests.last { it.name == "subscribeSessionsIndexV4" }
        val subscribeParams = subscribeRequest.callArgs().single() as RpcValue.Obj
        assertEquals(
            mapOf(
                "workspacePath" to RpcValue.Str("/workspace/wk"),
                "workspaceIdentity" to RpcValue.Str("identity-1"),
                "runtimePolicy" to RpcValue.Str("existing-only"),
                "visibility" to RpcValue.Str("background"),
            ),
            subscribeParams.fields,
        )

        val resync = async(start = CoroutineStart.UNDISPATCHED) {
            client.resyncSessionsIndex(
                bridge,
                subscriptionId = "sub-1",
                base = SessionsIndexWatermark("epoch-1", 7),
                forceSnapshot = true,
            )
        }
        drive(host) { resync.isCompleted }
        val resyncAck = resync.await()
        assertEquals("sub-1", resyncAck.subscriptionId)
        val resyncRequest = host.requests.last { it.name == "resyncSessionsIndexV4" }
        val resyncParams = resyncRequest.callArgs().single() as RpcValue.Obj
        val resyncBase = resyncParams.fields["base"] as RpcValue.Obj
        assertEquals(RpcValue.Str("epoch-1"), resyncBase.fields["logEpoch"])
        assertEquals(RpcValue.IntValue(7), resyncBase.fields["seq"])
        assertEquals(
            RpcValue.Str("/workspace/wk"),
            resyncParams.fields["workspacePath"],
        )
        assertEquals(
            RpcValue.Str("identity-1"),
            resyncParams.fields["workspaceIdentity"],
        )
        assertEquals(RpcValue.Str("sub-1"), resyncParams.fields["subscriptionId"])
        assertEquals(RpcValue.Bool(true), resyncParams.fields["forceSnapshot"])
        assertEquals(RpcValue.Str("existing-only"), resyncParams.fields["runtimePolicy"])

        val resyncWithoutBase = async(start = CoroutineStart.UNDISPATCHED) {
            client.resyncSessionsIndex(
                bridge,
                subscriptionId = "sub-1",
                base = null,
                forceSnapshot = false,
            )
        }
        drive(host) { resyncWithoutBase.isCompleted }
        resyncWithoutBase.await()
        val secondResyncParams = host.requests
            .last { it.name == "resyncSessionsIndexV4" }
            .callArgs()
            .single() as RpcValue.Obj
        assertEquals(RpcValue.Null, secondResyncParams.fields["base"])
        assertEquals(RpcValue.Bool(false), secondResyncParams.fields["forceSnapshot"])

        val unsubscribe = async(start = CoroutineStart.UNDISPATCHED) {
            client.unsubscribeSessionsIndex(bridge, "sub-1")
        }
        drive(host) { unsubscribe.isCompleted }
        unsubscribe.await()
        val unsubscribeParams = host.requests
            .last { it.name == "unsubscribeSessionsIndexV4" }
            .callArgs()
            .single() as RpcValue.Obj
        assertEquals(
            mapOf(
                "workspacePath" to RpcValue.Str("/workspace/wk"),
                "workspaceIdentity" to RpcValue.Str("identity-1"),
                "subscriptionId" to RpcValue.Str("sub-1"),
                "runtimePolicy" to RpcValue.Str("existing-only"),
            ),
            unsubscribeParams.fields,
        )

        subscription.dispose()
        host.pump()
        assertTrue(host.disposes.contains(listenRequest.id))
        assertTrue(faults.isEmpty())
        client.disconnect()
    }

    @Test
    fun listenDecodesCompleteAndFragmentedSessionsIndexWireFrames() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val requestIds = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { requestIds.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val (bridge, _) = openBridgeForTest(client, relay, workspaceKey = "wk")
        val host = TestBridgeHost(relay, bridge)
        val responder = TestObserverResponder(host)
        host.onRequest = { responder.handle(it) }
        host.sendInitialize()
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            client.ensureConversationHandshake(bridge)
        }
        drive(host) { handshake.isCompleted }
        handshake.await()

        val subscribe = async(start = CoroutineStart.UNDISPATCHED) {
            client.subscribeSessionsIndex(bridge)
        }
        drive(host) { subscribe.isCompleted }
        subscribe.await()

        val frames = ArrayList<SessionsIndexFrame>()
        val faults = ArrayList<String>()
        val subscription = client.listenSessionsIndexFrames(
            bridge,
            onFrame = { frames.add(it) },
            onFault = { faults.add(it) },
        )
        host.pump()
        val listenId = host.listens.last { it.name == "onDynamicSessionsIndexFrame" }.id

        val pending = JSONObject()
            .put("interactionId", "interaction-1")
            .put("kind", "userInput")
            .put("toolName", "ExitPlanMode")
            .put(
                "autoResolution",
                JSONObject()
                    .put("state", "visibleCountdown")
                    .put("startedAt", 10L)
                    .put("visibleAt", 20L)
                    .put("deadlineAt", 30L),
            )
        val sessions = listOf(
            sessionSummaryFrameJson(
                sessionId = "s-1",
                workspaceId = "wk",
                title = "Build feature",
                phase = "running",
                lastOutcome = "error",
                lastActivityAt = 1_700_000_000_123L,
                pendingInteraction = pending,
                permissionCount = 2,
                userInputCount = 3,
                activeInputClientId = "client-1",
            ),
            sessionSummaryFrameJson(
                sessionId = "s-2",
                workspaceId = "wk",
                title = "Minimal",
                phase = "draft",
            ),
        )
        val snapshotFrame = snapshotLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = "sub-1",
            logEpoch = "epoch-1",
            fromSeq = 0L,
            toSeq = 4L,
            sessions = sessions,
        )
        host.fireEvent(
            listenId,
            completeWireCandidate(
                topic = "sessions-index/wk",
                subscriptionId = "sub-1",
                deliveryKind = "initial",
                logicalFrameId = "logical-complete",
                logicalFrameOrdinal = 1,
                frame = snapshotFrame,
            ),
        )
        host.pump()
        assertEquals(1, frames.size)
        val frame = frames.single()
        assertEquals("sessions-index/wk", frame.topic)
        assertEquals("sub-1", frame.subscriptionId)
        assertEquals(0L, frame.fromSeq)
        assertEquals(4L, frame.toSeq)
        assertEquals("initial", frame.deliveryKind)
        val payload = frame.payload as SessionsIndexPayload.Snapshot
        assertEquals("wk", payload.workspaceId)
        assertEquals("epoch-1", payload.logEpoch)
        assertEquals(2, payload.sessions.size)
        val first = payload.sessions[0]
        assertEquals("s-1", first.sessionId)
        assertEquals("wk", first.workspaceId)
        assertEquals("Build feature", first.title)
        assertEquals("running", first.phase)
        assertEquals("error", first.lastOutcome)
        assertEquals(1_700_000_000_123L, first.lastActivityAt)
        assertEquals("interaction-1", first.pendingInteraction?.interactionId)
        assertEquals("userInput", first.pendingInteraction?.kind)
        assertEquals("ExitPlanMode", first.pendingInteraction?.toolName)
        assertEquals("visibleCountdown", first.pendingInteraction?.autoResolution?.state)
        assertEquals(10L, first.pendingInteraction?.autoResolution?.startedAt)
        assertEquals(20L, first.pendingInteraction?.autoResolution?.visibleAt)
        assertEquals(30L, first.pendingInteraction?.autoResolution?.deadlineAt)
        assertEquals(2, first.permissionCount)
        assertEquals(3, first.userInputCount)
        assertEquals("client-1", first.activeInputClientId)
        val second = payload.sessions[1]
        assertEquals("s-2", second.sessionId)
        assertNull(second.pendingInteraction)
        assertEquals(0, second.permissionCount)
        assertEquals(0, second.userInputCount)
        assertNull(second.lastOutcome)
        assertNull(second.activeInputClientId)

        val deltaFrame = deltasLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = "sub-1",
            fromSeq = 4L,
            toSeq = 5L,
            deltas = listOf(
                upsertDeltaJson(
                    sessionSummaryFrameJson(
                        sessionId = "s-3",
                        workspaceId = "wk",
                        title = "Fragmented",
                        phase = "completedSuccess",
                    ),
                ),
            ),
        )
        val fragments = fragmentWireCandidates(
            topic = "sessions-index/wk",
            subscriptionId = "sub-1",
            deliveryKind = "online",
            logicalFrameId = "logical-fragment",
            logicalFrameOrdinal = 2,
            frame = deltaFrame,
            fragmentCount = 3,
        )
        fragments.forEach { fragment ->
            host.fireEvent(listenId, fragment)
            host.pump()
        }
        assertEquals(2, frames.size)
        val assembled = frames[1]
        assertEquals(4L, assembled.fromSeq)
        assertEquals(5L, assembled.toSeq)
        val deltas = assembled.payload as SessionsIndexPayload.Deltas
        assertEquals(1, deltas.deltas.size)
        val upsert = deltas.deltas.single() as SessionsIndexDelta.Upserted
        assertEquals("s-3", upsert.session.sessionId)
        assertEquals("completedSuccess", upsert.session.phase)
        assertTrue(faults.isEmpty())
        subscription.dispose()
        client.disconnect()
    }

    @Test
    fun disconnectRejectsPendingRequestsAndRemovesRelayListener() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 5_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val call = async(start = CoroutineStart.UNDISPATCHED) { client.bootstrap() }
        assertTrue(relay.listenerCount() > 0)
        client.disconnect()
        val error = expectSessionFailure { call.await() }
        assertEquals("desktop-disconnected", error.reason)
        assertEquals(0, relay.listenerCount())
        val afterDisconnect = expectSessionFailure { client.bootstrap() }
        assertEquals("desktop-disconnected", afterDisconnect.reason)
    }

    @Test
    fun openBridgeEncodesRecoveryIdForDegradedRecovery() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val ids = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { ids.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val context = coroutineScope {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) {
                client.openBridge("wk", null, "recovery-7")
            }
            val request = relay.outbound().single()
            assertEquals("workspace-bridge-open", request.getString("zcode_type"))
            assertEquals("recovery-7", request.getString("recoveryId"))
            assertEquals("wk", request.getString("workspaceKey"))
            relay.deliverInbound(
                workspaceBridgeReadyJson(
                    request,
                    workspacePath = "/workspace/wk",
                    bridgeToken = null,
                ),
            )
            deferred.await()
        }
        assertEquals("wk", context.workspaceKey)
        assertEquals("recovery-7", context.recoveryId)
        assertEquals("terminal-1", context.terminalClientSessionId)
        client.disconnect()
    }

    @Test
    fun wireDecoderIgnoresStaleOrdinalWhileHigherOrdinalAssemblyActive() {
        val decoder = SessionsIndexWireDecoder()
        val topic = "sessions-index/wk"
        val subscriptionId = "sub-1"
        val snapshot = snapshotLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = subscriptionId,
            logEpoch = "epoch-1",
            fromSeq = 0L,
            toSeq = 5L,
            sessions = listOf(sessionSummaryFrameJson(sessionId = "s-1", workspaceId = "wk")),
        )
        val first = decoder.accept(
            completeWireCandidate(
                topic = topic,
                subscriptionId = subscriptionId,
                deliveryKind = "online",
                logicalFrameId = "logical-5",
                logicalFrameOrdinal = 5,
                frame = snapshot,
            ),
        )
        assertEquals(1, first.size)
        assertTrue(first.single() is SessionsIndexDecodeResult.Delivered)

        val delta = deltasLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = subscriptionId,
            fromSeq = 5L,
            toSeq = 6L,
            deltas = listOf(
                upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-2", workspaceId = "wk")),
            ),
        )
        val fragments = fragmentWireCandidates(
            topic = topic,
            subscriptionId = subscriptionId,
            deliveryKind = "online",
            logicalFrameId = "logical-10",
            logicalFrameOrdinal = 10,
            frame = delta,
            fragmentCount = 2,
        )
        assertTrue(decoder.accept(fragments[0]).isEmpty())
        val stale = decoder.accept(
            completeWireCandidate(
                topic = topic,
                subscriptionId = subscriptionId,
                deliveryKind = "online",
                logicalFrameId = "stale-7",
                logicalFrameOrdinal = 7,
                frame = snapshot,
            ),
        )
        assertTrue(stale.isEmpty())
        val completed = decoder.accept(fragments[1])
        assertEquals(1, completed.size)
        assertTrue(completed.single() is SessionsIndexDecodeResult.Delivered)
    }

    @Test
    fun wireDecoderRecoverySupersedesActiveAssemblyWithoutFault() {
        val decoder = SessionsIndexWireDecoder()
        val topic = "sessions-index/wk"
        val subscriptionId = "sub-1"
        val delta = deltasLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = subscriptionId,
            fromSeq = 1L,
            toSeq = 2L,
            deltas = listOf(
                upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-2", workspaceId = "wk")),
            ),
        )
        val onlineFragments = fragmentWireCandidates(
            topic = topic,
            subscriptionId = subscriptionId,
            deliveryKind = "online",
            logicalFrameId = "online-1",
            logicalFrameOrdinal = 1,
            frame = delta,
            fragmentCount = 2,
        )
        assertTrue(decoder.accept(onlineFragments[0]).isEmpty())
        val recoveryFragments = fragmentWireCandidates(
            topic = topic,
            subscriptionId = subscriptionId,
            deliveryKind = "recovery",
            logicalFrameId = "recovery-2",
            logicalFrameOrdinal = 2,
            frame = delta,
            fragmentCount = 2,
        )
        assertTrue(decoder.accept(recoveryFragments[0]).isEmpty())
        val completed = decoder.accept(recoveryFragments[1])
        assertEquals(1, completed.size)
        assertTrue(completed.single() is SessionsIndexDecodeResult.Delivered)
    }

    @Test
    fun wireDecoderExpiresStaleAssemblyAndFailsClosedUntilRecovery() {
        val topic = "sessions-index/wk"
        val subscriptionId = "sub-1"
        val delta = deltasLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = subscriptionId,
            fromSeq = 1L,
            toSeq = 2L,
            deltas = listOf(
                upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-2", workspaceId = "wk")),
            ),
        )
        val snapshot = snapshotLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = subscriptionId,
            logEpoch = "epoch-1",
            fromSeq = 0L,
            toSeq = 2L,
            sessions = listOf(sessionSummaryFrameJson(sessionId = "s-1", workspaceId = "wk")),
        )
        val fragments = fragmentWireCandidates(
            topic = topic,
            subscriptionId = subscriptionId,
            deliveryKind = "online",
            logicalFrameId = "expire-1",
            logicalFrameOrdinal = 1,
            frame = delta,
            fragmentCount = 2,
        )
        var clock = 0L
        val decoder = SessionsIndexWireDecoder { clock }
        assertTrue(decoder.accept(fragments[0]).isEmpty())
        clock = 31_000L
        assertEquals(
            listOf("proto.frameAssemblyTimedOut"),
            decodeFaultReasons(decoder.expire(clock)),
        )
        val onlineAfterExpiry = decoder.accept(
            completeWireCandidate(
                topic = topic,
                subscriptionId = subscriptionId,
                deliveryKind = "online",
                logicalFrameId = "online-2",
                logicalFrameOrdinal = 2,
                frame = snapshot,
            ),
        )
        assertTrue(onlineAfterExpiry.isEmpty())
        val recoveryAfterExpiry = decoder.accept(
            completeWireCandidate(
                topic = topic,
                subscriptionId = subscriptionId,
                deliveryKind = "recovery",
                logicalFrameId = "recovery-2",
                logicalFrameOrdinal = 2,
                frame = snapshot,
            ),
        )
        assertEquals(1, recoveryAfterExpiry.size)
        assertTrue(recoveryAfterExpiry.single() is SessionsIndexDecodeResult.Delivered)

        var inlineClock = 0L
        val inlineDecoder = SessionsIndexWireDecoder { inlineClock }
        assertTrue(inlineDecoder.accept(fragments[0]).isEmpty())
        inlineClock = 31_000L
        val inlineRecovery = inlineDecoder.accept(
            completeWireCandidate(
                topic = topic,
                subscriptionId = subscriptionId,
                deliveryKind = "recovery",
                logicalFrameId = "recovery-2",
                logicalFrameOrdinal = 2,
                frame = snapshot,
            ),
        )
        assertEquals(1, inlineRecovery.size)
        assertTrue(inlineRecovery.single() is SessionsIndexDecodeResult.Delivered)
    }

    @Test
    fun wireDecoderSettlesMalformedCompleteOrdinal() {
        val decoder = SessionsIndexWireDecoder()
        val topic = "sessions-index/wk"
        val subscriptionId = "sub-1"
        val malformedComplete = testRpcObject(
            "wireVersion" to 3,
            "kind" to "complete",
            "deliveryKind" to "online",
            "logicalFrameId" to "malformed-3",
            "logicalFrameOrdinal" to 3,
            "topic" to topic,
            "subscriptionId" to subscriptionId,
            "frame" to "not-an-object",
        )
        assertEquals(
            listOf("proto.frameAssemblyMetadataMismatch"),
            decodeFaultReasons(decoder.accept(malformedComplete)),
        )
        val snapshot = snapshotLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = subscriptionId,
            logEpoch = "epoch-1",
            fromSeq = 0L,
            toSeq = 4L,
            sessions = listOf(sessionSummaryFrameJson(sessionId = "s-1", workspaceId = "wk")),
        )
        val sameOrdinalRecovery = decoder.accept(
            completeWireCandidate(
                topic = topic,
                subscriptionId = subscriptionId,
                deliveryKind = "recovery",
                logicalFrameId = "malformed-3",
                logicalFrameOrdinal = 3,
                frame = snapshot,
            ),
        )
        assertTrue(sameOrdinalRecovery.isEmpty())
        val nextRecovery = decoder.accept(
            completeWireCandidate(
                topic = topic,
                subscriptionId = subscriptionId,
                deliveryKind = "recovery",
                logicalFrameId = "recovery-4",
                logicalFrameOrdinal = 4,
                frame = snapshot,
            ),
        )
        assertEquals(1, nextRecovery.size)
        assertTrue(nextRecovery.single() is SessionsIndexDecodeResult.Delivered)
    }

    @Test
    fun wireDecoderClassifiesFragmentConflictAndFragmentCountExceeded() {
        val topic = "sessions-index/wk"
        val subscriptionId = "sub-1"
        val delta = deltasLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = subscriptionId,
            fromSeq = 1L,
            toSeq = 2L,
            deltas = listOf(
                upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-2", workspaceId = "wk")),
            ),
        )
        val fragments = fragmentWireCandidates(
            topic = topic,
            subscriptionId = subscriptionId,
            deliveryKind = "online",
            logicalFrameId = "conflict-1",
            logicalFrameOrdinal = 1,
            frame = delta,
            fragmentCount = 2,
        )
        val decoder = SessionsIndexWireDecoder()
        assertTrue(decoder.accept(fragments[0]).isEmpty())
        val conflictingFields = fragments[0].fields.toMutableMap()
        conflictingFields["dataBase64"] = RpcValue.Str(
            Base64.getEncoder().encodeToString(byteArrayOf(7)),
        )
        assertEquals(
            listOf("proto.frameAssemblyFragmentConflict"),
            decodeFaultReasons(decoder.accept(RpcValue.Obj(conflictingFields))),
        )

        val countFields = fragments[0].fields.toMutableMap()
        countFields["fragmentCount"] = RpcValue.IntValue(1025)
        countFields["logicalBytes"] = RpcValue.IntValue(2000)
        val countDecoder = SessionsIndexWireDecoder()
        assertEquals(
            listOf("proto.frameFragmentCountExceeded"),
            decodeFaultReasons(countDecoder.accept(RpcValue.Obj(countFields))),
        )
    }

    @Test
    fun transportFaultCleanupRunsOffTransportLockWithoutDeadlockWithConcurrentSend() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val requestIds = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { requestIds.next() },
            requestTimeoutMs = 5_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val (bridge, _) = openBridgeForTest(client, relay, workspaceKey = "wk")
        val host = TestBridgeHost(relay, bridge)
        val responder = TestObserverResponder(host)
        host.onRequest = { responder.handle(it) }
        host.sendInitialize()
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            client.ensureConversationHandshake(bridge)
        }
        drive(host) { handshake.isCompleted }
        handshake.await()

        val faultReasons = CopyOnWriteArrayList<String>()
        val faultLatch = CountDownLatch(1)
        client.addBridgeFaultListener(object : RemoteBridgeFaultListener {
            override fun onBridgeFault(reason: String) {
                faultReasons.add(reason)
                faultLatch.countDown()
            }
        })

        var concurrentSender: Thread? = null
        val frameHandled = CountDownLatch(1)
        val subscription = client.listenSessionsIndexFrames(
            bridge,
            onFrame = {
                val worker = Thread(
                    {
                        runBlocking {
                            runCatching {
                                client.resyncSessionsIndex(bridge, "sub-lock", null, true)
                            }
                        }
                    },
                    "task7-concurrent-send",
                )
                worker.isDaemon = true
                concurrentSender = worker
                worker.start()
                val deadline = System.nanoTime() + 2_000_000_000L
                while (
                    worker.isAlive &&
                    worker.state != Thread.State.BLOCKED &&
                    System.nanoTime() < deadline
                ) {
                    Thread.sleep(5)
                }
                assertTrue(
                    "concurrent sender must be blocked on transport lock",
                    worker.isAlive && worker.state == Thread.State.BLOCKED,
                )
                // 当前线程仍持有 RpcFrameTransport lock；重入坏帧触发 enterDegraded/onTransportFault
                val badPayload = JSONObject()
                    .put("zcode_type", "rpc-frame")
                    .put("bridgeSessionId", bridge.bridgeSessionId)
                bridge.bridgeGeneration?.let { badPayload.put("bridgeGeneration", it) }
                bridge.recoveryId?.let { badPayload.put("recoveryId", it) }
                relay.deliverInbound(badPayload)
                frameHandled.countDown()
            },
        )
        host.pump()
        val listenId = host.listens.last { it.name == "onDynamicSessionsIndexFrame" }.id
        val snapshot = snapshotLogicalFrameJson(
            workspaceKey = "wk",
            subscriptionId = "sub-lock",
            logEpoch = "epoch-1",
            fromSeq = 0L,
            toSeq = 1L,
            sessions = listOf(sessionSummaryFrameJson(sessionId = "s-1", workspaceId = "wk")),
        )
        host.fireEvent(
            listenId,
            completeWireCandidate(
                topic = "sessions-index/wk",
                subscriptionId = "sub-lock",
                deliveryKind = "initial",
                logicalFrameId = "lock-1",
                logicalFrameOrdinal = 1,
                frame = snapshot,
            ),
        )
        host.pump()
        assertTrue(frameHandled.await(2, TimeUnit.SECONDS))
        assertTrue("transport fault was not reported", faultLatch.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("remote.rpcFrame.invalidPayload"), faultReasons.toList())
        val worker = concurrentSender!!
        worker.join(3_000)
        assertFalse("concurrent send thread must finish without deadlock", worker.isAlive)
        subscription.dispose()
        client.disconnect()
    }

    @Test
    fun asyncWorkspaceBridgeErrorMatchesActiveBridgeSessionIdAndDisposesBridge() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val requestIds = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { requestIds.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val faults = ArrayList<String>()
        client.addBridgeFaultListener(object : RemoteBridgeFaultListener {
            override fun onBridgeFault(reason: String) {
                faults.add(reason)
            }
        })
        val (bridge, _) = openBridgeForTest(client, relay, workspaceKey = "wk")

        relay.deliverInbound(
            workspaceBridgeErrorJson(
                requestId = "remote-session-closed:rs-foreign",
                reason = "workspace-closed",
                error = "other bridge closed",
                bridgeSessionId = "foreign-bridge",
            ),
        )
        assertTrue(faults.isEmpty())

        relay.deliverInbound(
            workspaceBridgeErrorJson(
                requestId = "remote-session-closed:rs-1",
                reason = "workspace-closed",
                error = "remote session closed",
                bridgeSessionId = bridge.bridgeSessionId,
                bridgeGeneration = bridge.bridgeGeneration,
                recoveryId = bridge.recoveryId,
            ),
        )
        assertEquals(listOf("workspace-closed"), faults)
        val error = expectSessionFailure { client.ensureConversationHandshake(bridge) }
        assertEquals("protocol-error", error.reason)
        client.disconnect()
    }

    @Test
    fun asyncWorkspaceBridgeErrorAlsoFailsPendingBridgeOpen() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val requestIds = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { requestIds.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val open = async(start = CoroutineStart.UNDISPATCHED) { client.openBridge("wk") }
        val request = relay.outbound().single()
        relay.deliverInbound(
            workspaceBridgeErrorJson(
                requestId = "remote-session-closed:rs-1",
                reason = "workspace-closed",
                error = "remote session closed",
                bridgeSessionId = request.getString("bridgeSessionId"),
            ),
        )
        val error = expectSessionFailure { open.await() }
        assertEquals("workspace-closed", error.reason)
        assertEquals("remote session closed", error.message)
        client.disconnect()
    }

    @Test
    fun appErrorWithoutRequestIdFailsPendingBootstrapAndActiveBridge() = runTerminalStateTest {
        val relay = TestRelayEndpoint()
        val requestIds = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { requestIds.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val pendingBootstrap = async(start = CoroutineStart.UNDISPATCHED) { client.bootstrap() }
        relay.deliverInbound(appErrorJson(null, "session-expired", "session ended"))
        val bootstrapError = expectSessionFailure { pendingBootstrap.await() }
        assertEquals("session-expired", bootstrapError.reason)
        assertEquals("session ended", bootstrapError.message)

        val faults = ArrayList<String>()
        client.addBridgeFaultListener(object : RemoteBridgeFaultListener {
            override fun onBridgeFault(reason: String) {
                faults.add(reason)
            }
        })
        val (bridge, _) = openBridgeForTest(client, relay, workspaceKey = "wk")
        relay.deliverInbound(appErrorJson(null, "desktop-disconnected", "window closed"))
        assertEquals(listOf("desktop-disconnected"), faults)
        val bridgeError = expectSessionFailure { client.ensureConversationHandshake(bridge) }
        assertEquals("protocol-error", bridgeError.reason)
        client.disconnect()
    }

    private class BridgeFixture(
        val relay: TestRelayEndpoint,
        val client: RemoteControlSessionClient,
        val bridge: BridgeContext,
        val host: TestBridgeHost,
    )

    private suspend fun newBridgeFixture(): BridgeFixture {
        val relay = TestRelayEndpoint()
        val requestIds = TestRequestIds()
        val client = RemoteControlSessionClient(
            endpoint = relay,
            terminalClientSessionId = "terminal-1",
            requestIdFactory = { requestIds.next() },
            requestTimeoutMs = 2_000L,
            deadlineTickIntervalMs = 60_000L,
        )
        val (bridge, _) = openBridgeForTest(client, relay, workspaceKey = "wk")
        return BridgeFixture(relay, client, bridge, TestBridgeHost(relay, bridge))
    }

    private suspend fun CoroutineScope.subscribedBridgeFixture(): BridgeFixture {
        val fixture = newBridgeFixture()
        fixture.host.onRequest = { request ->
            when (request.name) {
                "helloConversationV4" ->
                    fixture.host.respondSuccess(request, hostHelloValue())
                "initializeConversationV4" ->
                    fixture.host.respondSuccess(request, RpcValue.Undefined)
                "subscribeSessionsIndexV4" ->
                    fixture.host.respondSuccess(request, subscribeAckValue("sub-1"))
                "resyncSessionsIndexV4" -> Unit
                else -> error("unexpected host request: ${request.channel}.${request.name}")
            }
        }
        fixture.host.sendInitialize()
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.client.ensureConversationHandshake(fixture.bridge)
        }
        drive(fixture.host) { handshake.isCompleted }
        handshake.await()
        val subscribe = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.client.subscribeSessionsIndex(fixture.bridge)
        }
        drive(fixture.host) { subscribe.isCompleted }
        subscribe.await()
        return fixture
    }

    @Test
    fun inFlightHandshakeMapsTransportFaultDisposeToRecoverableReason() = runTerminalStateTest {
        val fixture = newBridgeFixture()
        fixture.host.onRequest = { request ->
            when (request.name) {
                "helloConversationV4" -> Unit
                else -> error("unexpected host request: ${request.name}")
            }
        }
        fixture.host.sendInitialize()
        fixture.host.pump()
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.client.ensureConversationHandshake(fixture.bridge)
        }
        fixture.host.pump()
        assertEquals("helloConversationV4", fixture.host.requests.single().name)

        val badPayload = JSONObject()
            .put("zcode_type", "rpc-frame")
            .put("bridgeSessionId", fixture.bridge.bridgeSessionId)
        fixture.bridge.bridgeGeneration?.let { badPayload.put("bridgeGeneration", it) }
        fixture.bridge.recoveryId?.let { badPayload.put("recoveryId", it) }
        fixture.relay.deliverInbound(badPayload)
        drive(fixture.host) { handshake.isCompleted }
        val error = expectSessionFailure { handshake.await() }
        assertEquals("desktop-disconnected", error.reason)
        assertFalse(isFatalTerminalSessionFailure(error))
        fixture.client.disconnect()
    }

    @Test
    fun inFlightSubscribeMapsBridgeDegradedToRecoverableReason() = runTerminalStateTest {
        val fixture = newBridgeFixture()
        fixture.host.onRequest = { request ->
            when (request.name) {
                "helloConversationV4" ->
                    fixture.host.respondSuccess(request, hostHelloValue())
                "initializeConversationV4" ->
                    fixture.host.respondSuccess(request, RpcValue.Undefined)
                "subscribeSessionsIndexV4" -> Unit
                else -> error("unexpected host request: ${request.name}")
            }
        }
        fixture.host.sendInitialize()
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.client.ensureConversationHandshake(fixture.bridge)
        }
        drive(fixture.host) { handshake.isCompleted }
        handshake.await()
        val subscribe = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.client.subscribeSessionsIndex(fixture.bridge)
        }
        fixture.host.pump()
        assertTrue(fixture.host.requests.any { it.name == "subscribeSessionsIndexV4" })
        assertFalse(subscribe.isCompleted)

        fixture.relay.deliverInbound(
            bridgeDegradedJson(fixture.bridge.bridgeSessionId, reason = "terminal-owner-ended"),
        )
        drive(fixture.host) { subscribe.isCompleted }
        val error = expectSessionFailure { subscribe.await() }
        assertEquals("desktop-disconnected", error.reason)
        assertFalse(isFatalTerminalSessionFailure(error))
        fixture.client.disconnect()
    }

    @Test
    fun inFlightResyncMapsAsyncBridgeErrorDesktopDisconnectedToRecoverableReason() =
        runTerminalStateTest {
            val fixture = subscribedBridgeFixture()
            val resync = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.client.resyncSessionsIndex(fixture.bridge, "sub-1", null, true)
            }
            fixture.host.pump()
            assertTrue(fixture.host.requests.any { it.name == "resyncSessionsIndexV4" })
            assertFalse(resync.isCompleted)
            fixture.relay.deliverInbound(
                workspaceBridgeErrorJson(
                    requestId = "remote-session-closed:rs-1",
                    reason = "desktop-disconnected",
                    error = "window closed",
                    bridgeSessionId = fixture.bridge.bridgeSessionId,
                    bridgeGeneration = fixture.bridge.bridgeGeneration,
                    recoveryId = fixture.bridge.recoveryId,
                ),
            )
            drive(fixture.host) { resync.isCompleted }
            val error = expectSessionFailure { resync.await() }
            assertEquals("desktop-disconnected", error.reason)
            assertFalse(isFatalTerminalSessionFailure(error))
            fixture.client.disconnect()
        }

    @Test
    fun inFlightResyncMapsAppErrorDesktopDisconnectedToRecoverableReason() =
        runTerminalStateTest {
            val fixture = subscribedBridgeFixture()
            val resync = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.client.resyncSessionsIndex(fixture.bridge, "sub-1", null, true)
            }
            fixture.host.pump()
            assertFalse(resync.isCompleted)
            fixture.relay.deliverInbound(
                appErrorJson(null, "desktop-disconnected", "window closed"),
            )
            drive(fixture.host) { resync.isCompleted }
            val error = expectSessionFailure { resync.await() }
            assertEquals("desktop-disconnected", error.reason)
            assertFalse(isFatalTerminalSessionFailure(error))
            fixture.client.disconnect()
        }

    @Test
    fun inFlightSubscribeMapsFatalWorkspaceClosedBridgeErrorWithoutDowngrade() =
        runTerminalStateTest {
            val fixture = newBridgeFixture()
            fixture.host.onRequest = { request ->
                when (request.name) {
                    "helloConversationV4" ->
                        fixture.host.respondSuccess(request, hostHelloValue())
                    "initializeConversationV4" ->
                        fixture.host.respondSuccess(request, RpcValue.Undefined)
                    "subscribeSessionsIndexV4" -> Unit
                    else -> error("unexpected host request: ${request.name}")
                }
            }
            fixture.host.sendInitialize()
            val handshake = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.client.ensureConversationHandshake(fixture.bridge)
            }
            drive(fixture.host) { handshake.isCompleted }
            handshake.await()
            val subscribe = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.client.subscribeSessionsIndex(fixture.bridge)
            }
            fixture.host.pump()
            assertTrue(fixture.host.requests.any { it.name == "subscribeSessionsIndexV4" })
            assertFalse(subscribe.isCompleted)
            fixture.relay.deliverInbound(
                workspaceBridgeErrorJson(
                    requestId = "remote-session-closed:rs-1",
                    reason = "workspace-closed",
                    error = "workspace closed",
                    bridgeSessionId = fixture.bridge.bridgeSessionId,
                    bridgeGeneration = fixture.bridge.bridgeGeneration,
                    recoveryId = fixture.bridge.recoveryId,
                ),
            )
            drive(fixture.host) { subscribe.isCompleted }
            val error = expectSessionFailure { subscribe.await() }
            assertEquals("workspace-closed", error.reason)
            assertTrue(isFatalTerminalSessionFailure(error))
            fixture.client.disconnect()
        }

    @Test
    fun inFlightResyncMapsFatalSessionExpiredAppErrorWithoutDowngrade() =
        runTerminalStateTest {
            val fixture = subscribedBridgeFixture()
            val resync = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.client.resyncSessionsIndex(fixture.bridge, "sub-1", null, true)
            }
            fixture.host.pump()
            assertFalse(resync.isCompleted)
            fixture.relay.deliverInbound(
                appErrorJson(null, "session-expired", "session ended"),
            )
            drive(fixture.host) { resync.isCompleted }
            val error = expectSessionFailure { resync.await() }
            assertEquals("session-expired", error.reason)
            assertTrue(isFatalTerminalSessionFailure(error))
            fixture.client.disconnect()
        }

    @Test
    fun remoteRpcPromiseErrorWithoutDisposeReasonRemainsFatal() = runTerminalStateTest {
        val fixture = newBridgeFixture()
        fixture.host.onRequest = { request ->
            when (request.name) {
                "helloConversationV4" -> fixture.host.respondError(request, "boom")
                else -> error("unexpected host request: ${request.name}")
            }
        }
        fixture.host.sendInitialize()
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.client.ensureConversationHandshake(fixture.bridge)
        }
        drive(fixture.host) { handshake.isCompleted }
        val error = expectSessionFailure { handshake.await() }
        assertEquals("unexpected-error", error.reason)
        assertTrue(isFatalTerminalSessionFailure(error))
        fixture.client.disconnect()
    }

    private fun decodeFaultReasons(results: List<SessionsIndexDecodeResult>): List<String> =
        results.mapNotNull { (it as? SessionsIndexDecodeResult.Fault)?.reasonCode }
}
