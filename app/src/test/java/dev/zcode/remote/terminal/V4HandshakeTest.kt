package dev.zcode.remote.terminal

import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val TS_HELLO_HEX =
    "05c7037b226b696e64223a2268656c6c6f222c2270726f746f636f6c56657273696f6e223a332c22636f6e6e656374696f6e4964223a22636f6e6e2d31222c22636c69656e744d6f6465223a226465736b746f702d636f6e74696e756f7573222c2264656c697665727950726f66696c65223a22636f6e74696e756f7573222c2273657276657254696d65223a313730303030303030303030302c226361706162696c6974696573223a7b226e61746976654469616c6f6773223a747275652c226c6f63616c5465726d696e616c223a747275652c2262696e6172794672616d6573223a66616c73652c22636f6d7072657373696f6e223a226e6f6e65222c22776f726b7370616365486f6f6b526576696577223a747275652c22696e646570656e64656e74506c616e5374617465223a747275652c2267656e5569436f6e74657874223a747275652c22776f726b666c6f7752756e44656c746173223a747275652c22706c7567696e446973636f76657279223a747275652c22686973746f72794669727374223a747275652c22696e70757450726564696374696f6e223a66616c73652c227265736964656e74526f777352616e6765223a747275657d2c2261757468223a7b7d7d"
private const val TS_MINIMAL_HELLO_HEX =
    "059a027b226b696e64223a2268656c6c6f222c2270726f746f636f6c56657273696f6e223a332c22636f6e6e656374696f6e4964223a22636f6e6e2d32222c22636c69656e744d6f6465223a227765622d72656d6f74652d7265706c617961626c65222c2264656c697665727950726f66696c65223a227265706c617961626c65222c2273657276657254696d65223a313730303030303030303030302c226361706162696c6974696573223a7b226e61746976654469616c6f6773223a66616c73652c226c6f63616c5465726d696e616c223a66616c73652c2262696e6172794672616d6573223a66616c73652c22636f6d7072657373696f6e223a227065726d6573736167652d6465666c617465227d2c2261757468223a7b7d7d"

private fun hexToBytes(hex: String): ByteArray =
    hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun rpcValue(value: Any?): RpcValue = when (value) {
    is RpcValue -> value
    null -> RpcValue.Null
    is String -> RpcValue.Str(value)
    is Boolean -> RpcValue.Bool(value)
    is Int -> RpcValue.IntValue(value)
    is Long -> RpcValue.LongValue(value)
    is Double -> RpcValue.DoubleValue(value)
    is Map<*, *> -> RpcValue.Obj(
        value.entries.associateTo(LinkedHashMap()) { entry ->
            entry.key as String to rpcValue(entry.value)
        },
    )
    is List<*> -> RpcValue.Arr(value.map { rpcValue(it) })
    else -> error("unsupported test value: $value")
}

private fun minimalCapabilities(): LinkedHashMap<String, Any?> = linkedMapOf(
    "nativeDialogs" to true,
    "localTerminal" to true,
    "binaryFrames" to false,
    "compression" to "none",
)

private fun helloFields(
    capabilities: Any? = rpcValue(minimalCapabilities()),
    clientMode: Any? = "desktop-continuous",
    deliveryProfile: Any? = "continuous",
    protocolVersion: Any? = 3,
    kind: Any? = "hello",
    connectionId: Any? = "conn-1",
    serverTime: Any? = 1_700_000_000_000L,
    auth: Any? = rpcValue(emptyMap<String, Any?>()),
): LinkedHashMap<String, Any?> = linkedMapOf(
    "kind" to kind,
    "protocolVersion" to protocolVersion,
    "connectionId" to connectionId,
    "clientMode" to clientMode,
    "deliveryProfile" to deliveryProfile,
    "serverTime" to serverTime,
    "capabilities" to capabilities,
    "auth" to auth,
)

private fun parseHelloObject(fields: Map<String, Any?>): RpcValue =
    rpcValue(fields)

private fun helloJsonObject(
    capabilities: Map<String, Any?> = minimalCapabilities(),
    clientMode: String = "desktop-continuous",
    deliveryProfile: String = "continuous",
): JSONObject = JSONObject()
    .put("kind", "hello")
    .put("protocolVersion", 3)
    .put("connectionId", "conn-1")
    .put("clientMode", clientMode)
    .put("deliveryProfile", deliveryProfile)
    .put("serverTime", 1_700_000_000_000L)
    .put("capabilities", JSONObject(capabilities))
    .put("auth", JSONObject())

private fun expectHandshakeFailure(messagePart: String? = null, block: () -> Unit): V4HandshakeException {
    try {
        block()
    } catch (error: V4HandshakeException) {
        if (messagePart != null) {
            assertTrue(
                "expected message to contain '$messagePart' but was '${error.message}'",
                error.message!!.contains(messagePart),
            )
        }
        return error
    }
    fail("expected V4HandshakeException")
    throw AssertionError("unreachable")
}

class V4HandshakeTest {
    @Test
    fun parseHelloAcceptsTsGoldenHostHello() {
        val raw = VqlCodec.deserialize(hexToBytes(TS_HELLO_HEX))
        val hello = V4Handshake.parseHello(raw)
        assertEquals(3, hello.protocolVersion)
        assertEquals("desktop-continuous", hello.clientMode)
        assertEquals(
            setOf(
                "nativeDialogs",
                "localTerminal",
                "binaryFrames",
                "compression",
                "workspaceHookReview",
                "independentPlanState",
                "genUiContext",
                "workflowRunDeltas",
                "pluginDiscovery",
                "historyFirst",
                "inputPrediction",
                "residentRowsRange",
            ),
            hello.capabilities.keys,
        )
        assertEquals(true, hello.capabilities["nativeDialogs"])
        assertEquals(true, hello.capabilities["localTerminal"])
        assertEquals(false, hello.capabilities["binaryFrames"])
        assertEquals("none", hello.capabilities["compression"])
        assertEquals(true, hello.capabilities["workflowRunDeltas"])
        assertEquals(true, hello.capabilities["pluginDiscovery"])
        assertEquals(true, hello.capabilities["historyFirst"])
        assertEquals(false, hello.capabilities["inputPrediction"])
        assertTrue(hello.capabilities["workflowRunDeltas"] is Boolean)
        assertTrue(hello.capabilities["compression"] is String)
    }

    @Test
    fun parseHelloAcceptsMinimalWebReplayableHello() {
        val raw = VqlCodec.deserialize(hexToBytes(TS_MINIMAL_HELLO_HEX))
        val hello = V4Handshake.parseHello(raw)
        assertEquals(3, hello.protocolVersion)
        assertEquals("web-remote-replayable", hello.clientMode)
        assertEquals(
            linkedMapOf(
                "nativeDialogs" to false,
                "localTerminal" to false,
                "binaryFrames" to false,
                "compression" to "permessage-deflate",
            ),
            hello.capabilities,
        )
        assertFalse(hello.capabilities.containsKey("workflowRunDeltas"))
        assertFalse(hello.capabilities.containsKey("pluginDiscovery"))
        assertFalse(hello.capabilities.containsKey("historyFirst"))
    }

    @Test
    fun buildClientHelloDeclarationOrderMatchesTs() {
        val hostCapabilities = minimalCapabilities().apply {
            put("workspaceHookReview", false)
            put("workflowRunDeltas", true)
            put("pluginDiscovery", true)
            put("historyFirst", true)
        }
        val hello = helloJsonObject(capabilities = hostCapabilities)
        val clientHello = V4Handshake.buildClientHello(hello, "cid")

        assertEquals(
            listOf(
                "kind",
                "protocolVersion",
                "clientId",
                "clientKind",
                "appVersion",
                "capabilities",
            ),
            clientHello.keys().asSequence().toList(),
        )
        assertEquals(
            listOf(
                "workspaceHookReviewUi",
                "pluginDiscoveryUi",
                "historyFirst",
                "workflowRunDeltas",
            ),
            clientHello.getJSONObject("capabilities").keys().asSequence().toList(),
        )
        assertEquals(
            """{"kind":"clientHello","protocolVersion":3,"clientId":"cid","clientKind":"desktop","appVersion":"unknown","capabilities":{"workspaceHookReviewUi":true,"pluginDiscoveryUi":true,"historyFirst":true,"workflowRunDeltas":true}}""",
            clientHello.toString(),
        )
        assertEquals(
            listOf(
                "workspaceHookReviewUi",
                "pluginDiscoveryUi",
                "historyFirst",
                "workflowRunDeltas",
            ),
            clientHello.getJSONObject("capabilities").keys().asSequence().toList(),
        )
        assertEquals(true, clientHello.getJSONObject("capabilities").getBoolean("workspaceHookReviewUi"))
    }

    @Test
    fun buildClientHelloOmitsUndeclaredOptionalCapabilities() {
        val hello = helloJsonObject(capabilities = minimalCapabilities())
        val clientHello = V4Handshake.buildClientHello(hello, "cid")

        assertEquals(
            setOf("workspaceHookReviewUi"),
            clientHello.getJSONObject("capabilities").keys().asSequence().toSet(),
        )
        assertEquals(
            """{"kind":"clientHello","protocolVersion":3,"clientId":"cid","clientKind":"desktop","appVersion":"unknown","capabilities":{"workspaceHookReviewUi":true}}""",
            clientHello.toString(),
        )

        val explicitFalse = minimalCapabilities().apply {
            put("workflowRunDeltas", false)
            put("pluginDiscovery", false)
            put("historyFirst", false)
        }
        assertEquals(
            setOf("workspaceHookReviewUi"),
            V4Handshake.buildClientHello(helloJsonObject(capabilities = explicitFalse), "cid")
                .getJSONObject("capabilities")
                .keys()
                .asSequence()
                .toSet(),
        )
    }

    @Test
    fun buildClientHelloIncludesOnlyHostTrueOptionalCapabilities() {
        val workflowOnly = minimalCapabilities().apply { put("workflowRunDeltas", true) }
        assertEquals(
            listOf("workspaceHookReviewUi", "workflowRunDeltas"),
            V4Handshake.buildClientHello(helloJsonObject(capabilities = workflowOnly), "cid")
                .getJSONObject("capabilities")
                .keys()
                .asSequence()
                .toList(),
        )

        val discoveryOnly = minimalCapabilities().apply {
            put("pluginDiscovery", true)
            put("historyFirst", true)
            put("workflowRunDeltas", false)
        }
        val clientHello = V4Handshake.buildClientHello(helloJsonObject(capabilities = discoveryOnly), "cid")
        assertEquals(
            listOf("workspaceHookReviewUi", "pluginDiscoveryUi", "historyFirst"),
            clientHello.getJSONObject("capabilities").keys().asSequence().toList(),
        )
        assertFalse(clientHello.getJSONObject("capabilities").has("workflowRunDeltas"))
    }

    @Test
    fun buildClientHelloMapsClientKindAndAppVersionForWebMode() {
        val hello = helloJsonObject(
            capabilities = minimalCapabilities(),
            clientMode = "web-remote-replayable",
            deliveryProfile = "replayable",
        )
        val clientHello = V4Handshake.buildClientHello(hello, "web-client", "1.2.3")
        assertEquals("web", clientHello.getString("clientKind"))
        assertEquals("1.2.3", clientHello.getString("appVersion"))
        assertEquals(
            """{"kind":"clientHello","protocolVersion":3,"clientId":"web-client","clientKind":"web","appVersion":"1.2.3","capabilities":{"workspaceHookReviewUi":true}}""",
            clientHello.toString(),
        )
    }

    @Test
    fun buildClientHelloAcceptsMinimalHostHelloJsonWithWorkflowRunDeltas() {
        val hello = helloJsonObject(
            capabilities = linkedMapOf(
                "nativeDialogs" to false,
                "localTerminal" to false,
                "binaryFrames" to false,
                "compression" to "none",
                "workflowRunDeltas" to true,
            ),
            clientMode = "web-remote-replayable",
            deliveryProfile = "replayable",
        )
        val clientHello = V4Handshake.buildClientHello(hello, "cid")
        assertEquals("web", clientHello.getString("clientKind"))
        assertEquals(
            listOf("workspaceHookReviewUi", "workflowRunDeltas"),
            clientHello.getJSONObject("capabilities").keys().asSequence().toList(),
        )
        assertEquals(
            """{"kind":"clientHello","protocolVersion":3,"clientId":"cid","clientKind":"web","appVersion":"unknown","capabilities":{"workspaceHookReviewUi":true,"workflowRunDeltas":true}}""",
            clientHello.toString(),
        )
    }

    @Test
    fun buildClientHelloRejectsIncompleteHostHelloJson() {
        val partial = JSONObject("""{"capabilities":{"workflowRunDeltas":true}}""")
        expectHandshakeFailure("kind") {
            V4Handshake.buildClientHello(partial, "cid")
        }
        val missingClientMode = helloJsonObject().apply { remove("clientMode") }
        expectHandshakeFailure("clientMode") {
            V4Handshake.buildClientHello(missingClientMode, "cid")
        }
        val missingProfile = helloJsonObject().apply { remove("deliveryProfile") }
        expectHandshakeFailure("deliveryProfile") {
            V4Handshake.buildClientHello(missingProfile, "cid")
        }
        val missingRequiredCapabilities = helloJsonObject(
            capabilities = linkedMapOf("workflowRunDeltas" to true),
        )
        expectHandshakeFailure("nativeDialogs") {
            V4Handshake.buildClientHello(missingRequiredCapabilities, "cid")
        }
        val missingAuth = helloJsonObject().apply { remove("auth") }
        expectHandshakeFailure("auth") {
            V4Handshake.buildClientHello(missingAuth, "cid")
        }
    }

    @Test
    fun buildClientHelloV4HelloOverloadMatchesJsonObjectVersion() {
        val raw = VqlCodec.deserialize(hexToBytes(TS_HELLO_HEX))
        val parsed = V4Handshake.parseHello(raw)
        val helloJson = helloJsonObject(
            capabilities = linkedMapOf(
                "nativeDialogs" to true,
                "localTerminal" to true,
                "binaryFrames" to false,
                "compression" to "none",
                "workspaceHookReview" to true,
                "independentPlanState" to true,
                "genUiContext" to true,
                "workflowRunDeltas" to true,
                "pluginDiscovery" to true,
                "historyFirst" to true,
                "inputPrediction" to false,
                "residentRowsRange" to true,
            ),
        )
        assertEquals(
            V4Handshake.buildClientHello(helloJson, "cid", "app").toString(),
            V4Handshake.buildClientHello(parsed, "cid", "app").toString(),
        )
    }

    @Test
    fun parseHelloRejectsMissingFieldsIncludingCapabilities() {
        val fields = helloFields()
        for (key in listOf(
            "kind",
            "protocolVersion",
            "connectionId",
            "clientMode",
            "deliveryProfile",
            "serverTime",
            "capabilities",
            "auth",
        )) {
            val missing = LinkedHashMap(fields)
            missing.remove(key)
            expectHandshakeFailure(key) {
                V4Handshake.parseHello(parseHelloObject(missing))
            }
        }

        for (key in listOf("nativeDialogs", "localTerminal", "binaryFrames", "compression")) {
            val missingCapability = minimalCapabilities()
            missingCapability.remove(key)
            expectHandshakeFailure(key) {
                V4Handshake.parseHello(
                    rpcValue(helloFields(capabilities = rpcValue(missingCapability))),
                )
            }
        }
        expectHandshakeFailure("capabilities") {
            V4Handshake.parseHello(rpcValue(helloFields(capabilities = "not-object")))
        }
        expectHandshakeFailure("auth") {
            V4Handshake.parseHello(rpcValue(helloFields(auth = RpcValue.Null)))
        }
    }

    @Test
    fun parseHelloRejectsUnknownTopLevelKeys() {
        val extraTopLevel = helloFields().apply { put("extra", true) }
        expectHandshakeFailure("extra") {
            V4Handshake.parseHello(parseHelloObject(extraTopLevel))
        }
    }

    @Test
    fun parseHelloIgnoresUnknownCapabilityAndAuthKeys() {
        val extraCapability = minimalCapabilities().apply { put("futureCapability", true) }
        val parsed = V4Handshake.parseHello(
            rpcValue(helloFields(capabilities = rpcValue(extraCapability))),
        )
        assertEquals(
            setOf("nativeDialogs", "localTerminal", "binaryFrames", "compression"),
            parsed.capabilities.keys,
        )
        assertFalse(parsed.capabilities.containsKey("futureCapability"))

        val extraAuth = rpcValue(linkedMapOf("userId" to "u1", "futureAuth" to "x"))
        val withAuth = V4Handshake.parseHello(rpcValue(helloFields(auth = extraAuth)))
        assertEquals(parsed.capabilities, withAuth.capabilities)

        val hostHello = helloJsonObject(
            capabilities = minimalCapabilities().apply { put("futureCapability", true) },
        ).put("auth", JSONObject().put("userId", "u1").put("futureAuth", "x"))
        val clientHello = V4Handshake.buildClientHello(hostHello, "cid")
        assertEquals(
            setOf("workspaceHookReviewUi"),
            clientHello.getJSONObject("capabilities").keys().asSequence().toSet(),
        )
        assertFalse(clientHello.getJSONObject("capabilities").has("futureCapability"))
        assertFalse(clientHello.has("futureAuth"))
        assertEquals(
            """{"kind":"clientHello","protocolVersion":3,"clientId":"cid","clientKind":"desktop","appVersion":"unknown","capabilities":{"workspaceHookReviewUi":true}}""",
            clientHello.toString(),
        )
    }

    @Test
    fun parseHelloRejectsWrongProtocolVersionAndWrongTypes() {
        expectHandshakeFailure("protocolVersion") {
            V4Handshake.parseHello(rpcValue(helloFields(protocolVersion = 2)))
        }
        expectHandshakeFailure("protocolVersion") {
            V4Handshake.parseHello(rpcValue(helloFields(protocolVersion = "3")))
        }
        expectHandshakeFailure("kind") {
            V4Handshake.parseHello(rpcValue(helloFields(kind = "clientHello")))
        }
        expectHandshakeFailure("clientMode") {
            V4Handshake.parseHello(rpcValue(helloFields(clientMode = "mobile")))
        }
        expectHandshakeFailure("deliveryProfile") {
            V4Handshake.parseHello(rpcValue(helloFields(deliveryProfile = "unknown")))
        }
        expectHandshakeFailure("match") {
            V4Handshake.parseHello(
                rpcValue(
                    helloFields(
                        clientMode = "desktop-continuous",
                        deliveryProfile = "replayable",
                    ),
                ),
            )
        }
        expectHandshakeFailure("serverTime") {
            V4Handshake.parseHello(rpcValue(helloFields(serverTime = "now")))
        }
        expectHandshakeFailure("connectionId") {
            V4Handshake.parseHello(rpcValue(helloFields(connectionId = 1)))
        }
        expectHandshakeFailure("nativeDialogs") {
            val caps = minimalCapabilities().apply { put("nativeDialogs", "true") }
            V4Handshake.parseHello(rpcValue(helloFields(capabilities = rpcValue(caps))))
        }
        expectHandshakeFailure("compression") {
            val caps = minimalCapabilities().apply { put("compression", "gzip") }
            V4Handshake.parseHello(rpcValue(helloFields(capabilities = rpcValue(caps))))
        }
        expectHandshakeFailure("compression") {
            val caps = minimalCapabilities().apply { put("compression", true) }
            V4Handshake.parseHello(rpcValue(helloFields(capabilities = rpcValue(caps))))
        }
        expectHandshakeFailure("workflowRunDeltas") {
            val caps = minimalCapabilities().apply { put("workflowRunDeltas", "true") }
            V4Handshake.parseHello(rpcValue(helloFields(capabilities = rpcValue(caps))))
        }
        expectHandshakeFailure("workflowRunDeltas") {
            val caps = minimalCapabilities().apply { put("workflowRunDeltas", RpcValue.Null) }
            V4Handshake.parseHello(rpcValue(helloFields(capabilities = rpcValue(caps))))
        }
        expectHandshakeFailure("auth") {
            V4Handshake.parseHello(
                rpcValue(helloFields(auth = rpcValue(linkedMapOf("userId" to 7)))),
            )
        }
        expectHandshakeFailure() {
            V4Handshake.parseHello(RpcValue.Str("{}"))
        }
        expectHandshakeFailure() {
            V4Handshake.parseHello(RpcValue.Arr(emptyList()))
        }
        expectHandshakeFailure() {
            V4Handshake.parseHello(RpcValue.Undefined)
        }
    }

    @Test
    fun buildClientHelloValidatesHostHelloJson() {
        val missingCapabilities = helloJsonObject().apply { remove("capabilities") }
        expectHandshakeFailure("capabilities") {
            V4Handshake.buildClientHello(missingCapabilities, "cid")
        }
        val wrongVersion = helloJsonObject().put("protocolVersion", 2)
        expectHandshakeFailure("protocolVersion") {
            V4Handshake.buildClientHello(wrongVersion, "cid")
        }
        val unknownKey = helloJsonObject().put("unknownKey", true)
        expectHandshakeFailure("unknownKey") {
            V4Handshake.buildClientHello(unknownKey, "cid")
        }
        val wrongType = helloJsonObject(
            capabilities = linkedMapOf(
                "nativeDialogs" to "true",
                "localTerminal" to true,
                "binaryFrames" to false,
                "compression" to "none",
            ),
        )
        expectHandshakeFailure("nativeDialogs") {
            V4Handshake.buildClientHello(wrongType, "cid")
        }
        val mismatchedProfile = helloJsonObject(deliveryProfile = "replayable")
        expectHandshakeFailure("match") {
            V4Handshake.buildClientHello(mismatchedProfile, "cid")
        }
    }
}
