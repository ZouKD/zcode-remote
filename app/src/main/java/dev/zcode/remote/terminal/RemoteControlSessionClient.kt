package dev.zcode.remote.terminal

import java.math.BigDecimal
import java.math.BigInteger
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class BridgeContext(
    val workspaceKey: String,
    val bridgeSessionId: String,
    val bridgeGeneration: Int?,
    val recoveryId: String?,
    val terminalClientSessionId: String,
)

class RemoteControlSessionException(
    val reason: String,
    message: String,
    val requestId: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

internal interface RemoteRelayEndpoint {
    fun addListener(listener: RelayTerminalListener)

    fun removeListener(listener: RelayTerminalListener)

    fun sendAppPayload(payload: JSONObject): Boolean

    fun isPaired(): Boolean
}

internal interface RemoteBridgeFaultListener {
    fun onBridgeFault(reason: String)
}

internal data class BridgeOpenResult(
    val context: BridgeContext,
    val ready: BridgeReady,
)

internal data class SessionsIndexSubscriptionAck(
    val subscriptionId: String,
    val mode: String,
    val logEpoch: String,
)

private enum class PendingKind {
    BOOTSTRAP,
    WORKSPACE_LIST,
    BRIDGE_OPEN,
}

private class PendingEntry(
    val requestId: String,
    val kind: PendingKind,
    val deferred: CompletableDeferred<Any>,
    val bridgeSessionId: String? = null,
    val workspaceKey: String? = null,
)

private class RpcTransportProtocol : RpcMessageProtocol {
    var transport: RpcFrameTransport? = null
    private var listener: ((ByteArray) -> Unit)? = null

    override fun send(bytes: ByteArray) {
        val activeTransport = transport
            ?: throw IllegalStateException("RPC transport is not active")
        when (activeTransport.sendLogicalMessage(bytes)) {
            RpcSendResult.Sent, RpcSendResult.Unavailable -> Unit
            RpcSendResult.Oversize -> throw IllegalStateException("RPC message is oversize")
        }
    }

    override fun setOnMessage(listener: (ByteArray) -> Unit) {
        this.listener = listener
    }

    fun deliver(bytes: ByteArray) {
        listener?.invoke(bytes)
    }
}

private class ActiveBridge(
    val context: BridgeContext,
    val ready: BridgeReady,
    val transport: RpcFrameTransport,
    val channel: RpcChannelClient,
) {
    private val wireDecoders = CopyOnWriteArrayList<SessionsIndexWireDecoder>()

    val handshakeMutex = Mutex()

    @Volatile
    var handshakeHello: V4Hello? = null

    @Volatile
    var deadlineJob: Job? = null

    fun registerWireDecoder(decoder: SessionsIndexWireDecoder) {
        wireDecoders.addIfAbsent(decoder)
    }

    fun unregisterWireDecoder(decoder: SessionsIndexWireDecoder) {
        wireDecoders.remove(decoder)
        runCatching { decoder.clear() }
    }

    fun recoverWireDecoders(topic: String, subscriptionId: String) {
        for (decoder in wireDecoders) {
            runCatching { decoder.recover(topic, subscriptionId) }
        }
    }

    fun dispose(reason: String, disposeReason: String? = null) {
        deadlineJob?.cancel()
        deadlineJob = null
        for (decoder in wireDecoders) {
            runCatching { decoder.clear() }
        }
        wireDecoders.clear()
        channel.dispose(reason, disposeReason)
        transport.dispose()
    }
}

private class RelayTerminalClientEndpoint(
    private val relay: RelayTerminalClient,
) : RemoteRelayEndpoint {
    override fun addListener(listener: RelayTerminalListener) {
        relay.addListener(listener)
    }

    override fun removeListener(listener: RelayTerminalListener) {
        relay.removeListener(listener)
    }

    override fun sendAppPayload(payload: JSONObject): Boolean = relay.sendAppPayload(payload)

    override fun isPaired(): Boolean = relay.currentState() == RelayState.Paired
}

class RemoteControlSessionClient internal constructor(
    private val endpoint: RemoteRelayEndpoint,
    private val terminalClientSessionId: String,
    private val requestIdFactory: () -> String,
    private val requestTimeoutMs: Long,
    private val deadlineTickIntervalMs: Long,
) {
    constructor(
        relay: RelayTerminalClient,
        terminalClientSessionId: String,
        requestIdFactory: () -> String = { "android-" + UUID.randomUUID() },
    ) : this(
        endpoint = RelayTerminalClientEndpoint(relay),
        terminalClientSessionId = terminalClientSessionId,
        requestIdFactory = requestIdFactory,
        requestTimeoutMs = DEFAULT_REQUEST_TIMEOUT_MS,
        deadlineTickIntervalMs = DEFAULT_DEADLINE_TICK_INTERVAL_MS,
    )

    private val lock = Any()
    private var disconnected = false
    private var activeBridge: ActiveBridge? = null
    private var nextBridgeGeneration = 0
    private val pendingRequests = HashMap<String, PendingEntry>()
    private val faultListeners = CopyOnWriteArrayList<RemoteBridgeFaultListener>()
    private val operationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // 传输层故障回调可能正持有 RpcFrameTransport 的锁；channel.dispose 需要等待 sendLock，
    // 必须异步执行以免与并发发送形成 transport.lock <-> sendLock 死锁。
    private val faultCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val relayListener = object : RelayTerminalListener {
        override fun onStateChanged(state: RelayState) {
            if (state != RelayState.Paired) return
            val active = synchronized(lock) { activeBridge } ?: return
            runCatching { active.transport.replayUnacknowledged() }
        }

        override fun onAppPayload(payload: JSONObject) {
            handleInbound(payload)
        }

        override fun onDiagnostic(event: String, fields: Map<String, Any?>) = Unit
    }

    init {
        endpoint.addListener(relayListener)
    }

    suspend fun bootstrap(): BootstrapResult {
        ensureNotDisconnected()
        val requestId = requestIdFactory()
        val payload = AppPayloadCodec.encodeBootstrapRequest(requestId, terminalClientSessionId)
        val entry = PendingEntry(
            requestId = requestId,
            kind = PendingKind.BOOTSTRAP,
            deferred = CompletableDeferred(),
        )
        return sendAndAwait(entry, payload)
    }

    suspend fun listWorkspaces(): WorkspaceListResult {
        ensureNotDisconnected()
        val requestId = requestIdFactory()
        val payload = AppPayloadCodec.encodeWorkspaceListRequest(requestId)
        val entry = PendingEntry(
            requestId = requestId,
            kind = PendingKind.WORKSPACE_LIST,
            deferred = CompletableDeferred(),
        )
        return sendAndAwait(entry, payload)
    }

    suspend fun openBridge(workspaceKey: String, taskId: String? = null): BridgeContext =
        openBridgeDetailed(workspaceKey, taskId).context

    suspend fun openBridge(
        workspaceKey: String,
        taskId: String?,
        recoveryId: String?,
    ): BridgeContext = openBridgeDetailed(workspaceKey, taskId, recoveryId).context

    internal suspend fun openBridgeDetailed(
        workspaceKey: String,
        taskId: String? = null,
        recoveryId: String? = null,
    ): BridgeOpenResult {
        ensureNotDisconnected()
        disposeActiveBridge("Workspace bridge replaced.", REASON_DESKTOP_DISCONNECTED)
        val requestId = requestIdFactory()
        val bridgeSessionId = requestIdFactory()
        val bridgeGeneration = synchronized(lock) {
            if (disconnected) throw disconnectedException()
            nextBridgeGeneration += 1
            nextBridgeGeneration
        }
        val command = BridgeOpenCommand(
            requestId = requestId,
            terminalClientSessionId = terminalClientSessionId,
            bridgeSessionId = bridgeSessionId,
            workspaceKey = workspaceKey,
            bridgeGeneration = bridgeGeneration,
            recoveryId = recoveryId,
            taskId = taskId,
        )
        val payload = AppPayloadCodec.encodeBridgeOpen(command)
        val entry = PendingEntry(
            requestId = requestId,
            kind = PendingKind.BRIDGE_OPEN,
            deferred = CompletableDeferred(),
            bridgeSessionId = bridgeSessionId,
            workspaceKey = workspaceKey,
        )
        return sendAndAwait(entry, payload)
    }

    fun disconnect() {
        val pendingToReject: List<PendingEntry>
        val active: ActiveBridge?
        synchronized(lock) {
            if (disconnected) return
            disconnected = true
            endpoint.removeListener(relayListener)
            pendingToReject = pendingRequests.values.toList()
            pendingRequests.clear()
            active = activeBridge
            activeBridge = null
        }
        val failure = RemoteControlSessionException(
            reason = REASON_DESKTOP_DISCONNECTED,
            message = "Remote control session client disconnected.",
        )
        for (entry in pendingToReject) {
            entry.deferred.completeExceptionally(failure)
        }
        active?.dispose("Remote control session client disconnected.", REASON_DESKTOP_DISCONNECTED)
        operationScope.cancel()
    }

    internal suspend fun ensureConversationHandshake(bridge: BridgeContext): V4Hello {
        val active = activeBridgeOrThrow(bridge)
        return active.handshakeMutex.withLock {
            active.handshakeHello?.let { return@withLock it }
            ensureChannelInitialized(active)
            val helloRaw = rpcCall(active) {
                active.channel.call(CHANNEL_ZCODE_AGENT, "helloConversationV4")
            }
            val hello = try {
                V4Handshake.parseHello(helloRaw)
            } catch (error: Throwable) {
                throw RemoteControlSessionException(
                    reason = REASON_PROTOCOL_ERROR,
                    message = error.message ?: "Invalid V4 hello payload.",
                    cause = error,
                )
            }
            val clientHello = jsonObjectToRpcValue(
                V4Handshake.buildClientHello(hello, terminalClientSessionId, "unknown"),
            )
            rpcCall(active) {
                active.channel.call(
                    CHANNEL_ZCODE_AGENT,
                    "initializeConversationV4",
                    listOf(clientHello),
                )
            }
            active.handshakeHello = hello
            hello
        }
    }

    internal fun listenSessionsIndexFrames(
        bridge: BridgeContext,
        onFrame: (SessionsIndexFrame) -> Unit,
        onFault: (String) -> Unit = {},
    ): RpcSubscription {
        val active = activeBridgeOrThrow(bridge)
        val arg = workspaceTargetRpcValue(active)
        val decoder = SessionsIndexWireDecoder()
        active.registerWireDecoder(decoder)
        val subscription = active.channel.listen(
            CHANNEL_ZCODE_AGENT,
            "onDynamicSessionsIndexFrame",
            arg,
        ) { value ->
            for (result in decoder.accept(value)) {
                when (result) {
                    is SessionsIndexDecodeResult.Delivered -> {
                        try {
                            onFrame(result.frame)
                        } catch (_: Exception) {
                        }
                    }
                    is SessionsIndexDecodeResult.Fault -> {
                        try {
                            onFault(result.reasonCode)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
        return object : RpcSubscription {
            private var disposed = false

            override fun dispose() {
                if (disposed) return
                disposed = true
                subscription.dispose()
                active.unregisterWireDecoder(decoder)
            }
        }
    }

    internal suspend fun subscribeSessionsIndex(
        bridge: BridgeContext,
        base: SessionsIndexWatermark? = null,
        visibility: String? = null,
    ): SessionsIndexSubscriptionAck {
        val active = activeBridgeOrThrow(bridge)
        ensureConversationHandshake(bridge)
        val params = LinkedHashMap<String, RpcValue>()
        params["workspacePath"] = RpcValue.Str(active.ready.workspacePath)
        active.ready.workspaceIdentity?.let { params["workspaceIdentity"] = RpcValue.Str(it) }
        params["runtimePolicy"] = RpcValue.Str("existing-only")
        if (base != null) params["base"] = watermarkRpcValue(base)
        if (visibility != null) params["visibility"] = RpcValue.Str(visibility)
        val result = rpcCall(active) {
            active.channel.call(
                CHANNEL_ZCODE_AGENT,
                "subscribeSessionsIndexV4",
                listOf(RpcValue.Obj(params)),
            )
        }
        return parseSubscribeAck(result)
    }

    internal suspend fun resyncSessionsIndex(
        bridge: BridgeContext,
        subscriptionId: String,
        base: SessionsIndexWatermark?,
        forceSnapshot: Boolean,
    ): SessionsIndexSubscriptionAck {
        val active = activeBridgeOrThrow(bridge)
        ensureConversationHandshake(bridge)
        active.recoverWireDecoders("sessions-index/${bridge.workspaceKey}", subscriptionId)
        val params = LinkedHashMap<String, RpcValue>()
        params["workspacePath"] = RpcValue.Str(active.ready.workspacePath)
        active.ready.workspaceIdentity?.let { params["workspaceIdentity"] = RpcValue.Str(it) }
        params["subscriptionId"] = RpcValue.Str(subscriptionId)
        params["base"] = base?.let { watermarkRpcValue(it) } ?: RpcValue.Null
        params["forceSnapshot"] = RpcValue.Bool(forceSnapshot)
        params["runtimePolicy"] = RpcValue.Str("existing-only")
        val result = rpcCall(active) {
            active.channel.call(
                CHANNEL_ZCODE_AGENT,
                "resyncSessionsIndexV4",
                listOf(RpcValue.Obj(params)),
            )
        }
        return parseSubscribeAck(result)
    }

    internal suspend fun unsubscribeSessionsIndex(
        bridge: BridgeContext,
        subscriptionId: String,
    ) {
        val active = activeBridgeOrThrow(bridge)
        ensureConversationHandshake(bridge)
        val params = LinkedHashMap<String, RpcValue>()
        params["workspacePath"] = RpcValue.Str(active.ready.workspacePath)
        active.ready.workspaceIdentity?.let { params["workspaceIdentity"] = RpcValue.Str(it) }
        params["subscriptionId"] = RpcValue.Str(subscriptionId)
        params["runtimePolicy"] = RpcValue.Str("existing-only")
        rpcCall(active) {
            active.channel.call(
                CHANNEL_ZCODE_AGENT,
                "unsubscribeSessionsIndexV4",
                listOf(RpcValue.Obj(params)),
            )
        }
    }

    internal fun launchUnsubscribeSessionsIndex(bridge: BridgeContext, subscriptionId: String) {
        if (runCatching { activeBridgeOrThrow(bridge) }.isFailure) return
        operationScope.launch {
            try {
                unsubscribeSessionsIndex(bridge, subscriptionId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
            }
        }
    }

    internal fun addBridgeFaultListener(listener: RemoteBridgeFaultListener) {
        faultListeners.addIfAbsent(listener)
    }

    internal fun removeBridgeFaultListener(listener: RemoteBridgeFaultListener) {
        faultListeners.remove(listener)
    }

    private suspend fun <T> sendAndAwait(entry: PendingEntry, payload: JSONObject): T {
        synchronized(lock) {
            if (disconnected) throw disconnectedException()
            pendingRequests[entry.requestId] = entry
        }
        val sent = try {
            endpoint.sendAppPayload(payload)
        } catch (error: Throwable) {
            removePending(entry)
            throw RemoteControlSessionException(
                reason = REASON_RELAY_UNAVAILABLE,
                message = "Failed to send app payload.",
                requestId = entry.requestId,
                cause = error,
            )
        }
        if (!sent) {
            if (removePending(entry)) {
                throw RemoteControlSessionException(
                    reason = REASON_RELAY_UNAVAILABLE,
                    message = "Relay terminal is not ready to send payload.",
                    requestId = entry.requestId,
                )
            }
        }
        try {
            val response = withTimeoutOrNull(requestTimeoutMs) {
                entry.deferred.await()
            } ?: throw RemoteControlSessionException(
                reason = REASON_DESKTOP_BOOTSTRAP_TIMEOUT,
                message = "Desktop did not respond in time.",
                requestId = entry.requestId,
            )
            @Suppress("UNCHECKED_CAST")
            return response as T
        } finally {
            removePending(entry)
        }
    }

    private fun removePending(entry: PendingEntry): Boolean = synchronized(lock) {
        if (pendingRequests[entry.requestId] === entry) {
            pendingRequests.remove(entry.requestId)
            true
        } else {
            false
        }
    }

    private fun handleInbound(raw: JSONObject) {
        val parsed = AppPayloadCodec.parseInbound(raw)
        if (parsed == null) {
            handleUnparsedPayload(raw)
            return
        }
        when (parsed) {
            is InboundAppPayload.Bootstrap -> {
                val requestId = raw.opt("requestId") as? String ?: return
                val entry = takePending(requestId, PendingKind.BOOTSTRAP) ?: return
                entry.deferred.complete(parsed.result)
            }
            is InboundAppPayload.WorkspaceList -> {
                val requestId = raw.opt("requestId") as? String ?: return
                val entry = takePending(requestId, PendingKind.WORKSPACE_LIST) ?: return
                entry.deferred.complete(parsed.result)
            }
            is InboundAppPayload.BridgeReady -> handleBridgeReady(raw, parsed.ready)
            is InboundAppPayload.BridgeError -> {
                val requestId = parsed.requestId ?: return
                val entry = takePending(requestId)
                if (entry != null) {
                    entry.deferred.completeExceptionally(
                        RemoteControlSessionException(
                            reason = parsed.reason,
                            message = parsed.error,
                            requestId = requestId,
                        ),
                    )
                    return
                }
                // 异步 workspace-bridge-error（如远端工作区 session 关闭）使用合成 requestId，
                // 必须按 bridgeSessionId 匹配当前活跃 bridge，否则会静默保留已释放的旧 bridge
                handleAsyncBridgeError(parsed)
            }
            is InboundAppPayload.BridgeDegraded -> handleBridgeDegraded(parsed)
            is InboundAppPayload.RpcFrame -> {
                val active = synchronized(lock) { activeBridge } ?: return
                active.transport.accept(parsed.payload)
            }
            is InboundAppPayload.Raw -> handleRawPayload(parsed.payload)
        }
    }

    private fun handleRawPayload(raw: JSONObject) {
        when (raw.opt("zcode_type") as? String) {
            "app-error" -> {
                val reason = raw.opt("reason") as? String
                val errorText = raw.opt("error") as? String
                val requestId = raw.opt("requestId") as? String
                if (requestId == null) {
                    // 无 requestId 的 app-error 表示桌面会话级失败（窗口关闭/运行时错误），不能静默忽略
                    handleSessionError(reason, errorText)
                    return
                }
                val entry = takePending(requestId) ?: return
                val failure = if (
                    reason != null &&
                    reason in KNOWN_FAILURE_REASONS &&
                    errorText != null
                ) {
                    RemoteControlSessionException(reason, errorText, requestId)
                } else {
                    RemoteControlSessionException(
                        REASON_PROTOCOL_ERROR,
                        "Invalid app-error payload.",
                        requestId,
                    )
                }
                entry.deferred.completeExceptionally(failure)
            }
            else -> Unit
        }
    }

    private fun handleAsyncBridgeError(error: InboundAppPayload.BridgeError) {
        val bridgeSessionId = error.bridgeSessionId ?: return
        var pendingBridge: PendingEntry? = null
        var active: ActiveBridge? = null
        synchronized(lock) {
            val entry = pendingRequests.values.firstOrNull {
                it.kind == PendingKind.BRIDGE_OPEN && it.bridgeSessionId == bridgeSessionId
            }
            if (entry != null) {
                pendingRequests.remove(entry.requestId)
                pendingBridge = entry
            }
            val current = activeBridge
            if (current != null && bridgeSessionId == current.context.bridgeSessionId) {
                activeBridge = null
                active = current
            }
        }
        pendingBridge?.deferred?.completeExceptionally(
            RemoteControlSessionException(
                reason = error.reason,
                message = error.error,
                requestId = pendingBridge?.requestId ?: error.requestId,
            ),
        )
        val current = active ?: return
        current.dispose(
            "Workspace bridge error: ${error.reason}",
            dispositionReasonForFault(error.reason),
        )
        notifyBridgeFault(error.reason)
    }

    private fun handleSessionError(reason: String?, errorText: String?) {
        val failureReason = reason?.takeIf { it in KNOWN_FAILURE_REASONS } ?: REASON_PROTOCOL_ERROR
        val failure = RemoteControlSessionException(
            reason = failureReason,
            message = errorText ?: "Desktop reported a remote control session error.",
        )
        val pending = synchronized(lock) {
            val entries = pendingRequests.values.toList()
            pendingRequests.clear()
            entries
        }
        for (entry in pending) {
            entry.deferred.completeExceptionally(failure)
        }
        val active = synchronized(lock) {
            activeBridge?.also { activeBridge = null }
        }
        active?.dispose(
            "Session app error: $failureReason",
            dispositionReasonForFault(failureReason),
        )
        notifyBridgeFault(failureReason)
    }

    private fun handleUnparsedPayload(raw: JSONObject) {
        val type = raw.opt("zcode_type") as? String ?: return
        if (type != "bootstrap-response" && type != "workspace-list-response") return
        val requestId = raw.opt("requestId") as? String ?: return
        val entry = takePending(requestId) ?: return
        val reason = raw.opt("reason") as? String
        val errorText = raw.opt("error") as? String
        val failure = if (reason != null && reason in KNOWN_FAILURE_REASONS) {
            RemoteControlSessionException(
                reason,
                errorText ?: "Invalid response payload.",
                requestId,
            )
        } else {
            RemoteControlSessionException(
                REASON_PROTOCOL_ERROR,
                "Invalid response payload.",
                requestId,
            )
        }
        entry.deferred.completeExceptionally(failure)
    }

    private fun handleBridgeReady(raw: JSONObject, ready: BridgeReady) {
        val entry = takePending(ready.requestId, PendingKind.BRIDGE_OPEN) ?: return
        try {
            validateBridgeReadyRaw(raw, ready, entry)
            val context = BridgeContext(
                workspaceKey = ready.workspaceKey,
                bridgeSessionId = ready.bridgeSessionId,
                bridgeGeneration = ready.bridgeGeneration,
                recoveryId = ready.recoveryId,
                terminalClientSessionId = terminalClientSessionId,
            )
            activateBridge(context, ready)
            entry.deferred.complete(BridgeOpenResult(context, ready))
        } catch (error: Throwable) {
            val failure = if (error is RemoteControlSessionException) {
                error
            } else {
                RemoteControlSessionException(
                    REASON_PROTOCOL_ERROR,
                    error.message ?: "Invalid workspace bridge ready payload.",
                    ready.requestId,
                    error,
                )
            }
            entry.deferred.completeExceptionally(failure)
        }
    }

    private fun validateBridgeReadyRaw(
        raw: JSONObject,
        ready: BridgeReady,
        entry: PendingEntry,
    ) {
        val topLevelSessionId = (raw.opt("bridgeSessionId") as? String)?.trim()
            ?: throw protocolError("Missing bridgeSessionId in workspace bridge ready.")
        if (topLevelSessionId != ready.bridgeSessionId) {
            throw protocolError("Top-level and nested bridgeSessionId mismatch.")
        }
        if (entry.bridgeSessionId != null && topLevelSessionId != entry.bridgeSessionId) {
            throw protocolError("Workspace bridge ready session does not match request.")
        }
        if (entry.workspaceKey != null && ready.workspaceKey != entry.workspaceKey) {
            throw protocolError("Workspace bridge ready workspaceKey does not match request.")
        }
        val nestedBridge = raw.opt("bridge") as? JSONObject
            ?: throw protocolError("Missing nested bridge in workspace bridge ready.")
        val nestedSessionId = (nestedBridge.opt("bridgeSessionId") as? String)?.trim()
            ?: throw protocolError("Missing nested bridgeSessionId.")
        if (nestedSessionId != ready.bridgeSessionId) {
            throw protocolError("Nested bridgeSessionId mismatch.")
        }
        if (nestedBridge.has("bridgeGeneration")) {
            val nestedGeneration = jsonIntegralLong(nestedBridge.opt("bridgeGeneration"))
                ?: throw protocolError("Invalid nested bridgeGeneration.")
            val topLevelGeneration = ready.bridgeGeneration
            if (topLevelGeneration == null || topLevelGeneration.toLong() != nestedGeneration) {
                throw protocolError("Top-level and nested bridgeGeneration mismatch.")
            }
        }
        if (nestedBridge.has("recoveryId")) {
            val nestedRecoveryId = nestedBridge.opt("recoveryId") as? String
                ?: throw protocolError("Invalid nested recoveryId.")
            if (nestedRecoveryId != ready.recoveryId) {
                throw protocolError("Top-level and nested recoveryId mismatch.")
            }
        }
    }

    private fun activateBridge(context: BridgeContext, ready: BridgeReady) {
        val active = createActiveBridge(context, ready)
        var previous: ActiveBridge? = null
        var installed = false
        synchronized(lock) {
            if (!disconnected) {
                previous = activeBridge
                activeBridge = active
                installed = true
            }
        }
        if (!installed) {
            active.dispose("Remote control session client disconnected.", REASON_DESKTOP_DISCONNECTED)
            throw disconnectedException()
        }
        previous?.dispose("Workspace bridge replaced.", REASON_DESKTOP_DISCONNECTED)
    }

    private fun createActiveBridge(context: BridgeContext, ready: BridgeReady): ActiveBridge {
        val protocol = RpcTransportProtocol()
        var activeRef: ActiveBridge? = null
        val transport = RpcFrameTransport(
            identity = RpcBridgeIdentity(
                context.bridgeSessionId,
                context.bridgeGeneration,
                context.recoveryId,
            ),
            sendPayload = { payload -> endpoint.sendAppPayload(payload) },
            onLogicalMessage = { bytes -> protocol.deliver(bytes) },
            onTransportFault = { reason ->
                activeRef?.let { handleTransportFault(it, reason) }
            },
        )
        protocol.transport = transport
        val channel = RpcChannelClient(protocol)
        val active = ActiveBridge(context, ready, transport, channel)
        activeRef = active
        active.deadlineJob = operationScope.launch {
            while (isActive) {
                delay(deadlineTickIntervalMs)
                transport.checkDeadlines()
            }
        }
        return active
    }

    private fun handleTransportFault(active: ActiveBridge, reason: String) {
        var removed = false
        synchronized(lock) {
            if (activeBridge === active) {
                activeBridge = null
                removed = true
            }
        }
        if (!removed) return
        faultCleanupScope.launch {
            active.dispose(
                "Bridge transport degraded: $reason",
                dispositionReasonForFault(reason),
            )
            notifyBridgeFault(reason)
        }
    }

    private fun handleBridgeDegraded(degraded: InboundAppPayload.BridgeDegraded) {
        var active: ActiveBridge? = null
        synchronized(lock) {
            val current = activeBridge
            if (
                current != null &&
                (degraded.bridgeSessionId == null ||
                    degraded.bridgeSessionId == current.context.bridgeSessionId)
            ) {
                activeBridge = null
                active = current
            }
        }
        val current = active ?: return
        current.dispose(
            "Bridge degraded: ${degraded.reason}",
            dispositionReasonForFault(degraded.reason),
        )
        notifyBridgeFault(degraded.reason)
    }

    private fun notifyBridgeFault(reason: String) {
        for (listener in faultListeners) {
            try {
                listener.onBridgeFault(reason)
            } catch (_: Exception) {
            }
        }
    }

    private fun disposeActiveBridge(reason: String, disposeReason: String) {
        var active: ActiveBridge? = null
        synchronized(lock) {
            active = activeBridge
            activeBridge = null
        }
        active?.dispose(reason, disposeReason)
    }

    private fun activeBridgeOrThrow(bridge: BridgeContext): ActiveBridge {
        val active = synchronized(lock) {
            if (disconnected) throw disconnectedException()
            activeBridge
        }
        if (active == null || active.context != bridge) {
            throw protocolError("Workspace bridge is not active.")
        }
        return active
    }

    private suspend fun ensureChannelInitialized(active: ActiveBridge) {
        try {
            active.channel.awaitInitialized(requestTimeoutMs)
        } catch (error: CancellationException) {
            throw error
        } catch (error: RpcChannelTimeoutException) {
            throw RemoteControlSessionException(
                reason = REASON_DESKTOP_BOOTSTRAP_TIMEOUT,
                message = error.message ?: "RPC channel initialization timed out.",
                cause = error,
            )
        } catch (error: RpcChannelException) {
            throw mapRpcException(error)
        }
    }

    private suspend fun rpcCall(
        active: ActiveBridge,
        block: suspend () -> RpcValue,
    ): RpcValue {
        try {
            return withTimeoutOrNull(requestTimeoutMs) { block() }
                ?: throw RemoteControlSessionException(
                    reason = REASON_DESKTOP_BOOTSTRAP_TIMEOUT,
                    message = "Desktop did not respond in time.",
                )
        } catch (error: RemoteControlSessionException) {
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (error: RpcChannelTimeoutException) {
            throw RemoteControlSessionException(
                reason = REASON_DESKTOP_BOOTSTRAP_TIMEOUT,
                message = error.message ?: "RPC call timed out.",
                cause = error,
            )
        } catch (error: RpcChannelException) {
            throw mapRpcException(error)
        } catch (error: Throwable) {
            throw RemoteControlSessionException(
                reason = REASON_UNEXPECTED_ERROR,
                message = error.message ?: "Remote RPC call failed.",
                cause = error,
            )
        }
    }

    // 桥接/传输处置类失败可重连；仅真正的协议或会话终态原因保持 fatal，不能被误降级为可重试
    private fun dispositionReasonForFault(reason: String?): String {
        val normalized = reason?.trim().orEmpty()
        if (
            normalized in FATAL_TERMINAL_SESSION_FAILURE_REASONS ||
            normalized in TRANSIENT_TERMINAL_SESSION_FAILURE_REASONS
        ) {
            return normalized
        }
        return REASON_DESKTOP_DISCONNECTED
    }

    private fun mapRpcException(error: RpcChannelException): RemoteControlSessionException {
        val message = error.message ?: "Remote RPC call failed."
        val disposeReason = error.disposeReason
        val reason = when {
            disposeReason == null ->
                if (message.contains("disconnect", ignoreCase = true)) {
                    REASON_DESKTOP_DISCONNECTED
                } else {
                    REASON_UNEXPECTED_ERROR
                }
            disposeReason in FATAL_TERMINAL_SESSION_FAILURE_REASONS ->
                disposeReason
            disposeReason in TRANSIENT_TERMINAL_SESSION_FAILURE_REASONS ->
                disposeReason
            else -> REASON_DESKTOP_DISCONNECTED
        }
        return RemoteControlSessionException(reason, message, cause = error)
    }

    private fun parseSubscribeAck(value: RpcValue): SessionsIndexSubscriptionAck {
        val root = value as? RpcValue.Obj
            ?: throw protocolError("sessions-index ACK must be an object.")
        if (root.fields.keys != setOf("ack")) {
            throw protocolError("sessions-index ACK has unexpected fields.")
        }
        val ack = root.fields["ack"] as? RpcValue.Obj
            ?: throw protocolError("sessions-index ACK is missing.")
        val subscriptionId = (ack.fields["subscriptionId"] as? RpcValue.Str)?.value
            ?: throw protocolError("sessions-index ACK is missing subscriptionId.")
        if (subscriptionId.isEmpty()) {
            throw protocolError("sessions-index ACK subscriptionId must not be empty.")
        }
        val mode = (ack.fields["mode"] as? RpcValue.Str)?.value
            ?: throw protocolError("sessions-index ACK is missing mode.")
        if (mode != "snapshot" && mode != "resume") {
            throw protocolError("sessions-index ACK mode is invalid.")
        }
        val logEpoch = (ack.fields["logEpoch"] as? RpcValue.Str)?.value
            ?: throw protocolError("sessions-index ACK is missing logEpoch.")
        return SessionsIndexSubscriptionAck(subscriptionId, mode, logEpoch)
    }

    private fun workspaceTargetRpcValue(active: ActiveBridge): RpcValue.Obj {
        val fields = LinkedHashMap<String, RpcValue>()
        fields["workspacePath"] = RpcValue.Str(active.ready.workspacePath)
        active.ready.workspaceIdentity?.let { fields["workspaceIdentity"] = RpcValue.Str(it) }
        return RpcValue.Obj(fields)
    }

    private fun watermarkRpcValue(watermark: SessionsIndexWatermark): RpcValue.Obj {
        val fields = LinkedHashMap<String, RpcValue>()
        fields["logEpoch"] = RpcValue.Str(watermark.logEpoch)
        fields["seq"] = if (watermark.seq in Int.MIN_VALUE..Int.MAX_VALUE) {
            RpcValue.IntValue(watermark.seq.toInt())
        } else {
            RpcValue.LongValue(watermark.seq)
        }
        return RpcValue.Obj(fields)
    }

    private fun takePending(requestId: String, kind: PendingKind? = null): PendingEntry? =
        synchronized(lock) {
            val entry = pendingRequests[requestId] ?: return null
            if (kind != null && entry.kind != kind) return null
            pendingRequests.remove(requestId)
            entry
        }

    private fun ensureNotDisconnected() {
        if (synchronized(lock) { disconnected }) throw disconnectedException()
    }

    private fun disconnectedException(): RemoteControlSessionException =
        RemoteControlSessionException(
            reason = REASON_DESKTOP_DISCONNECTED,
            message = "Remote control session client disconnected.",
        )

    private fun protocolError(message: String): RemoteControlSessionException =
        RemoteControlSessionException(REASON_PROTOCOL_ERROR, message)

    private fun jsonObjectToRpcValue(json: JSONObject): RpcValue.Obj {
        val fields = LinkedHashMap<String, RpcValue>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            fields[key] = jsonValueToRpcValue(if (json.isNull(key)) null else json.opt(key))
        }
        return RpcValue.Obj(fields)
    }

    private fun jsonValueToRpcValue(value: Any?): RpcValue = when (value) {
        is RpcValue -> value
        null, JSONObject.NULL -> RpcValue.Null
        is JSONObject -> jsonObjectToRpcValue(value)
        is JSONArray -> {
            val values = ArrayList<RpcValue>(value.length())
            for (index in 0 until value.length()) {
                values.add(jsonValueToRpcValue(if (value.isNull(index)) null else value.opt(index)))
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

    private fun jsonIntegralLong(value: Any?): Long? {
        if (value == null || value === JSONObject.NULL) return null
        return when (value) {
            is Int -> value.toLong()
            is Long -> value
            is Number -> {
                val doubleValue = value.toDouble()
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
    }

    private companion object {
        const val CHANNEL_ZCODE_AGENT = "zcode-agent"
        const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000L
        const val DEFAULT_DEADLINE_TICK_INTERVAL_MS = 1_000L
        const val REASON_RELAY_UNAVAILABLE = "relay-unavailable"
        const val REASON_DESKTOP_BOOTSTRAP_TIMEOUT = "desktop-bootstrap-timeout"
        const val REASON_DESKTOP_DISCONNECTED = "desktop-disconnected"
        const val REASON_PROTOCOL_ERROR = "protocol-error"
        const val REASON_UNEXPECTED_ERROR = "unexpected-error"
        val KNOWN_FAILURE_REASONS = setOf(
            "session-not-found",
            "session-expired",
            "session-conflict",
            "workspace-closed",
            "desktop-disconnected",
            "invalid-mobile-connection",
            "desktop-bootstrap-timeout",
            "connection-recovery-timeout",
            "relay-unavailable",
            "unsupported-action",
            "unexpected-error",
        )
    }
}
