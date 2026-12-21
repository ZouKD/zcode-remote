package dev.zcode.remote.terminal

import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject

class V4HandshakeException(message: String) : IllegalArgumentException(message)

data class V4Hello(
    val protocolVersion: Int,
    val clientMode: String,
    val capabilities: Map<String, Any?>,
)

object V4Handshake {
    private const val WIRE_PROTOCOL_VERSION = 3
    private const val CLIENT_MODE_DESKTOP = "desktop-continuous"
    private const val CLIENT_MODE_WEB = "web-remote-replayable"
    private const val DELIVERY_PROFILE_CONTINUOUS = "continuous"
    private const val DELIVERY_PROFILE_REPLAYABLE = "replayable"
    private const val COMPRESSION_NONE = "none"
    private const val COMPRESSION_DEFLATE = "permessage-deflate"

    private val HELLO_REQUIRED_FIELDS = setOf(
        "kind",
        "protocolVersion",
        "connectionId",
        "clientMode",
        "deliveryProfile",
        "serverTime",
        "capabilities",
        "auth",
    )
    private val CAPABILITY_REQUIRED_FIELDS = setOf(
        "nativeDialogs",
        "localTerminal",
        "binaryFrames",
        "compression",
    )
    private val OPTIONAL_BOOLEAN_CAPABILITIES = listOf(
        "workspaceHookReview",
        "independentPlanState",
        "genUiContext",
        "workflowRunDeltas",
        "pluginDiscovery",
        "historyFirst",
        "inputPrediction",
        "residentRowsRange",
    )

    fun buildClientHello(
        hello: JSONObject,
        clientId: String,
        appVersion: String = "unknown",
    ): JSONObject {
        val parsed = parseHello(jsonToRpcValue(hello))
        return buildClientHello(parsed, clientId, appVersion)
    }

    fun buildClientHello(
        hello: V4Hello,
        clientId: String,
        appVersion: String = "unknown",
    ): JSONObject {
        if (hello.protocolVersion != WIRE_PROTOCOL_VERSION) {
            fail("Unsupported V4 protocolVersion: ${hello.protocolVersion}")
        }
        if (hello.clientMode != CLIENT_MODE_DESKTOP && hello.clientMode != CLIENT_MODE_WEB) {
            fail("V4 hello.clientMode is invalid: ${hello.clientMode}")
        }
        val clientHello = OrderedJsonObject()
        clientHello.put("kind", "clientHello")
        clientHello.put("protocolVersion", WIRE_PROTOCOL_VERSION)
        clientHello.put("clientId", clientId)
        clientHello.put(
            "clientKind",
            if (hello.clientMode == CLIENT_MODE_DESKTOP) "desktop" else "web",
        )
        clientHello.put("appVersion", appVersion)
        val capabilities = OrderedJsonObject()
        capabilities.put("workspaceHookReviewUi", true)
        if (hello.capabilities["pluginDiscovery"] == true) {
            capabilities.put("pluginDiscoveryUi", true)
        }
        if (hello.capabilities["historyFirst"] == true) {
            capabilities.put("historyFirst", true)
        }
        if (hello.capabilities["workflowRunDeltas"] == true) {
            capabilities.put("workflowRunDeltas", true)
        }
        clientHello.put("capabilities", capabilities)
        return clientHello
    }

    fun parseHello(raw: RpcValue): V4Hello {
        val root = raw as? RpcValue.Obj ?: fail("V4 hello must be an object")
        val fields = root.fields
        for (key in fields.keys) {
            if (key !in HELLO_REQUIRED_FIELDS) {
                fail("V4 hello has unknown field: $key")
            }
        }
        for (key in HELLO_REQUIRED_FIELDS) {
            if (!fields.containsKey(key)) {
                fail("V4 hello is missing field: $key")
            }
        }
        val kind = requireString(fields["kind"], "kind")
        if (kind != "hello") fail("V4 hello.kind must be \"hello\"")
        val protocolVersion = parseProtocolVersion(fields["protocolVersion"])
        requireString(fields["connectionId"], "connectionId")
        val clientMode = requireString(fields["clientMode"], "clientMode")
        if (clientMode != CLIENT_MODE_DESKTOP && clientMode != CLIENT_MODE_WEB) {
            fail("V4 hello.clientMode is invalid: $clientMode")
        }
        val deliveryProfile = requireString(fields["deliveryProfile"], "deliveryProfile")
        if (
            deliveryProfile != DELIVERY_PROFILE_CONTINUOUS &&
            deliveryProfile != DELIVERY_PROFILE_REPLAYABLE
        ) {
            fail("V4 hello.deliveryProfile is invalid: $deliveryProfile")
        }
        val expectedProfile = if (clientMode == CLIENT_MODE_DESKTOP) {
            DELIVERY_PROFILE_CONTINUOUS
        } else {
            DELIVERY_PROFILE_REPLAYABLE
        }
        if (deliveryProfile != expectedProfile) {
            fail("V4 hello clientMode and deliveryProfile must match")
        }
        requireNumber(fields["serverTime"], "serverTime")
        val capabilities = parseCapabilities(fields["capabilities"])
        parseAuth(fields["auth"])
        return V4Hello(
            protocolVersion = protocolVersion,
            clientMode = clientMode,
            capabilities = capabilities,
        )
    }

    private fun parseProtocolVersion(raw: RpcValue?): Int {
        val number: Long? = when (raw) {
            is RpcValue.IntValue -> raw.value.toLong()
            is RpcValue.LongValue -> raw.value
            is RpcValue.DoubleValue -> doubleToIntegralLong(raw.value)
            else -> null
        }
        val value = number ?: fail("V4 hello.protocolVersion must be a number")
        if (value != WIRE_PROTOCOL_VERSION.toLong()) {
            fail("Unsupported V4 protocolVersion: $value")
        }
        return value.toInt()
    }

    private fun parseCapabilities(raw: RpcValue?): Map<String, Any?> {
        val fields = (raw as? RpcValue.Obj)?.fields
            ?: fail("V4 hello.capabilities must be an object")
        // Bug 修复：shared 的 hostCapabilitiesSchema 为非 strict，未知能力键应忽略剥离，保留宿主新增能力的兼容
        for (key in CAPABILITY_REQUIRED_FIELDS) {
            if (!fields.containsKey(key)) {
                fail("V4 hello.capabilities is missing field: $key")
            }
        }
        val capabilities = LinkedHashMap<String, Any?>()
        capabilities["nativeDialogs"] = requireBoolean(
            fields["nativeDialogs"],
            "capabilities.nativeDialogs",
        )
        capabilities["localTerminal"] = requireBoolean(
            fields["localTerminal"],
            "capabilities.localTerminal",
        )
        capabilities["binaryFrames"] = requireBoolean(
            fields["binaryFrames"],
            "capabilities.binaryFrames",
        )
        val compression = requireString(fields["compression"], "capabilities.compression")
        if (compression != COMPRESSION_NONE && compression != COMPRESSION_DEFLATE) {
            fail("V4 hello.capabilities.compression is invalid: $compression")
        }
        capabilities["compression"] = compression
        for (key in OPTIONAL_BOOLEAN_CAPABILITIES) {
            val value = fields[key] ?: continue
            capabilities[key] = requireBoolean(value, "capabilities.$key")
        }
        return capabilities
    }

    private fun parseAuth(raw: RpcValue?) {
        val fields = (raw as? RpcValue.Obj)?.fields
            ?: fail("V4 hello.auth must be an object")
        // Bug 修复：shared 的 auth schema 为非 strict，未知键应忽略剥离以向前兼容
        val userId = fields["userId"]
        if (userId != null && userId !is RpcValue.Str) {
            fail("V4 hello.auth.userId must be a string")
        }
    }

    private fun requireString(raw: RpcValue?, field: String): String =
        (raw as? RpcValue.Str)?.value ?: fail("V4 hello.$field must be a string")

    private fun requireBoolean(raw: RpcValue?, field: String): Boolean =
        (raw as? RpcValue.Bool)?.value ?: fail("V4 hello.$field must be a boolean")

    private fun requireNumber(raw: RpcValue?, field: String) {
        when (raw) {
            is RpcValue.IntValue, is RpcValue.LongValue -> Unit
            is RpcValue.DoubleValue -> if (!raw.value.isFinite()) {
                fail("V4 hello.$field must be a finite number")
            }
            else -> fail("V4 hello.$field must be a number")
        }
    }

    private fun doubleToIntegralLong(value: Double): Long? {
        if (!value.isFinite()) return null
        if (value != floor(value)) return null
        if (value < Long.MIN_VALUE.toDouble() || value >= Long.MAX_VALUE.toDouble()) return null
        return value.toLong()
    }

    private fun jsonToRpcValue(value: Any?): RpcValue = when (value) {
        null, JSONObject.NULL -> RpcValue.Null
        is RpcValue -> value
        is String -> RpcValue.Str(value)
        is Boolean -> RpcValue.Bool(value)
        is Number -> jsonNumberToRpc(value)
        is JSONObject -> {
            val fields = LinkedHashMap<String, RpcValue>()
            val iterator = value.keys()
            while (iterator.hasNext()) {
                val key = iterator.next()
                val raw = if (value.isNull(key)) JSONObject.NULL else value.opt(key)
                fields[key] = jsonToRpcValue(raw)
            }
            RpcValue.Obj(fields)
        }
        is JSONArray -> {
            val values = ArrayList<RpcValue>()
            for (index in 0 until value.length()) {
                val raw = if (value.isNull(index)) JSONObject.NULL else value.opt(index)
                values.add(jsonToRpcValue(raw))
            }
            RpcValue.Arr(values)
        }
        else -> fail("V4 hello contains unsupported value type: ${value.javaClass.simpleName}")
    }

    private fun jsonNumberToRpc(value: Number): RpcValue = when (value) {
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
        else -> RpcValue.DoubleValue(value.toDouble())
    }

    private fun fail(message: String): Nothing = throw V4HandshakeException(message)
}

private class OrderedJsonObject : JSONObject() {
    private val order = ArrayList<String>()

    override fun put(name: String, value: Boolean): JSONObject = putTracked(name, value)

    override fun put(name: String, value: Int): JSONObject = putTracked(name, value)

    override fun put(name: String, value: Long): JSONObject = putTracked(name, value)

    override fun put(name: String, value: Double): JSONObject = putTracked(name, value)

    override fun put(name: String, value: Any?): JSONObject = putTracked(name, value)

    override fun remove(name: String?): Any? {
        val removed = super.remove(name)
        if (name != null) order.remove(name)
        return removed
    }

    override fun keys(): MutableIterator<String> =
        order.asSequence().filter { has(it) }.toMutableList().iterator()

    override fun toString(): String {
        val builder = StringBuilder("{")
        var first = true
        for (key in order) {
            if (!has(key)) continue
            if (!first) builder.append(',')
            first = false
            builder.append(JSONObject.quote(key))
            builder.append(':')
            appendJsonValue(builder, opt(key))
        }
        builder.append('}')
        return builder.toString()
    }

    private fun putTracked(name: String, value: Any?): JSONObject {
        super.put(name, value)
        if (value == null || value == JSONObject.NULL) {
            order.remove(name)
        } else if (!order.contains(name)) {
            order.add(name)
        }
        return this
    }

    private fun appendJsonValue(builder: StringBuilder, value: Any?) {
        when (value) {
            null, JSONObject.NULL -> builder.append("null")
            is String -> builder.append(JSONObject.quote(value))
            is Boolean -> builder.append(if (value) "true" else "false")
            is Int, is Long -> builder.append(value.toString())
            is JSONObject -> builder.append(value.toString())
            is JSONArray -> builder.append(value.toString())
            else -> builder.append(JSONObject.quote(value.toString()))
        }
    }
}
