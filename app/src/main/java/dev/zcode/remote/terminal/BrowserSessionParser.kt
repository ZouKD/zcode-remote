package dev.zcode.remote.terminal

import java.net.URI
import org.json.JSONObject

object BrowserSessionParser {
    fun parse(
        rawSessionJson: String,
        endpointOrigin: String,
        deviceSid: String,
        deviceMid: String?,
    ): TerminalCredentials? {
        if (rawSessionJson.isBlank()) {
            return null
        }
        val session = runCatching { JSONObject(rawSessionJson) }.getOrNull() ?: return null
        val jwtValue = session.opt("zcodeJwtToken")
        if (jwtValue !is String) {
            return null
        }
        val jwt = jwtValue.trim()
        if (jwt.isEmpty()) {
            return null
        }
        val normalizedOrigin = normalizeOrigin(endpointOrigin) ?: return null
        val sid = deviceSid.trim()
        if (sid.isEmpty()) {
            return null
        }
        val mid = deviceMid?.trim()?.takeIf { it.isNotEmpty() }
        return TerminalCredentials(
            jwt = jwt,
            endpointOrigin = normalizedOrigin,
            deviceSid = sid,
            deviceMid = mid,
        )
    }

    private fun normalizeOrigin(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") {
            return null
        }
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        if (!uri.userInfo.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) {
            return null
        }
        if (!uri.path.isNullOrEmpty() && uri.path != "/") {
            return null
        }
        val defaultPort = if (scheme == "https") 443 else 80
        val port = uri.port
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return if (port == -1 || port == defaultPort) {
            "$scheme://$hostPart"
        } else {
            "$scheme://$hostPart:$port"
        }
    }
}
