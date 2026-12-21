package dev.zcode.remote.terminal

import android.content.Context
import android.util.Log
import dev.zcode.remote.BuildConfig
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import kotlin.math.floor

internal sealed interface RelayIncoming {
    data class AuthAck(val deviceSid: String, val pairStatus: String) : RelayIncoming

    data class PairStatusAck(val pairStatus: String) : RelayIncoming

    data class Data(val payload: Any?) : RelayIncoming

    data class RelayError(val code: String, val message: String?) : RelayIncoming
}

private sealed interface TokenResult {
    data class Success(val token: String) : TokenResult

    data class Failure(
        val retryable: Boolean,
        val failure: RelayFailure,
        val code: String,
        val httpStatus: Int,
    ) : TokenResult
}

internal object RelayWire {
    const val TOKEN_PATH = "/api/v1/remote/token"
    const val WS_PATH = "/api/v1/remote/ws2"
    const val MAX_MESSAGE_BYTES = 1_048_576L
    const val MAX_TIMESTAMP_SECONDS = 253_402_300_799L

    private val TOKEN_PATTERN = Regex("^[A-Za-z0-9_-]{21}[AQgw]$")
    private val PAIR_STATUSES = setOf("waiting", "matched")
    private val ERROR_CODES = setOf(
        "AUTH_FAILED",
        "WRONG_PARAM",
        "KICKED",
        "INTERNAL",
        "DEVICE_OFFLINE",
    )

    fun tokenRequestBody(): JSONObject = JSONObject().put("role", "terminal")

    fun authInit(deviceSid: String, meta: JSONObject, nowMs: Long): JSONObject {
        return JSONObject()
            .put("type", "auth_init")
            .put("device_sid", deviceSid)
            .put("meta", JSONObject(meta.toString()))
            .put("client_ts", nowSeconds(nowMs))
    }

    fun pairStatusQuery(nowMs: Long): JSONObject {
        return JSONObject()
            .put("type", "pair_status_query")
            .put("client_ts", nowSeconds(nowMs))
    }

    fun dataMessage(payload: JSONObject, nowMs: Long): JSONObject {
        return JSONObject()
            .put("type", "data")
            .put("payload", payload)
            .put("client_ts", nowSeconds(nowMs))
    }

    fun webSocketUrl(endpointOrigin: String, token: String, deviceMid: String?): String? {
        val base = endpointOrigin.trim().toHttpUrlOrNull() ?: return null
        if (base.scheme != "http" && base.scheme != "https") {
            return null
        }
        val builder = base.newBuilder()
            .encodedPath(WS_PATH)
            .query(null)
            .fragment(null)
            .addQueryParameter("token", token)
        val mid = deviceMid?.trim()?.takeIf { it.isNotEmpty() }
        if (mid != null) {
            builder.addQueryParameter("mid", mid)
        }
        val httpUrl = builder.build().toString()
        return if (base.scheme == "https") {
            "wss://" + httpUrl.removePrefix("https://")
        } else {
            "ws://" + httpUrl.removePrefix("http://")
        }
    }

    fun parseTokenResponse(body: String): String? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val code = json.opt("code") as? Number ?: return null
        if (!isIntegralNumber(code) || code.toLong() != 0L) {
            return null
        }
        if (json.opt("msg") !is String) {
            return null
        }
        val data = json.opt("data") as? JSONObject ?: return null
        val token = data.opt("token") as? String ?: return null
        if (!TOKEN_PATTERN.matches(token)) {
            return null
        }
        val expiresIn = data.opt("expires_in") as? Number ?: return null
        if (!isIntegralNumber(expiresIn) || expiresIn.toLong() <= 0L) {
            return null
        }
        return token
    }

    fun parseIncoming(text: String): RelayIncoming? {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) {
            return null
        }
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val type = json.opt("type") as? String ?: return null
        return when (type) {
            "auth_ack" -> parseAuthAck(json)
            "pair_status_ack" -> parsePairStatusAck(json)
            "data" -> parseData(json)
            "error" -> parseError(json)
            else -> null
        }
    }

    private fun parseAuthAck(json: JSONObject): RelayIncoming? {
        if (!hasOnlyKeys(json, setOf("type", "device_sid", "terminal_sid", "pair_status", "server_ts"))) {
            return null
        }
        val deviceSid = json.opt("device_sid") as? String ?: return null
        if (!isDeviceSid(deviceSid)) {
            return null
        }
        if (json.has("terminal_sid") && json.opt("terminal_sid") !is String) {
            return null
        }
        val pairStatus = parsePairStatus(json) ?: return null
        if (!optionalServerTsValid(json)) {
            return null
        }
        return RelayIncoming.AuthAck(deviceSid, pairStatus)
    }

    private fun parsePairStatusAck(json: JSONObject): RelayIncoming? {
        if (!hasOnlyKeys(json, setOf("type", "terminal_sid", "pair_status", "server_ts"))) {
            return null
        }
        if (json.has("terminal_sid") && json.opt("terminal_sid") !is String) {
            return null
        }
        val pairStatus = parsePairStatus(json) ?: return null
        if (!optionalServerTsValid(json)) {
            return null
        }
        return RelayIncoming.PairStatusAck(pairStatus)
    }

    private fun parseData(json: JSONObject): RelayIncoming? {
        if (!hasOnlyKeys(json, setOf("type", "payload", "server_ts"))) {
            return null
        }
        if (!json.has("payload")) {
            return null
        }
        if (!optionalServerTsValid(json)) {
            return null
        }
        return RelayIncoming.Data(json.opt("payload"))
    }

    private fun parseError(json: JSONObject): RelayIncoming? {
        if (!hasOnlyKeys(json, setOf("type", "code", "message", "server_ts"))) {
            return null
        }
        val code = json.opt("code") as? String ?: return null
        if (code !in ERROR_CODES) {
            return null
        }
        val message = if (json.has("message")) {
            json.opt("message") as? String ?: return null
        } else {
            null
        }
        if (!optionalServerTsValid(json)) {
            return null
        }
        return RelayIncoming.RelayError(code, message)
    }

    private fun parsePairStatus(json: JSONObject): String? {
        val pairStatus = json.opt("pair_status") as? String ?: return null
        return pairStatus.takeIf { it in PAIR_STATUSES }
    }

    private fun optionalServerTsValid(json: JSONObject): Boolean {
        if (!json.has("server_ts")) {
            return true
        }
        val number = json.opt("server_ts") as? Number ?: return false
        if (!isIntegralNumber(number)) {
            return false
        }
        val value = number.toLong()
        return value in 0L..MAX_TIMESTAMP_SECONDS
    }

    private fun hasOnlyKeys(json: JSONObject, allowed: Set<String>): Boolean {
        val keys = json.keys()
        while (keys.hasNext()) {
            if (keys.next() !in allowed) {
                return false
            }
        }
        return true
    }

    private fun isDeviceSid(value: String): Boolean {
        if (value.length > 128 || value.trim().isEmpty()) {
            return false
        }
        return value.toByteArray(Charsets.UTF_8).size <= 128
    }

    private fun isIntegralNumber(value: Number): Boolean {
        return when (value) {
            is Int, is Long -> true
            is Double -> value.isFinite() && value == floor(value)
            is Float -> value.isFinite() && value == floor(value.toDouble()).toFloat()
            else -> false
        }
    }

    private fun nowSeconds(nowMs: Long): Long = (nowMs / 1_000L).coerceAtLeast(0L)
}

class RelayTerminalClient private constructor(
    private val credentialsProvider: () -> TerminalCredentials?,
    private val metaProvider: () -> JSONObject,
    initialListener: RelayTerminalListener,
    private var httpClient: OkHttpClient,
    private val ownsHttpClient: Boolean,
    private var policyFactory: () -> RelayRetryPolicy,
    private val clock: () -> Long,
    private val tokenRequestTimeoutMs: Long,
) {
    constructor(
        context: Context,
        credentialsProvider: () -> TerminalCredentials?,
        listener: RelayTerminalListener,
    ) : this(
        credentialsProvider = credentialsProvider,
        metaProvider = { buildAndroidMeta(context) },
        initialListener = listener,
        httpClient = OkHttpClient(),
        ownsHttpClient = true,
        policyFactory = { RelayRetryPolicy() },
        clock = System::currentTimeMillis,
        tokenRequestTimeoutMs = TOKEN_TIMEOUT_MS,
    )

    constructor(
        context: Context,
        credentialsProvider: () -> TerminalCredentials?,
        listener: RelayTerminalListener,
        httpClient: OkHttpClient,
    ) : this(
        credentialsProvider = credentialsProvider,
        metaProvider = { buildAndroidMeta(context) },
        initialListener = listener,
        httpClient = httpClient,
        ownsHttpClient = false,
        policyFactory = { RelayRetryPolicy() },
        clock = System::currentTimeMillis,
        tokenRequestTimeoutMs = TOKEN_TIMEOUT_MS,
    )

    internal constructor(
        credentialsProvider: () -> TerminalCredentials?,
        listener: RelayTerminalListener,
        httpClient: OkHttpClient,
        meta: JSONObject = JSONObject().put("platform", "android"),
        clock: () -> Long = System::currentTimeMillis,
        webSocketFactory: WebSocket.Factory? = null,
        policyFactory: (() -> RelayRetryPolicy)? = null,
        tokenTimeoutMs: Long = TOKEN_TIMEOUT_MS,
    ) : this(
        credentialsProvider = credentialsProvider,
        metaProvider = { JSONObject(meta.toString()) },
        initialListener = listener,
        httpClient = httpClient,
        ownsHttpClient = false,
        policyFactory = { RelayRetryPolicy(clock = clock) },
        clock = clock,
        tokenRequestTimeoutMs = tokenTimeoutMs,
    ) {
        if (webSocketFactory != null) {
            this.webSocketFactory = webSocketFactory
        }
        if (policyFactory != null) {
            this.policyFactory = policyFactory
        }
    }

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<RelayTerminalListener>().apply {
        add(initialListener)
    }
    private var state: RelayState = RelayState.Idle
    private var active = false
    private var terminal = false
    private var generation = 0L
    private var reconnectAttempt = 0
    private var scheduler: ScheduledExecutorService? = null
    private var callbackExecutor: ExecutorService? = null
    private var currentSocket: WebSocket? = null
    private var currentDeviceSid: String = ""
    private var tokenCall: Call? = null
    private var webSocketFactory: WebSocket.Factory? = null
    private var handshakeFuture: ScheduledFuture<*>? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var ackWatchdogFuture: ScheduledFuture<*>? = null
    private var waitingTimeoutFuture: ScheduledFuture<*>? = null
    private var deviceOfflineFuture: ScheduledFuture<*>? = null
    private var authenticated = false
    private var wasPaired = false
    private var hadPairedSession = false
    private var spreadNext = false
    private var backoffAttempt = 0
    private var connectStartedAtMs: Long = 0L
    private var authInitSentAtMs: Long = 0L
    private var ownedClientAlive = ownsHttpClient
    private var retryPolicy: RelayRetryPolicy = policyFactory()

    fun start() {
        synchronized(lock) {
            if (active) {
                return
            }
            ensureResourcesLocked()
            resetForStartLocked()
            active = true
            terminal = false
            setStateLocked(RelayState.Authenticating)
            if (!active || terminal) {
                return
            }
            beginConnectLocked()
        }
    }

    fun stop() {
        synchronized(lock) {
            if (state == RelayState.Stopped && !active) {
                return
            }
            active = false
            terminal = true
            invalidateAttemptLocked()
            clearReconnectTimerLocked()
            clearDeviceOfflineFailureTimerLocked()
            shutdownSchedulerLocked()
            releaseOwnedClientLocked()
            setStateLocked(RelayState.Stopped)
            emitDiagnosticLocked("stopped", emptyMap())
            shutdownCallbackExecutorLocked()
        }
    }

    fun sendAppPayload(payload: JSONObject): Boolean {
        synchronized(lock) {
            if (!active || terminal || state != RelayState.Paired || !authenticated) {
                return false
            }
            val socket = currentSocket ?: return false
            val serialized = RelayWire.dataMessage(payload, clock()).toString()
            if (serialized.toByteArray(Charsets.UTF_8).size > RelayWire.MAX_MESSAGE_BYTES) {
                emitDiagnosticLocked("payload-oversize", emptyMap())
                return false
            }
            val sent = runCatching { socket.send(serialized) }.getOrDefault(false)
            if (!sent) {
                emitDiagnosticLocked("payload-send-failed", emptyMap())
            }
            return sent
        }
    }

    fun currentState(): RelayState = synchronized(lock) { state }

    fun addListener(listener: RelayTerminalListener) {
        synchronized(lock) {
            if (listeners.none { it === listener }) {
                listeners.add(listener)
            }
        }
    }

    fun removeListener(listener: RelayTerminalListener) {
        listeners.remove(listener)
    }

    private fun beginConnectLocked() {
        if (!active || terminal) {
            return
        }
        invalidateAttemptLocked()
        val attemptGeneration = generation
        if (state != RelayState.Authenticating) {
            setStateLocked(RelayState.Authenticating)
            if (!active || terminal) {
                return
            }
        }
        connectStartedAtMs = clock()
        val credentials = runCatching { credentialsProvider() }.getOrNull()
        if (credentials == null) {
            failLocked(RelayFailure.AUTH_REQUIRED)
            return
        }
        val jwt = credentials.jwt.trim()
        if (jwt.isEmpty()) {
            failLocked(RelayFailure.AUTH_REQUIRED)
            return
        }
        val endpointOrigin = credentials.endpointOrigin.trim()
        val deviceSid = credentials.deviceSid.trim()
        if (endpointOrigin.isEmpty() || deviceSid.isEmpty() || deviceSid.length > 128 ||
            deviceSid.toByteArray(Charsets.UTF_8).size > 128
        ) {
            failLocked(RelayFailure.PROTOCOL_ERROR)
            return
        }
        val baseUrl = endpointOrigin.toHttpUrlOrNull()
        if (baseUrl == null || (baseUrl.scheme != "http" && baseUrl.scheme != "https")) {
            failLocked(RelayFailure.PROTOCOL_ERROR)
            return
        }
        currentDeviceSid = deviceSid
        val deviceMid = credentials.deviceMid?.trim()?.takeIf { it.isNotEmpty() }
        val tokenUrl = baseUrl.newBuilder()
            .encodedPath(RelayWire.TOKEN_PATH)
            .query(null)
            .fragment(null)
            .build()
        val request = Request.Builder()
            .url(tokenUrl)
            .post(RelayWire.tokenRequestBody().toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer $jwt")
            .build()
        val tokenClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(tokenRequestTimeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val call = tokenClient.newCall(request)
        tokenCall = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                synchronized(lock) {
                    if (!active || terminal || generation != attemptGeneration) {
                        return
                    }
                    tokenCall = null
                    // Bug 原因：OkHttp callTimeout 到期通过 cancel 实现，isCanceled 会把超时误当外部取消而静默挂死；
                    // 真正的外部取消已由上方 attemptGeneration 拦截，这里所有剩余失败都按可重试网络错误退避
                    emitDiagnosticLocked(
                        "token-failed",
                        mapOf(
                            "code" to "network",
                            "error" to e.javaClass.simpleName,
                            "retryable" to true,
                        ),
                    )
                    scheduleReconnectLocked(reason = "TOKEN_NETWORK")
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val result = classifyTokenResponse(response)
                synchronized(lock) {
                    if (!active || terminal || generation != attemptGeneration) {
                        return
                    }
                    tokenCall = null
                    when (result) {
                        is TokenResult.Success -> openSocketLocked(
                            token = result.token,
                            endpointOrigin = endpointOrigin,
                            deviceSid = deviceSid,
                            deviceMid = deviceMid,
                            attemptGeneration = attemptGeneration,
                        )
                        is TokenResult.Failure -> {
                            emitDiagnosticLocked(
                                "token-failed",
                                mapOf(
                                    "code" to result.code,
                                    "status" to result.httpStatus,
                                    "retryable" to result.retryable,
                                ),
                            )
                            if (result.retryable) {
                                scheduleReconnectLocked(reason = "TOKEN_${result.code}")
                            } else {
                                failLocked(result.failure)
                            }
                        }
                    }
                }
            }
        })
    }

    private fun classifyTokenResponse(response: Response): TokenResult {
        response.use { res ->
            val status = res.code
            if (status == 401) {
                return TokenResult.Failure(false, RelayFailure.AUTH_REQUIRED, "http_401", status)
            }
            if (status in 300..399) {
                return TokenResult.Failure(true, RelayFailure.RELAY_UNAVAILABLE, "http_$status", status)
            }
            if (!res.isSuccessful) {
                return TokenResult.Failure(
                    retryable = status >= 500,
                    failure = RelayFailure.RELAY_UNAVAILABLE,
                    code = "http_$status",
                    httpStatus = status,
                )
            }
            val body = try {
                res.body?.string() ?: ""
            } catch (error: IOException) {
                return TokenResult.Failure(true, RelayFailure.RELAY_UNAVAILABLE, "network", status)
            }
            val token = RelayWire.parseTokenResponse(body)
                ?: return TokenResult.Failure(
                    false,
                    RelayFailure.RELAY_UNAVAILABLE,
                    "invalid_response",
                    status,
                )
            return TokenResult.Success(token)
        }
    }

    private fun openSocketLocked(
        token: String,
        endpointOrigin: String,
        deviceSid: String,
        deviceMid: String?,
        attemptGeneration: Long,
    ) {
        if (!active || terminal || generation != attemptGeneration) {
            return
        }
        val wsUrl = RelayWire.webSocketUrl(endpointOrigin, token, deviceMid)
        if (wsUrl == null) {
            failLocked(RelayFailure.PROTOCOL_ERROR)
            return
        }
        scheduleHandshakeTimeoutLocked(attemptGeneration)
        val socket = try {
            (webSocketFactory ?: httpClient).newWebSocket(
                Request.Builder().url(wsUrl).build(),
                SocketListener(attemptGeneration),
            )
        } catch (error: RuntimeException) {
            emitDiagnosticLocked(
                "socket-create-failed",
                mapOf("error" to error.javaClass.simpleName),
            )
            scheduleReconnectLocked(reason = "SOCKET_CREATE_FAILED")
            return
        }
        currentSocket = socket
    }

    private fun scheduleHandshakeTimeoutLocked(attemptGeneration: Long) {
        clearHandshakeTimerLocked()
        val executor = scheduler ?: return
        if (executor.isShutdown) {
            return
        }
        try {
            handshakeFuture = executor.schedule({
                synchronized(lock) {
                    handshakeFuture = null
                    if (!active || terminal || generation != attemptGeneration) {
                        return@synchronized
                    }
                    emitDiagnosticLocked(
                        "handshake-timeout",
                        mapOf("attempt" to reconnectAttempt),
                    )
                    scheduleReconnectLocked(reason = "HANDSHAKE_TIMEOUT")
                }
            }, retryPolicy.ackTimeoutMs(), TimeUnit.MILLISECONDS)
        } catch (_: RuntimeException) {
            scheduleReconnectLocked(reason = "SCHEDULER_REJECTED")
        }
    }

    private fun handleIncomingTextLocked(text: String) {
        if (text.toByteArray(Charsets.UTF_8).size > RelayWire.MAX_MESSAGE_BYTES) {
            emitDiagnosticLocked("relay-message-oversize", emptyMap())
            return
        }
        val message = RelayWire.parseIncoming(text)
        if (message == null) {
            emitDiagnosticLocked("relay-message-invalid", emptyMap())
            return
        }
        when (message) {
            is RelayIncoming.AuthAck -> handleAuthAckLocked(message)
            is RelayIncoming.PairStatusAck -> handlePairStatusAckLocked(message)
            is RelayIncoming.Data -> handleDataLocked(message)
            is RelayIncoming.RelayError -> handleRelayErrorLocked(message.code)
        }
    }

    private fun handleAuthAckLocked(message: RelayIncoming.AuthAck) {
        if (state != RelayState.Authenticating) {
            emitDiagnosticLocked("unexpected-auth-ack", mapOf("state" to describeState(state)))
            return
        }
        if (message.deviceSid != currentDeviceSid) {
            emitDiagnosticLocked("auth-ack-mismatch", emptyMap())
            return
        }
        authenticated = true
        spreadNext = true
        clearHandshakeTimerLocked()
        reconnectAttempt = 0
        backoffAttempt = 0
        applyPairStatusLocked(message.pairStatus)
    }

    private fun handlePairStatusAckLocked(message: RelayIncoming.PairStatusAck) {
        if (!authenticated) {
            emitDiagnosticLocked("unauthenticated-pair-status", emptyMap())
            return
        }
        applyPairStatusLocked(message.pairStatus)
    }

    private fun applyPairStatusLocked(pairStatus: String) {
        if (pairStatus == "waiting") {
            if (wasPaired) {
                clearReconnectTimerLocked()
                clearWaitingTimerLocked()
                clearDeviceOfflineFailureTimerLocked()
                setStateLocked(RelayState.Waiting)
                startHeartbeatLocked()
                return
            }
            setStateLocked(RelayState.Waiting)
            startHeartbeatLocked()
            startWaitingTimerLocked()
            return
        }
        if (pairStatus == "matched") {
            val wasAlreadyPaired = state == RelayState.Paired
            clearWaitingTimerLocked()
            clearDeviceOfflineFailureTimerLocked()
            clearReconnectTimerLocked()
            clearHandshakeTimerLocked()
            wasPaired = true
            hadPairedSession = true
            reconnectAttempt = 0
            backoffAttempt = 0
            spreadNext = true
            setStateLocked(RelayState.Paired)
            startHeartbeatLocked()
            if (!wasAlreadyPaired) {
                val now = clock()
                val elapsedMs = if (connectStartedAtMs > 0L) {
                    (now - connectStartedAtMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                val authElapsedMs = if (authInitSentAtMs > 0L) {
                    (now - authInitSentAtMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                emitDiagnosticLocked(
                    "matched",
                    mapOf(
                        "elapsedMs" to elapsedMs,
                        "authElapsedMs" to authElapsedMs,
                    ),
                )
            }
        }
    }

    private fun handleDataLocked(message: RelayIncoming.Data) {
        if (!authenticated || state != RelayState.Paired) {
            emitDiagnosticLocked("data-ignored", mapOf("state" to describeState(state)))
            return
        }
        val payload = message.payload as? JSONObject
        if (payload == null) {
            emitDiagnosticLocked("data-payload-not-object", emptyMap())
            return
        }
        val snapshot = listeners.toList()
        enqueueCallbackLocked {
            for (listener in snapshot) {
                try {
                    listener.onAppPayload(payload)
                } catch (error: Exception) {
                    safeLog("listener-payload-failed ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun handleRelayErrorLocked(code: String) {
        emitDiagnosticLocked("relay-error", mapOf("code" to code))
        when (code) {
            "KICKED" -> {
                val delay = retryPolicy.nextKickedDelay()
                if (delay == null) {
                    failLocked(RelayFailure.SESSION_CONFLICT)
                } else {
                    scheduleReconnectLocked(delayMs = delay, reason = "KICKED")
                }
            }
            "AUTH_FAILED" -> failLocked(RelayFailure.AUTH_REQUIRED)
            "WRONG_PARAM" -> failLocked(RelayFailure.PROTOCOL_ERROR)
            "DEVICE_OFFLINE" -> recoverFromDeviceOfflineLocked()
            "INTERNAL" -> {
                if (state == RelayState.Paired ||
                    (hadPairedSession && state == RelayState.Waiting)
                ) {
                    enterWaitingForDeviceAfterRelayErrorLocked()
                } else {
                    recoverFromRelayInternalLocked()
                }
            }
            else -> failLocked(RelayFailure.PROTOCOL_ERROR)
        }
    }

    private fun recoverFromRelayInternalLocked() {
        stopHeartbeatLocked()
        clearWaitingTimerLocked()
        wasPaired = false
        scheduleReconnectLocked(reason = "INTERNAL")
    }

    private fun recoverFromDeviceOfflineLocked() {
        stopHeartbeatLocked()
        clearWaitingTimerLocked()
        wasPaired = false
        scheduleDeviceOfflineFailureTimerLocked()
        scheduleReconnectLocked(reason = "DEVICE_OFFLINE")
    }

    private fun enterWaitingForDeviceAfterRelayErrorLocked() {
        clearWaitingTimerLocked()
        clearDeviceOfflineFailureTimerLocked()
        clearReconnectTimerLocked()
        setStateLocked(RelayState.Waiting)
        startHeartbeatLocked()
    }

    private fun scheduleReconnectLocked(delayMs: Long? = null, reason: String) {
        if (!active || terminal) {
            return
        }
        if (reconnectFuture != null) {
            return
        }
        val attempt = reconnectAttempt + 1
        reconnectAttempt = attempt
        val delay = if (delayMs != null) {
            delayMs.coerceAtLeast(0L)
        } else if (spreadNext) {
            spreadNext = false
            retryPolicy.nextSpreadDelayMs()
        } else {
            val index = backoffAttempt
            backoffAttempt += 1
            retryPolicy.nextBackoff(index)
        }
        invalidateAttemptLocked()
        setStateLocked(RelayState.Reconnecting(attempt))
        emitDiagnosticLocked(
            "reconnect",
            mapOf("attempt" to attempt, "delayMs" to delay, "reason" to reason),
        )
        val executor = scheduler ?: return
        if (executor.isShutdown) {
            return
        }
        val scheduledGeneration = generation
        try {
            reconnectFuture = executor.schedule({
                synchronized(lock) {
                    reconnectFuture = null
                    if (!active || terminal || generation != scheduledGeneration) {
                        return@synchronized
                    }
                    wasPaired = false
                    beginConnectLocked()
                }
            }, delay, TimeUnit.MILLISECONDS)
        } catch (_: RuntimeException) {
            failLocked(RelayFailure.RELAY_UNAVAILABLE)
        }
    }

    private fun failLocked(failure: RelayFailure) {
        if (terminal) {
            return
        }
        active = false
        terminal = true
        invalidateAttemptLocked()
        clearReconnectTimerLocked()
        clearDeviceOfflineFailureTimerLocked()
        shutdownSchedulerLocked()
        releaseOwnedClientLocked()
        emitDiagnosticLocked("failed", mapOf("code" to failure.name))
        setStateLocked(RelayState.Failed(failure))
    }

    private fun startHeartbeatLocked() {
        scheduleAckWatchdogLocked()
        if (heartbeatFuture == null) {
            scheduleHeartbeatQueryLocked()
        }
    }

    private fun scheduleHeartbeatQueryLocked() {
        val executor = scheduler ?: return
        if (executor.isShutdown || heartbeatFuture != null) {
            return
        }
        val scheduledGeneration = generation
        try {
            heartbeatFuture = executor.schedule({
                synchronized(lock) {
                    heartbeatFuture = null
                    if (!active || terminal || !authenticated ||
                        generation != scheduledGeneration
                    ) {
                        return@synchronized
                    }
                    sendPairStatusQueryLocked()
                    if (active && !terminal && authenticated && currentSocket != null &&
                        generation == scheduledGeneration
                    ) {
                        scheduleHeartbeatQueryLocked()
                    }
                }
            }, retryPolicy.heartbeatDelayMs(), TimeUnit.MILLISECONDS)
        } catch (_: RuntimeException) {
            heartbeatFuture = null
        }
    }

    private fun scheduleAckWatchdogLocked() {
        ackWatchdogFuture?.cancel(false)
        ackWatchdogFuture = null
        val executor = scheduler ?: return
        if (executor.isShutdown) {
            return
        }
        val scheduledGeneration = generation
        try {
            ackWatchdogFuture = executor.schedule({
                synchronized(lock) {
                    ackWatchdogFuture = null
                    if (!active || terminal || !authenticated ||
                        generation != scheduledGeneration
                    ) {
                        return@synchronized
                    }
                    emitDiagnosticLocked(
                        "heartbeat-timeout",
                        mapOf("attempt" to reconnectAttempt),
                    )
                    scheduleReconnectLocked(reason = "HEARTBEAT_TIMEOUT")
                }
            }, retryPolicy.ackTimeoutMs(), TimeUnit.MILLISECONDS)
        } catch (_: RuntimeException) {
            ackWatchdogFuture = null
        }
    }

    private fun sendPairStatusQueryLocked() {
        val socket = currentSocket ?: return
        if (!authenticated) {
            return
        }
        val sent = runCatching {
            socket.send(RelayWire.pairStatusQuery(clock()).toString())
        }.getOrDefault(false)
        if (!sent) {
            emitDiagnosticLocked("heartbeat-send-failed", emptyMap())
        }
    }

    private fun startWaitingTimerLocked() {
        if (waitingTimeoutFuture != null) {
            return
        }
        val executor = scheduler ?: return
        if (executor.isShutdown) {
            return
        }
        try {
            waitingTimeoutFuture = executor.schedule({
                synchronized(lock) {
                    waitingTimeoutFuture = null
                    if (!active || terminal || state != RelayState.Waiting) {
                        return@synchronized
                    }
                    emitDiagnosticLocked("waiting-timeout", emptyMap())
                    failLocked(RelayFailure.DEVICE_OFFLINE)
                }
            }, WAITING_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: RuntimeException) {
            waitingTimeoutFuture = null
        }
    }

    private fun scheduleDeviceOfflineFailureTimerLocked() {
        if (deviceOfflineFuture != null) {
            return
        }
        val executor = scheduler ?: return
        if (executor.isShutdown) {
            return
        }
        try {
            deviceOfflineFuture = executor.schedule({
                synchronized(lock) {
                    deviceOfflineFuture = null
                    if (!active || terminal) {
                        return@synchronized
                    }
                    emitDiagnosticLocked("device-offline-timeout", emptyMap())
                    failLocked(RelayFailure.DEVICE_OFFLINE)
                }
            }, DEVICE_OFFLINE_GRACE_MS, TimeUnit.MILLISECONDS)
        } catch (_: RuntimeException) {
            deviceOfflineFuture = null
        }
    }

    private fun invalidateAttemptLocked() {
        generation += 1
        tokenCall?.cancel()
        tokenCall = null
        clearHandshakeTimerLocked()
        stopHeartbeatLocked()
        clearWaitingTimerLocked()
        val socket = currentSocket
        currentSocket = null
        authenticated = false
        if (socket != null) {
            abortSocket(socket)
        }
    }

    private fun stopHeartbeatLocked() {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        ackWatchdogFuture?.cancel(false)
        ackWatchdogFuture = null
    }

    private fun clearHandshakeTimerLocked() {
        handshakeFuture?.cancel(false)
        handshakeFuture = null
    }

    private fun clearWaitingTimerLocked() {
        waitingTimeoutFuture?.cancel(false)
        waitingTimeoutFuture = null
    }

    private fun clearReconnectTimerLocked() {
        reconnectFuture?.cancel(false)
        reconnectFuture = null
    }

    private fun clearDeviceOfflineFailureTimerLocked() {
        deviceOfflineFuture?.cancel(false)
        deviceOfflineFuture = null
    }

    private fun ensureResourcesLocked() {
        val currentScheduler = scheduler
        if (currentScheduler == null || currentScheduler.isShutdown) {
            scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "ZcodeRelayTerminal").apply { isDaemon = true }
            }
        }
        if (ownsHttpClient && !ownedClientAlive) {
            httpClient = OkHttpClient()
            ownedClientAlive = true
        }
    }

    private fun resetForStartLocked() {
        invalidateAttemptLocked()
        clearReconnectTimerLocked()
        clearDeviceOfflineFailureTimerLocked()
        retryPolicy = policyFactory()
        reconnectAttempt = 0
        backoffAttempt = 0
        spreadNext = false
        wasPaired = false
        hadPairedSession = false
        authenticated = false
        currentDeviceSid = ""
        connectStartedAtMs = 0L
        authInitSentAtMs = 0L
    }

    private fun shutdownSchedulerLocked() {
        scheduler?.shutdownNow()
        scheduler = null
    }

    private fun releaseOwnedClientLocked() {
        if (!ownsHttpClient || !ownedClientAlive) {
            return
        }
        ownedClientAlive = false
        runCatching { httpClient.dispatcher.executorService.shutdown() }
        runCatching { httpClient.connectionPool.evictAll() }
    }

    private fun abortSocket(webSocket: WebSocket) {
        runCatching { webSocket.close(1000, null) }
        runCatching { webSocket.cancel() }
    }

    private fun setStateLocked(newState: RelayState) {
        if (state == newState) {
            return
        }
        val previous = state
        state = newState
        val previousLabel = describeState(previous)
        val nextLabel = describeState(newState)
        safeLog("state $previousLabel -> $nextLabel")
        val fields = mapOf<String, Any?>(
            "previous" to previousLabel,
            "state" to nextLabel,
        )
        val snapshot = listeners.toList()
        enqueueCallbackLocked {
            for (listener in snapshot) {
                try {
                    listener.onDiagnostic("state", fields)
                } catch (error: Exception) {
                    safeLog("listener-diagnostic-failed ${error.javaClass.simpleName}")
                }
            }
            for (listener in snapshot) {
                try {
                    listener.onStateChanged(newState)
                } catch (error: Exception) {
                    safeLog("listener-state-failed ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun emitDiagnosticLocked(event: String, fields: Map<String, Any?>) {
        val fieldText = if (fields.isEmpty()) {
            ""
        } else {
            " " + fields.entries.joinToString(" ") { (key, value) -> "$key=$value" }
        }
        safeLog("$event$fieldText")
        val snapshot = listeners.toList()
        enqueueCallbackLocked {
            for (listener in snapshot) {
                try {
                    listener.onDiagnostic(event, fields)
                } catch (error: Exception) {
                    safeLog("listener-diagnostic-failed ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun ensureCallbackExecutorLocked(): ExecutorService {
        val current = callbackExecutor
        if (current != null && !current.isShutdown) {
            return current
        }
        val created = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ZcodeRelayCallbacks").apply { isDaemon = true }
        }
        callbackExecutor = created
        return created
    }

    private fun enqueueCallbackLocked(task: () -> Unit) {
        val executor = ensureCallbackExecutorLocked()
        try {
            executor.execute(task)
        } catch (_: RuntimeException) {
            // 回调执行器在 stop 后拒绝新任务；状态机本身不受影响
        }
    }

    private fun shutdownCallbackExecutorLocked() {
        val executor = callbackExecutor ?: return
        callbackExecutor = null
        runCatching { executor.shutdown() }
    }

    private fun safeLog(message: String) {
        runCatching { Log.i(LOG_TAG, message) }
    }

    private inner class SocketListener(private val attemptGeneration: Long) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                if (!active || terminal || generation != attemptGeneration ||
                    currentSocket !== webSocket
                ) {
                    runCatching { webSocket.cancel() }
                    return
                }
                if (state != RelayState.Authenticating) {
                    setStateLocked(RelayState.Authenticating)
                }
                val meta = runCatching { metaProvider() }.getOrNull() ?: JSONObject()
                val authInit = RelayWire.authInit(currentDeviceSid, meta, clock())
                val sent = runCatching { webSocket.send(authInit.toString()) }.getOrDefault(false)
                authInitSentAtMs = if (sent) clock() else 0L
                emitDiagnosticLocked("socket-open", mapOf("authInitSent" to sent))
                if (!sent) {
                    scheduleReconnectLocked(reason = "AUTH_INIT_SEND_FAILED")
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            synchronized(lock) {
                if (!active || terminal || generation != attemptGeneration ||
                    currentSocket !== webSocket
                ) {
                    return
                }
                handleIncomingTextLocked(text)
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            synchronized(lock) {
                if (!active || terminal || generation != attemptGeneration ||
                    currentSocket !== webSocket
                ) {
                    return
                }
                emitDiagnosticLocked("binary-message", emptyMap())
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                if (!active || terminal || generation != attemptGeneration ||
                    currentSocket !== webSocket
                ) {
                    return
                }
                emitDiagnosticLocked("socket-close", mapOf("code" to code))
                scheduleReconnectLocked(reason = "SERVER_CLOSE")
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                if (!active || terminal || generation != attemptGeneration ||
                    currentSocket !== webSocket
                ) {
                    return
                }
                emitDiagnosticLocked("socket-closed", mapOf("code" to code))
                scheduleReconnectLocked(reason = "SOCKET_CLOSED")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            synchronized(lock) {
                if (!active || terminal || generation != attemptGeneration ||
                    currentSocket !== webSocket
                ) {
                    return
                }
                emitDiagnosticLocked("socket-error", mapOf("error" to t.javaClass.simpleName))
                scheduleReconnectLocked(reason = "SOCKET_ERROR")
            }
        }
    }

    private companion object {
        const val LOG_TAG = "ZcodeRelayTerminal"
        const val TOKEN_TIMEOUT_MS = 15_000L
        const val WAITING_TIMEOUT_MS = 30_000L
        const val DEVICE_OFFLINE_GRACE_MS = 15_000L
        val JSON_MEDIA_TYPE = "application/json".toMediaType()

        fun describeState(state: RelayState): String = when (state) {
            RelayState.Idle -> "Idle"
            RelayState.Authenticating -> "Authenticating"
            RelayState.Waiting -> "Waiting"
            RelayState.Paired -> "Paired"
            RelayState.Stopped -> "Stopped"
            is RelayState.Reconnecting -> "Reconnecting(${state.attempt})"
            is RelayState.Failed -> "Failed(${state.failure.name})"
        }

        fun buildAndroidMeta(context: Context): JSONObject {
            val name = runCatching {
                context.applicationInfo.loadLabel(context.packageManager)?.toString()?.trim()
            }.getOrNull()?.takeIf { it.isNotEmpty() }
            return JSONObject().apply {
                put("platform", "android")
                put("version", BuildConfig.VERSION_NAME)
                if (name != null) {
                    put("name", name)
                }
            }
        }
    }
}
