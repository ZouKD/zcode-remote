package dev.zcode.remote.terminal

import java.math.BigDecimal
import java.math.BigInteger
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

object AppPayloadCodec {
    private const val MAX_TRANSPORT_ID_LENGTH = 256
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    private val TRANSPORT_ID_PATTERN = Regex("^[A-Za-z0-9._~-]+$")
    private val WORKSPACE_KINDS = setOf("local", "remote")
    private val WORKSPACE_PURPOSES = setOf("project", "conversation")
    private val CONNECTION_STATES = setOf("connected", "disconnected", "reconnecting")
    private val FAILURE_REASONS = setOf(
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
    private val DEGRADED_REASONS = setOf(
        "rpc-transport-fault",
        "rpc-frame-gap",
        "buffer-overflow",
        "buffer-timeout",
        "source-session-replaced",
        "terminal-owner-ended",
    )
    private val UNMODELED_PAYLOAD_TYPES = setOf(
        "telemetry-report",
        "bootstrap-request",
        "workspace-list-request",
        "workspace-list-updated",
        "workspace-bridge-open",
        "workspace-reconnect-request",
        "workspace-reconnect-response",
        "mobile-view-state-update",
        "mobile-task-view-update",
        "mobile-task-view-request",
        "platform-request",
        "platform-response",
        "app-error",
        "mobile-diagnostic",
        "workspace-create-request",
        "workspace-create-response",
        "task-pin-request",
        "task-pin-response",
        "task-archive-request",
        "task-archive-response",
        "mobile-log",
        "mobile-log-pull-request",
        "mobile-log-pull-response",
    )

    fun parseInbound(raw: JSONObject): InboundAppPayload? {
        return try {
            val type = raw.opt("zcode_type") as? String ?: return null
            when (type) {
                "bootstrap-response" -> {
                    val result = parseBootstrapResponse(raw) ?: return null
                    InboundAppPayload.Bootstrap(result)
                }
                "workspace-list-response" -> {
                    val result = parseWorkspaceListResponse(raw) ?: return null
                    InboundAppPayload.WorkspaceList(result)
                }
                "workspace-bridge-ready" -> {
                    val ready = parseBridgeReadyPayload(raw) ?: return null
                    InboundAppPayload.BridgeReady(ready)
                }
                "workspace-bridge-error" -> {
                    parseBridgeError(raw) ?: return null
                }
                "bridge-degraded" -> {
                    parseBridgeDegraded(raw) ?: return null
                }
                // rpc-frame 深校验由 Task 4 的 RpcFrameTransport 负责，这里只透传
                "rpc-frame", "rpc-frame-ack" -> InboundAppPayload.RpcFrame(raw)
                in UNMODELED_PAYLOAD_TYPES -> InboundAppPayload.Raw(raw)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeBootstrapRequest(
        requestId: String,
        terminalClientSessionId: String,
    ): JSONObject {
        requireNonBlank(requestId, "requestId")
        requireTransportId(terminalClientSessionId, "terminalClientSessionId")
        return JSONObject()
            .put("zcode_type", "bootstrap-request")
            .put("requestId", requestId)
            .put("terminalClientSessionId", terminalClientSessionId)
    }

    fun encodeWorkspaceListRequest(requestId: String): JSONObject {
        requireNonBlank(requestId, "requestId")
        return JSONObject()
            .put("zcode_type", "workspace-list-request")
            .put("requestId", requestId)
    }

    fun encodeBridgeOpen(request: BridgeOpenCommand): JSONObject {
        requireNonBlank(request.requestId, "requestId")
        requireTransportId(request.terminalClientSessionId, "terminalClientSessionId")
        requireTransportId(request.bridgeSessionId, "bridgeSessionId")
        requireNonBlank(request.workspaceKey, "workspaceKey")
        request.bridgeGeneration?.let { generation ->
            require(generation >= 0) { "bridgeGeneration must be nonnegative" }
        }
        request.recoveryId?.let { requireTransportId(it, "recoveryId") }
        request.taskId?.let { requireNonBlank(it, "taskId") }
        request.taskHostId?.let { requireNonBlank(it, "taskHostId") }
        request.fileTreeTaskId?.let { requireNonBlank(it, "fileTreeTaskId") }

        val taskId = request.taskId
        val taskHostId = request.taskHostId
        val fileTreeTaskId = request.fileTreeTaskId
        require(!(taskId != null && fileTreeTaskId != null)) {
            "taskId and fileTreeTaskId cannot both be set"
        }
        require(fileTreeTaskId == null || taskHostId != null) {
            "fileTreeTaskId requires taskHostId"
        }
        require(taskHostId == null || taskId != null || fileTreeTaskId != null) {
            "taskHostId requires taskId or fileTreeTaskId"
        }

        val encoded = JSONObject()
            .put("zcode_type", "workspace-bridge-open")
            .put("terminalClientSessionId", request.terminalClientSessionId)
            .put("requestId", request.requestId)
            .put("bridgeSessionId", request.bridgeSessionId)
        request.bridgeGeneration?.let { encoded.put("bridgeGeneration", it) }
        request.recoveryId?.let { encoded.put("recoveryId", it) }
        encoded.put("workspaceKey", request.workspaceKey)
        taskId?.let { encoded.put("taskId", it) }
        taskHostId?.let { encoded.put("taskHostId", it) }
        fileTreeTaskId?.let { encoded.put("fileTreeTaskId", it) }
        return encoded
    }

    fun encodeMobileViewStateUpdate(viewState: MobileViewState): JSONObject {
        viewState.activeWorkspaceKey?.let { requireNonBlank(it, "activeWorkspaceKey") }
        viewState.activeTaskId?.let { requireNonBlank(it, "activeTaskId") }
        val encodedViewState = JSONObject()
        viewState.activeWorkspaceKey?.let { encodedViewState.put("activeWorkspaceKey", it) }
        viewState.activeTaskId?.let { encodedViewState.put("activeTaskId", it) }
        encodedViewState.put("updatedAt", viewState.updatedAt)
        return JSONObject()
            .put("zcode_type", "mobile-view-state-update")
            .put("viewState", encodedViewState)
    }

    fun createRequestId(prefix: String): String {
        require(prefix.isNotBlank()) { "prefix must not be blank" }
        return "$prefix-${UUID.randomUUID()}"
    }

    private fun parseBootstrapResponse(raw: JSONObject): BootstrapResult? {
        val resultJson = requireSuccessResult(raw) ?: return null
        val fields = StrictFields(resultJson)
        val windowControlSessionId =
            fields.requireNonEmptyString("windowControlSessionId") ?: return null
        val desktopAppVersion = fields.optionalNonEmptyString("desktopAppVersion")
        val workspaces = parseWorkspaces(fields) ?: return null
        val initialViewStateJson = fields.optionalObject("initialViewState")
        val mobileViewStateJson = fields.optionalObject("mobileViewState")
        val mobileTaskViewEpoch = fields.optionalTransportId("mobileTaskViewEpoch")
        if (!fields.isValid) return null
        if (initialViewStateJson != null && parseMobileViewState(initialViewStateJson) == null) {
            return null
        }
        val mobileViewState = mobileViewStateJson?.let { parseMobileViewState(it) ?: return null }
        return BootstrapResult(
            windowControlSessionId = windowControlSessionId,
            desktopAppVersion = desktopAppVersion,
            workspaces = workspaces,
            mobileViewState = mobileViewState,
            mobileTaskViewEpoch = mobileTaskViewEpoch,
        )
    }

    private fun parseWorkspaceListResponse(raw: JSONObject): WorkspaceListResult? {
        val resultJson = requireSuccessResult(raw) ?: return null
        val fields = StrictFields(resultJson)
        val workspaces = parseWorkspaces(fields) ?: return null
        val activeWorkspaceKey = fields.optionalNonEmptyString("activeWorkspaceKey")
        val activeTaskId = fields.optionalNonEmptyString("activeTaskId")
        if (!fields.isValid) return null
        return WorkspaceListResult(
            workspaces = workspaces,
            activeWorkspaceKey = activeWorkspaceKey,
            activeTaskId = activeTaskId,
        )
    }

    private fun parseBridgeReadyPayload(raw: JSONObject): BridgeReady? {
        val fields = StrictFields(raw)
        val requestId = fields.requireNonEmptyString("requestId") ?: return null
        fields.requireTransportId("bridgeSessionId") ?: return null
        val bridgeGeneration = fields.optionalNonNegativeInt("bridgeGeneration")
        val recoveryId = fields.optionalTransportId("recoveryId")
        val bridgeJson = fields.requireObject("bridge") ?: return null
        if (!fields.isValid) return null

        val bridgeFields = StrictFields(bridgeJson)
        bridgeFields.optionalTransportId("terminalOwnerId")
        val bridgeSessionId = bridgeFields.requireTransportId("bridgeSessionId") ?: return null
        bridgeFields.optionalNonNegativeInt("bridgeGeneration")
        bridgeFields.optionalTransportId("recoveryId")
        val kind = bridgeFields.requireEnum("kind", WORKSPACE_KINDS) ?: return null
        val workspaceKey = bridgeFields.requireNonEmptyString("workspaceKey") ?: return null
        val workspacePath = bridgeFields.requireNonEmptyString("workspacePath") ?: return null
        bridgeFields.optionalNonEmptyString("initialTaskId")
        // 外部 relay bridge schema 不含 bridgeToken，缺失时保留空串兼容既有接口
        val hasBridgeToken = bridgeJson.has("bridgeToken")
        val bridgeTokenValue = bridgeFields.optionalString("bridgeToken")
        if (!bridgeFields.isValid) return null
        val bridgeToken = if (hasBridgeToken) {
            bridgeTokenValue ?: return null
        } else {
            ""
        }

        var workspaceIdentity: String? = null
        if (kind == "remote") {
            workspaceIdentity =
                bridgeFields.requireNonEmptyString("workspaceIdentity") ?: return null
            bridgeFields.requireNonEmptyString("remoteSessionId") ?: return null
            bridgeFields.optionalEnum("workspacePurpose", WORKSPACE_PURPOSES)
            val capabilitiesJson = bridgeFields.optionalObject("capabilities")
            if (capabilitiesJson != null && capabilitiesJson.has("windowProjectDirectory")) {
                if (capabilitiesJson.opt("windowProjectDirectory") != true) return null
            }
            if (!bridgeFields.isValid) return null
        }

        return BridgeReady(
            requestId = requestId,
            bridgeSessionId = bridgeSessionId,
            bridgeGeneration = bridgeGeneration,
            recoveryId = recoveryId,
            bridgeToken = bridgeToken,
            workspaceKey = workspaceKey,
            workspacePath = workspacePath,
            workspaceIdentity = workspaceIdentity,
        )
    }

    private fun parseBridgeError(raw: JSONObject): InboundAppPayload.BridgeError? {
        val fields = StrictFields(raw)
        val requestId = fields.requireNonEmptyString("requestId") ?: return null
        val bridgeSessionId = fields.optionalTransportId("bridgeSessionId")
        val bridgeGeneration = fields.optionalNonNegativeInt("bridgeGeneration")
        val recoveryId = fields.optionalTransportId("recoveryId")
        val reason = fields.requireEnum("reason", FAILURE_REASONS) ?: return null
        val error = fields.requireString("error") ?: return null
        if (!fields.isValid) return null
        return InboundAppPayload.BridgeError(
            requestId = requestId,
            reason = reason,
            error = error,
            bridgeSessionId = bridgeSessionId,
            bridgeGeneration = bridgeGeneration,
            recoveryId = recoveryId,
        )
    }

    private fun parseBridgeDegraded(raw: JSONObject): InboundAppPayload.BridgeDegraded? {
        val fields = StrictFields(raw)
        val bridgeSessionId = fields.requireTransportId("bridgeSessionId") ?: return null
        fields.optionalNonNegativeInt("bridgeGeneration")
        fields.optionalTransportId("recoveryId")
        val reason = fields.requireEnum("reason", DEGRADED_REASONS) ?: return null
        fields.optionalNonNegativeSafeInteger("seq")
        fields.optionalNonNegativeSafeInteger("expectedSeq")
        fields.optionalNonNegativeSafeInteger("droppedCount")
        if (!fields.isValid) return null
        return InboundAppPayload.BridgeDegraded(
            bridgeSessionId = bridgeSessionId,
            reason = reason,
        )
    }

    private fun requireSuccessResult(raw: JSONObject): JSONObject? {
        val fields = StrictFields(raw)
        fields.requireNonEmptyString("requestId") ?: return null
        fields.requireTrue("success")
        if (!fields.isValid) return null
        return fields.requireObject("result")
    }

    private fun parseWorkspaces(fields: StrictFields): List<WorkspaceTarget>? {
        val array = fields.requireArray("workspaces") ?: return null
        val workspaces = ArrayList<WorkspaceTarget>(array.length())
        for (index in 0 until array.length()) {
            val item = array.opt(index) as? JSONObject ?: return null
            val target = parseWorkspaceTarget(item) ?: return null
            workspaces.add(target)
        }
        return workspaces
    }

    private fun parseWorkspaceTarget(json: JSONObject): WorkspaceTarget? {
        val fields = StrictFields(json)
        val workspacePath = fields.requireNonEmptyString("workspacePath") ?: return null
        val workspaceIdentity = fields.optionalNonEmptyString("workspaceIdentity")
        val remoteSessionId = fields.optionalNonEmptyString("remoteSessionId")
        val label = fields.requireNonEmptyString("label") ?: return null
        fields.optionalEnum("workspacePurpose", WORKSPACE_PURPOSES)
        val kind = fields.requireEnum("kind", WORKSPACE_KINDS) ?: return null
        val connectionState = fields.optionalEnum("connectionState", CONNECTION_STATES)
        fields.optionalString("lastConnectionError")
        if (!fields.isValid) return null
        return WorkspaceTarget(
            workspacePath = workspacePath,
            workspaceIdentity = workspaceIdentity,
            remoteSessionId = remoteSessionId,
            label = label,
            kind = kind,
            connectionState = connectionState,
        )
    }

    private fun parseMobileViewState(json: JSONObject): MobileViewState? {
        val fields = StrictFields(json)
        val activeWorkspaceKey = fields.optionalNonEmptyString("activeWorkspaceKey")
        val activeTaskId = fields.optionalNonEmptyString("activeTaskId")
        val updatedAt = fields.requireIntegralLong("updatedAt") ?: return null
        if (!fields.isValid) return null
        return MobileViewState(
            activeWorkspaceKey = activeWorkspaceKey,
            activeTaskId = activeTaskId,
            updatedAt = updatedAt,
        )
    }

    private fun requireNonBlank(value: String, name: String): String {
        require(value.isNotBlank()) { "$name must not be blank" }
        return value
    }

    private fun requireTransportId(value: String, name: String): String {
        require(value.length <= MAX_TRANSPORT_ID_LENGTH && TRANSPORT_ID_PATTERN.matches(value)) {
            "$name must be a valid transport id"
        }
        return value
    }

    private fun integralLong(value: Any?): Long? {
        if (value !is Number) return null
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

    private class StrictFields(private val json: JSONObject) {
        private var invalid = false

        val isValid: Boolean
            get() = !invalid

        fun requireNonEmptyString(name: String): String? {
            if (!json.has(name)) return markInvalid()
            val value = json.opt(name)
            if (value !is String) return markInvalid()
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return markInvalid()
            return trimmed
        }

        fun optionalNonEmptyString(name: String): String? {
            if (!json.has(name)) return null
            val value = json.opt(name)
            if (value !is String) return markInvalid()
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return markInvalid()
            return trimmed
        }

        fun requireString(name: String): String? {
            if (!json.has(name)) return markInvalid()
            val value = json.opt(name)
            if (value !is String) return markInvalid()
            return value
        }

        fun optionalString(name: String): String? {
            if (!json.has(name)) return null
            val value = json.opt(name)
            if (value !is String) return markInvalid()
            return value
        }

        fun requireTransportId(name: String): String? {
            val value = requireNonEmptyString(name) ?: return null
            if (value.length > MAX_TRANSPORT_ID_LENGTH || !TRANSPORT_ID_PATTERN.matches(value)) {
                return markInvalid()
            }
            return value
        }

        fun optionalTransportId(name: String): String? {
            if (!json.has(name)) return null
            val value = json.opt(name)
            if (value !is String) return markInvalid()
            val trimmed = value.trim()
            if (trimmed.isEmpty() ||
                trimmed.length > MAX_TRANSPORT_ID_LENGTH ||
                !TRANSPORT_ID_PATTERN.matches(trimmed)
            ) {
                return markInvalid()
            }
            return trimmed
        }

        fun requireEnum(name: String, allowed: Set<String>): String? {
            if (!json.has(name)) return markInvalid()
            val value = json.opt(name)
            if (value !is String || value !in allowed) return markInvalid()
            return value
        }

        fun optionalEnum(name: String, allowed: Set<String>): String? {
            if (!json.has(name)) return null
            val value = json.opt(name)
            if (value !is String || value !in allowed) return markInvalid()
            return value
        }

        fun requireTrue(name: String) {
            if (!json.has(name)) {
                invalid = true
                return
            }
            if (json.opt(name) != true) {
                invalid = true
            }
        }

        fun requireObject(name: String): JSONObject? {
            if (!json.has(name)) return markInvalid()
            return json.opt(name) as? JSONObject ?: markInvalid()
        }

        fun optionalObject(name: String): JSONObject? {
            if (!json.has(name)) return null
            return json.opt(name) as? JSONObject ?: markInvalid()
        }

        fun requireArray(name: String): JSONArray? {
            if (!json.has(name)) return markInvalid()
            return json.opt(name) as? JSONArray ?: markInvalid()
        }

        fun requireIntegralLong(name: String): Long? {
            if (!json.has(name)) return markInvalid()
            return integralLong(json.opt(name)) ?: markInvalid()
        }

        fun optionalNonNegativeInt(name: String): Int? {
            if (!json.has(name)) return null
            val value = integralLong(json.opt(name)) ?: return markInvalid()
            if (value < 0 || value > Int.MAX_VALUE) return markInvalid()
            return value.toInt()
        }

        fun optionalNonNegativeSafeInteger(name: String) {
            if (!json.has(name)) return
            val value = integralLong(json.opt(name))
            if (value == null || value < 0 || value > MAX_SAFE_INTEGER) {
                invalid = true
            }
        }

        private fun markInvalid(): Nothing? {
            invalid = true
            return null
        }
    }
}
