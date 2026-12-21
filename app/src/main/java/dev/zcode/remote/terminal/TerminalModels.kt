package dev.zcode.remote.terminal

import org.json.JSONObject

data class TerminalCredentials(
    val jwt: String,
    val endpointOrigin: String,
    val deviceSid: String,
    val deviceMid: String?,
)

sealed interface RelayState {
    data object Idle : RelayState

    data object Authenticating : RelayState

    data object Waiting : RelayState

    data object Paired : RelayState

    data class Reconnecting(val attempt: Int) : RelayState

    data class Failed(val failure: RelayFailure) : RelayState

    data object Stopped : RelayState
}

enum class RelayFailure {
    AUTH_REQUIRED,
    DEVICE_OFFLINE,
    KICKED,
    SESSION_CONFLICT,
    RELAY_UNAVAILABLE,
    PROTOCOL_ERROR,
}

interface RelayTerminalListener {
    fun onStateChanged(state: RelayState)

    fun onAppPayload(payload: JSONObject)

    fun onDiagnostic(event: String, fields: Map<String, Any?> = emptyMap())
}
