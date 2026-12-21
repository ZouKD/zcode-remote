package dev.zcode.remote.terminal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPayloadCodecTest {
    private fun parse(raw: String): InboundAppPayload? = AppPayloadCodec.parseInbound(JSONObject(raw))

    @Test
    fun parsesBootstrapResponseWithOptionalFields() {
        val payload = parse(
            """
            {
              "zcode_type": "bootstrap-response",
              "requestId": "req-1",
              "success": true,
              "result": {
                "windowControlSessionId": "wc-1",
                "desktopAppVersion": "4.2.1",
                "workspaces": [
                  {
                    "workspacePath": "/home/user/proj",
                    "workspaceIdentity": "ssh://host/proj",
                    "remoteSessionId": "rs-1",
                    "label": "proj",
                    "workspacePurpose": "project",
                    "kind": "remote",
                    "connectionState": "connected",
                    "lastConnectionError": "ignored"
                  },
                  {
                    "workspacePath": "/tmp/local",
                    "label": "local",
                    "kind": "local"
                  }
                ],
                "initialViewState": {
                  "activeWorkspaceKey": "/tmp/local",
                  "updatedAt": 1000
                },
                "mobileViewState": {
                  "activeWorkspaceKey": "/home/user/proj",
                  "activeTaskId": "task-1",
                  "updatedAt": 1700000000000
                },
                "mobileTaskViewEpoch": "epoch-1"
              }
            }
            """.trimIndent(),
        )

        val bootstrap = payload as? InboundAppPayload.Bootstrap
        val result = bootstrap?.result
        assertEquals("wc-1", result?.windowControlSessionId)
        assertEquals("4.2.1", result?.desktopAppVersion)
        assertEquals("epoch-1", result?.mobileTaskViewEpoch)
        assertEquals(
            MobileViewState(
                activeWorkspaceKey = "/home/user/proj",
                activeTaskId = "task-1",
                updatedAt = 1700000000000L,
            ),
            result?.mobileViewState,
        )
        assertEquals(2, result?.workspaces?.size)
        assertEquals(
            WorkspaceTarget(
                workspacePath = "/home/user/proj",
                workspaceIdentity = "ssh://host/proj",
                remoteSessionId = "rs-1",
                label = "proj",
                kind = "remote",
                connectionState = "connected",
            ),
            result?.workspaces?.get(0),
        )
        assertEquals(
            WorkspaceTarget(
                workspacePath = "/tmp/local",
                workspaceIdentity = null,
                remoteSessionId = null,
                label = "local",
                kind = "local",
                connectionState = null,
            ),
            result?.workspaces?.get(1),
        )
    }

    @Test
    fun bootstrapResponseAllowsMissingOptionalFields() {
        val payload = parse(
            """
            {
              "zcode_type": "bootstrap-response",
              "requestId": "req-2",
              "success": true,
              "result": {
                "windowControlSessionId": "wc-2",
                "workspaces": []
              }
            }
            """.trimIndent(),
        )

        val result = (payload as? InboundAppPayload.Bootstrap)?.result
        assertEquals("wc-2", result?.windowControlSessionId)
        assertNull(result?.desktopAppVersion)
        assertNull(result?.mobileViewState)
        assertNull(result?.mobileTaskViewEpoch)
        assertEquals(emptyList<WorkspaceTarget>(), result?.workspaces)
    }

    @Test
    fun bootstrapResponseRejectsMissingOrInvalidFields() {
        val invalidPayloads = listOf(
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":"bad"}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":null}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":false,"result":{"windowControlSessionId":"wc","workspaces":[]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","result":{"windowControlSessionId":"wc","workspaces":[]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":"true","result":{"windowControlSessionId":"wc","workspaces":[]}}""",
            """{"zcode_type":"bootstrap-response","success":true,"result":{"windowControlSessionId":"wc","workspaces":[]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"   ","success":true,"result":{"windowControlSessionId":"wc","workspaces":[]}}""",
            """{"zcode_type":"bootstrap-response","requestId":7,"success":true,"result":{"windowControlSessionId":"wc","workspaces":[]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"workspaces":[]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"","workspaces":[]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc"}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":"bad"}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":[{"workspacePath":"/p","label":"p"}]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":[{"workspacePath":"/p","label":"p","kind":"ssh"}]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":[{"workspacePath":"/p","label":"p","kind":"local","connectionState":"online"}]}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":[],"mobileViewState":{"updatedAt":"100"}}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":[],"mobileViewState":{"activeTaskId":"t","updatedAt":1.5}}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":[],"initialViewState":"bad"}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":[],"mobileTaskViewEpoch":"bad id"}}""",
            """{"zcode_type":"bootstrap-response","requestId":"r","success":true,"result":{"windowControlSessionId":"wc","workspaces":[],"desktopAppVersion":3}}""",
        )

        invalidPayloads.forEach { raw ->
            assertNull("expected null for $raw", parse(raw))
        }
    }

    @Test
    fun parsesWorkspaceListResponseWithActiveWorkspace() {
        val payload = parse(
            """
            {
              "zcode_type": "workspace-list-response",
              "requestId": "req-wl",
              "success": true,
              "result": {
                "workspaces": [
                  {
                    "workspacePath": "/workspace/a",
                    "workspaceIdentity": "identity-a",
                    "label": "a",
                    "kind": "remote",
                    "connectionState": "reconnecting"
                  }
                ],
                "activeWorkspaceKey": "identity-a",
                "activeTaskId": "task-a"
              }
            }
            """.trimIndent(),
        )

        val result = (payload as? InboundAppPayload.WorkspaceList)?.result
        assertEquals("identity-a", result?.activeWorkspaceKey)
        assertEquals("task-a", result?.activeTaskId)
        assertEquals(1, result?.workspaces?.size)
        assertEquals("/workspace/a", result?.workspaces?.first()?.workspacePath)
        assertEquals("identity-a", result?.workspaces?.first()?.workspaceIdentity)
        assertEquals("reconnecting", result?.workspaces?.first()?.connectionState)

        val withoutActive = parse(
            """
            {
              "zcode_type": "workspace-list-response",
              "requestId": "req-wl2",
              "success": true,
              "result": {"workspaces": []}
            }
            """.trimIndent(),
        )
        val emptyResult = (withoutActive as? InboundAppPayload.WorkspaceList)?.result
        assertNull(emptyResult?.activeWorkspaceKey)
        assertNull(emptyResult?.activeTaskId)
        assertEquals(emptyList<WorkspaceTarget>(), emptyResult?.workspaces)
    }

    @Test
    fun workspaceListResponseRejectsInvalidPayload() {
        val invalidPayloads = listOf(
            """{"zcode_type":"workspace-list-response","requestId":"r","success":true}""",
            """{"zcode_type":"workspace-list-response","requestId":"r","success":false,"result":{"workspaces":[]}}""",
            """{"zcode_type":"workspace-list-response","success":true,"result":{"workspaces":[]}}""",
            """{"zcode_type":"workspace-list-response","requestId":"r","success":true,"result":{"workspaces":{}}}""",
            """{"zcode_type":"workspace-list-response","requestId":"r","success":true,"result":{"workspaces":[],"activeWorkspaceKey":12}}""",
            """{"zcode_type":"workspace-list-response","requestId":"r","success":true,"result":{"workspaces":[],"activeTaskId":"  "}}""",
            """{"zcode_type":"workspace-list-response","requestId":"r","success":true,"result":{"workspaces":[{"workspacePath":"/p","kind":"local"}]}}""",
        )

        invalidPayloads.forEach { raw ->
            assertNull("expected null for $raw", parse(raw))
        }
    }

    @Test
    fun parsesBridgeReadyFromBridgeAndTopLevelFields() {
        val payload = parse(
            """
            {
              "zcode_type": "workspace-bridge-ready",
              "requestId": "req-bridge",
              "bridgeSessionId": "top-session",
              "bridgeGeneration": 7,
              "recoveryId": "recovery-7",
              "bridge": {
                "terminalOwnerId": "owner-1",
                "bridgeSessionId": "bridge-session",
                "bridgeGeneration": 7,
                "recoveryId": "recovery-7",
                "bridgeToken": "bridge-token-1",
                "kind": "remote",
                "workspaceKey": "remote-key",
                "workspacePath": "/remote/path",
                "workspaceIdentity": "ssh://remote/path",
                "remoteSessionId": "rs-1",
                "initialTaskId": "task-9",
                "capabilities": {"windowProjectDirectory": true}
              }
            }
            """.trimIndent(),
        )

        val ready = (payload as? InboundAppPayload.BridgeReady)?.ready
        assertEquals(
            BridgeReady(
                requestId = "req-bridge",
                bridgeSessionId = "bridge-session",
                bridgeGeneration = 7,
                recoveryId = "recovery-7",
                bridgeToken = "bridge-token-1",
                workspaceKey = "remote-key",
                workspacePath = "/remote/path",
                workspaceIdentity = "ssh://remote/path",
            ),
            ready,
        )

        val localPayload = parse(
            """
            {
              "zcode_type": "workspace-bridge-ready",
              "requestId": "req-local",
              "bridgeSessionId": "local-bridge",
              "bridge": {
                "bridgeSessionId": "local-bridge",
                "kind": "local",
                "workspaceKey": "/tmp/ws",
                "workspacePath": "/tmp/ws"
              }
            }
            """.trimIndent(),
        )
        val localReady = (localPayload as? InboundAppPayload.BridgeReady)?.ready
        assertEquals("local-bridge", localReady?.bridgeSessionId)
        assertEquals("", localReady?.bridgeToken)
        assertNull(localReady?.bridgeGeneration)
        assertNull(localReady?.recoveryId)
        assertNull(localReady?.workspaceIdentity)
    }

    @Test
    fun bridgeReadyRejectsInvalidPayload() {
        val baseBridge =
            """"bridgeSessionId":"b","kind":"local","workspaceKey":"k","workspacePath":"/p""""
        val invalidPayloads = listOf(
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b"}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":"bad"}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":null}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridge":{"kind":"local","workspaceKey":"k","workspacePath":"/p"}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"bad id","bridge":{$baseBridge}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridgeGeneration":-1,"bridge":{$baseBridge}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","recoveryId":"bad id","bridge":{$baseBridge}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":{"bridgeSessionId":"b","kind":"ssh","workspaceKey":"k","workspacePath":"/p"}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":{"bridgeSessionId":"b","kind":"local","workspaceKey":"","workspacePath":"/p"}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":{"bridgeSessionId":"b","kind":"local","workspaceKey":"k"}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":{"bridgeSessionId":"b","kind":"remote","workspaceKey":"k","workspacePath":"/p","remoteSessionId":"rs"}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":{"bridgeSessionId":"b","kind":"remote","workspaceKey":"k","workspacePath":"/p","workspaceIdentity":"id"}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":{"bridgeSessionId":"b","kind":"local","workspaceKey":"k","workspacePath":"/p","bridgeToken":42}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":{"bridgeSessionId":"b","kind":"remote","workspaceKey":"k","workspacePath":"/p","workspaceIdentity":"id","remoteSessionId":"rs","capabilities":{"windowProjectDirectory":false}}}""",
            """{"zcode_type":"workspace-bridge-ready","bridgeSessionId":"b","bridge":{$baseBridge}}""",
            """{"zcode_type":"workspace-bridge-ready","requestId":"r","bridgeSessionId":"b","bridge":{"bridgeSessionId":"b","kind":"local","workspaceKey":"k","workspacePath":"/p","terminalOwnerId":"bad owner"}}""",
        )

        invalidPayloads.forEach { raw ->
            assertNull("expected null for $raw", parse(raw))
        }
    }

    @Test
    fun parsesBridgeError() {
        val payload = parse(
            """
            {
              "zcode_type": "workspace-bridge-error",
              "requestId": "req-err",
              "bridgeSessionId": "bridge-1",
              "bridgeGeneration": 2,
              "recoveryId": "recovery-1",
              "reason": "workspace-closed",
              "error": "workspace closed"
            }
            """.trimIndent(),
        )

        assertEquals(
            InboundAppPayload.BridgeError(
                requestId = "req-err",
                reason = "workspace-closed",
                error = "workspace closed",
                bridgeSessionId = "bridge-1",
                bridgeGeneration = 2,
                recoveryId = "recovery-1",
            ),
            payload,
        )

        val minimal = parse(
            """
            {
              "zcode_type": "workspace-bridge-error",
              "requestId": "req-min",
              "reason": "unexpected-error",
              "error": ""
            }
            """.trimIndent(),
        )
        assertEquals(
            InboundAppPayload.BridgeError("req-min", "unexpected-error", ""),
            minimal,
        )
    }

    @Test
    fun bridgeErrorRejectsInvalidPayload() {
        val invalidPayloads = listOf(
            """{"zcode_type":"workspace-bridge-error","reason":"unexpected-error","error":"x"}""",
            """{"zcode_type":"workspace-bridge-error","requestId":" ","reason":"unexpected-error","error":"x"}""",
            """{"zcode_type":"workspace-bridge-error","requestId":"r","reason":"unknown","error":"x"}""",
            """{"zcode_type":"workspace-bridge-error","requestId":"r","reason":"unexpected-error"}""",
            """{"zcode_type":"workspace-bridge-error","requestId":"r","reason":"unexpected-error","error":7}""",
            """{"zcode_type":"workspace-bridge-error","requestId":"r","reason":"unexpected-error","error":"x","bridgeGeneration":-1}""",
            """{"zcode_type":"workspace-bridge-error","requestId":"r","reason":"unexpected-error","error":"x","recoveryId":"bad id"}""",
        )

        invalidPayloads.forEach { raw ->
            assertNull("expected null for $raw", parse(raw))
        }
    }

    @Test
    fun parsesBridgeDegraded() {
        val payload = parse(
            """
            {
              "zcode_type": "bridge-degraded",
              "bridgeSessionId": "bridge-1",
              "bridgeGeneration": 2,
              "recoveryId": "recovery-1",
              "reason": "rpc-transport-fault",
              "seq": 3,
              "expectedSeq": 4,
              "droppedCount": 1
            }
            """.trimIndent(),
        )

        assertEquals(
            InboundAppPayload.BridgeDegraded(
                bridgeSessionId = "bridge-1",
                reason = "rpc-transport-fault",
            ),
            payload,
        )

        assertEquals(
            InboundAppPayload.BridgeDegraded("bridge-2", "terminal-owner-ended"),
            parse(
                """{"zcode_type":"bridge-degraded","bridgeSessionId":"bridge-2","reason":"terminal-owner-ended"}""",
            ),
        )
    }

    @Test
    fun bridgeDegradedRejectsInvalidPayload() {
        val invalidPayloads = listOf(
            """{"zcode_type":"bridge-degraded","reason":"rpc-transport-fault"}""",
            """{"zcode_type":"bridge-degraded","bridgeSessionId":"","reason":"rpc-transport-fault"}""",
            """{"zcode_type":"bridge-degraded","bridgeSessionId":"b","reason":"unknown"}""",
            """{"zcode_type":"bridge-degraded","bridgeSessionId":"b","reason":"rpc-transport-fault","bridgeGeneration":-1}""",
            """{"zcode_type":"bridge-degraded","bridgeSessionId":"b","reason":"rpc-transport-fault","recoveryId":"bad id"}""",
            """{"zcode_type":"bridge-degraded","bridgeSessionId":"b","reason":"rpc-transport-fault","seq":"3"}""",
            """{"zcode_type":"bridge-degraded","bridgeSessionId":"b","reason":"rpc-transport-fault","droppedCount":-1}""",
        )

        invalidPayloads.forEach { raw ->
            assertNull("expected null for $raw", parse(raw))
        }
    }

    @Test
    fun passesThroughRpcFramesAsJsonObject() {
        val frame = JSONObject(
            """
            {
              "zcode_type": "rpc-frame",
              "bridgeSessionId": "bridge-1",
              "seq": 1,
              "messageSeq": 1,
              "fragmentIndex": 0,
              "fragmentCount": 1,
              "messageBytes": 4,
              "checksum": {"algorithm": "crc32", "value": "deadbeef"},
              "dataBase64": "QUJDRA=="
            }
            """.trimIndent(),
        )
        val frameResult = AppPayloadCodec.parseInbound(frame)
        assertTrue(frameResult is InboundAppPayload.RpcFrame)
        assertSame(frame, (frameResult as InboundAppPayload.RpcFrame).payload)

        val ack = JSONObject(
            """
            {
              "zcode_type": "rpc-frame-ack",
              "bridgeSessionId": "bridge-1",
              "bridgeGeneration": 2,
              "ackMessageSeq": 3
            }
            """.trimIndent(),
        )
        val ackResult = AppPayloadCodec.parseInbound(ack)
        assertTrue(ackResult is InboundAppPayload.RpcFrame)
        assertSame(ack, (ackResult as InboundAppPayload.RpcFrame).payload)
    }

    @Test
    fun recognizedUnmodeledPayloadsBecomeRawAndUnknownTypesReturnNull() {
        val listUpdated = JSONObject(
            """{"zcode_type":"workspace-list-updated","result":{"workspaces":[]}}""",
        )
        val rawResult = AppPayloadCodec.parseInbound(listUpdated)
        assertTrue(rawResult is InboundAppPayload.Raw)
        assertSame(listUpdated, (rawResult as InboundAppPayload.Raw).payload)

        assertTrue(
            AppPayloadCodec.parseInbound(JSONObject("""{"zcode_type":"mobile-diagnostic"}"""))
                is InboundAppPayload.Raw,
        )
        assertTrue(
            AppPayloadCodec.parseInbound(JSONObject("""{"zcode_type":"app-error"}"""))
                is InboundAppPayload.Raw,
        )

        val unknownPayloads = listOf(
            """{"zcode_type":"not-a-real-type"}""",
            """{"zcode_type":""}""",
            """{"zcode_type":123}""",
            """{"zcode_type":null}""",
            """{"requestId":"r"}""",
            """{}""",
        )
        unknownPayloads.forEach { raw ->
            assertNull("expected null for $raw", parse(raw))
        }

        assertNull(
            parse("""{"zcode_type":"bootstrap-response","requestId":"r","success":true}"""),
        )
    }

    @Test
    fun encodeBootstrapRequestWritesExactFields() {
        val requestId = "android-bootstrap-1234"
        val terminalClientSessionId = "android-terminal-session-1"
        val encoded = AppPayloadCodec.encodeBootstrapRequest(requestId, terminalClientSessionId)

        assertEquals("bootstrap-request", encoded.getString("zcode_type"))
        assertEquals(requestId, encoded.getString("requestId"))
        assertEquals(terminalClientSessionId, encoded.getString("terminalClientSessionId"))
        assertEquals(
            setOf("zcode_type", "requestId", "terminalClientSessionId"),
            encoded.keys().asSequence().toSet(),
        )
    }

    @Test
    fun encodeWorkspaceListRequestWritesExactFields() {
        val requestId = "android-workspace-list-abcdef"
        val encoded = AppPayloadCodec.encodeWorkspaceListRequest(requestId)

        assertEquals("workspace-list-request", encoded.getString("zcode_type"))
        assertEquals(requestId, encoded.getString("requestId"))
        assertEquals(
            setOf("zcode_type", "requestId"),
            encoded.keys().asSequence().toSet(),
        )
    }

    @Test
    fun encodeBridgeOpenMatchesIdentityAndOptionalFields() {
        val request = BridgeOpenCommand(
            requestId = "android-bridge-open-1",
            terminalClientSessionId = "android-terminal-session-1",
            bridgeSessionId = "android-bridge-1",
            bridgeGeneration = 3,
            recoveryId = "android-recovery-1",
            workspaceKey = "identity-workspace",
            taskId = "task-1",
        )
        val encoded = AppPayloadCodec.encodeBridgeOpen(request)

        assertEquals("workspace-bridge-open", encoded.getString("zcode_type"))
        assertEquals("android-bridge-open-1", encoded.getString("requestId"))
        assertEquals("android-terminal-session-1", encoded.getString("terminalClientSessionId"))
        assertEquals("android-bridge-1", encoded.getString("bridgeSessionId"))
        assertEquals(3, encoded.getInt("bridgeGeneration"))
        assertEquals("android-recovery-1", encoded.getString("recoveryId"))
        assertEquals("identity-workspace", encoded.getString("workspaceKey"))
        assertEquals("task-1", encoded.getString("taskId"))
        assertEquals(
            setOf(
                "zcode_type",
                "requestId",
                "terminalClientSessionId",
                "bridgeSessionId",
                "bridgeGeneration",
                "recoveryId",
                "workspaceKey",
                "taskId",
            ),
            encoded.keys().asSequence().toSet(),
        )

        val minimal = AppPayloadCodec.encodeBridgeOpen(
            BridgeOpenCommand(
                requestId = "req-min",
                terminalClientSessionId = "client-min",
                bridgeSessionId = "bridge-min",
                workspaceKey = "/tmp/ws",
            ),
        )
        assertEquals("workspace-bridge-open", minimal.getString("zcode_type"))
        assertEquals("client-min", minimal.getString("terminalClientSessionId"))
        assertEquals("bridge-min", minimal.getString("bridgeSessionId"))
        assertEquals("/tmp/ws", minimal.getString("workspaceKey"))
        assertEquals(
            setOf(
                "zcode_type",
                "requestId",
                "terminalClientSessionId",
                "bridgeSessionId",
                "workspaceKey",
            ),
            minimal.keys().asSequence().toSet(),
        )

        val fileTree = AppPayloadCodec.encodeBridgeOpen(
            BridgeOpenCommand(
                requestId = "req-tree",
                terminalClientSessionId = "client-min",
                bridgeSessionId = "bridge-tree",
                workspaceKey = "/tmp/ws",
                taskHostId = "host-1",
                fileTreeTaskId = "task-tree",
            ),
        )
        assertEquals("host-1", fileTree.getString("taskHostId"))
        assertEquals("task-tree", fileTree.getString("fileTreeTaskId"))
        assertFalse(fileTree.has("taskId"))
    }

    @Test
    fun encodeBridgeOpenRejectsInvalidIdentityOrTaskCombination() {
        val invalidCommands = listOf(
            BridgeOpenCommand(
                requestId = " ",
                terminalClientSessionId = "client-1",
                bridgeSessionId = "bridge-1",
                workspaceKey = "/ws",
            ),
            BridgeOpenCommand(
                requestId = "req",
                terminalClientSessionId = "bad id",
                bridgeSessionId = "bridge-1",
                workspaceKey = "/ws",
            ),
            BridgeOpenCommand(
                requestId = "req",
                terminalClientSessionId = "client-1",
                bridgeSessionId = "bad id",
                workspaceKey = "/ws",
            ),
            BridgeOpenCommand(
                requestId = "req",
                terminalClientSessionId = "client-1",
                bridgeSessionId = "bridge-1",
                workspaceKey = " ",
            ),
            BridgeOpenCommand(
                requestId = "req",
                terminalClientSessionId = "client-1",
                bridgeSessionId = "bridge-1",
                bridgeGeneration = -1,
                workspaceKey = "/ws",
            ),
            BridgeOpenCommand(
                requestId = "req",
                terminalClientSessionId = "client-1",
                bridgeSessionId = "bridge-1",
                workspaceKey = "/ws",
                taskId = "task-1",
                fileTreeTaskId = "task-tree",
                taskHostId = "host-1",
            ),
            BridgeOpenCommand(
                requestId = "req",
                terminalClientSessionId = "client-1",
                bridgeSessionId = "bridge-1",
                workspaceKey = "/ws",
                fileTreeTaskId = "task-tree",
            ),
            BridgeOpenCommand(
                requestId = "req",
                terminalClientSessionId = "client-1",
                bridgeSessionId = "bridge-1",
                workspaceKey = "/ws",
                taskHostId = "host-1",
            ),
        )

        invalidCommands.forEach { command ->
            var threw = false
            try {
                AppPayloadCodec.encodeBridgeOpen(command)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("expected IllegalArgumentException for $command", threw)
        }
    }

    @Test
    fun encodeMobileViewStateUpdateOnlyEncodesViewStateFields() {
        val viewState = MobileViewState(
            activeWorkspaceKey = "identity-ws",
            activeTaskId = "task-2",
            updatedAt = 1700000000123L,
        )
        val encoded = AppPayloadCodec.encodeMobileViewStateUpdate(viewState)

        assertEquals("mobile-view-state-update", encoded.getString("zcode_type"))
        assertEquals(
            setOf("zcode_type", "viewState"),
            encoded.keys().asSequence().toSet(),
        )
        assertFalse(encoded.has("deviceInfo"))
        val encodedViewState = encoded.getJSONObject("viewState")
        assertEquals(
            setOf("activeWorkspaceKey", "activeTaskId", "updatedAt"),
            encodedViewState.keys().asSequence().toSet(),
        )
        assertEquals("identity-ws", encodedViewState.getString("activeWorkspaceKey"))
        assertEquals("task-2", encodedViewState.getString("activeTaskId"))
        assertEquals(1700000000123L, encodedViewState.getLong("updatedAt"))

        val withoutTask = AppPayloadCodec.encodeMobileViewStateUpdate(
            MobileViewState(
                activeWorkspaceKey = "/tmp/ws",
                activeTaskId = null,
                updatedAt = 1L,
            ),
        )
        val withoutTaskViewState = withoutTask.getJSONObject("viewState")
        assertEquals(
            setOf("activeWorkspaceKey", "updatedAt"),
            withoutTaskViewState.keys().asSequence().toSet(),
        )
        assertFalse(withoutTaskViewState.has("activeTaskId"))
        assertEquals(
            setOf("zcode_type", "viewState"),
            withoutTask.keys().asSequence().toSet(),
        )
    }

    @Test
    fun createRequestIdUsesPrefixAndRandomUuid() {
        val id = AppPayloadCodec.createRequestId("android-bootstrap")

        assertTrue(id.startsWith("android-bootstrap-"))
        val suffix = id.removePrefix("android-bootstrap-")
        assertTrue(
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
                .matches(suffix),
        )
        assertTrue(id != AppPayloadCodec.createRequestId("android-bootstrap"))
    }
}
