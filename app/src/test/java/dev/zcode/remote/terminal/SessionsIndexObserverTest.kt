package dev.zcode.remote.terminal

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun requestParams(request: TestHostRequest): RpcValue.Obj =
    request.callArgs().single() as RpcValue.Obj

private fun snapshotFrame(
    subscriptionId: String = "sub-1",
    workspaceKey: String = "wk",
    logEpoch: String = "epoch-1",
    fromSeq: Long = 0L,
    toSeq: Long,
    sessions: List<JSONObject>,
): JSONObject = snapshotLogicalFrameJson(
    workspaceKey = workspaceKey,
    subscriptionId = subscriptionId,
    logEpoch = logEpoch,
    fromSeq = fromSeq,
    toSeq = toSeq,
    sessions = sessions,
)

private fun deltaFrame(
    fromSeq: Long,
    toSeq: Long,
    deltas: List<JSONObject>,
    subscriptionId: String = "sub-1",
    workspaceKey: String = "wk",
): JSONObject = deltasLogicalFrameJson(
    workspaceKey = workspaceKey,
    subscriptionId = subscriptionId,
    fromSeq = fromSeq,
    toSeq = toSeq,
    deltas = deltas,
)

private fun pendingInteractionJson(
    interactionId: String,
    kind: String = "permission",
    toolName: String? = null,
    autoResolution: JSONObject? = null,
): JSONObject {
    val obj = JSONObject()
        .put("interactionId", interactionId)
        .put("kind", kind)
    if (toolName != null) obj.put("toolName", toolName)
    if (autoResolution != null) obj.put("autoResolution", autoResolution)
    return obj
}

class SessionsIndexObserverTest {
    @Test
    fun startSendsHandshakeListenSubscribeAndColdSnapshotBuildsBaselineWithAllFields() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        assertEquals(
            listOf(
                "helloConversationV4",
                "initializeConversationV4",
                "onDynamicSessionsIndexFrame",
                "subscribeSessionsIndexV4",
            ),
            script.host.requests.map { it.name },
        )

        val listen = script.host.listens.single { it.name == "onDynamicSessionsIndexFrame" }
        val listenArg = listen.arg as RpcValue.Obj
        assertEquals(setOf("workspacePath"), listenArg.fields.keys)
        assertEquals(RpcValue.Str("/workspace/wk"), listenArg.fields["workspacePath"])

        val subscribeParams = requestParams(script.callRequests("subscribeSessionsIndexV4").single())
        assertEquals(
            mapOf(
                "workspacePath" to RpcValue.Str("/workspace/wk"),
                "runtimePolicy" to RpcValue.Str("existing-only"),
                "visibility" to RpcValue.Str("background"),
            ),
            subscribeParams.fields,
        )

        val autoResolution = JSONObject()
            .put("state", "snoozed")
            .put("startedAt", 50L)
            .put("snoozedAt", 60L)
        val session = sessionSummaryFrameJson(
            sessionId = "s-1",
            workspaceId = "wk",
            title = "Build",
            phase = "prewarming",
            lastOutcome = "interrupted",
            lastActivityAt = 1_700_000_000_456L,
            pendingInteraction = pendingInteractionJson(
                "i-1",
                kind = "permission",
                toolName = "Bash",
                autoResolution = autoResolution,
            ),
            permissionCount = 4,
            userInputCount = 5,
            activeInputClientId = "client-x",
        )
        script.fireLogicalFrame(
            snapshotFrame(toSeq = 3L, sessions = listOf(session)),
            deliveryKind = "initial",
        )

        assertEquals(1, script.listener.snapshots.size)
        val (sessions, reconnect) = script.listener.snapshots.single()
        assertEquals(false, reconnect)
        assertEquals(
            listOf(
                SessionStatus(
                    sessionId = "s-1",
                    workspaceId = "wk",
                    title = "Build",
                    phase = "prewarming",
                    lastOutcome = "interrupted",
                    lastActivityAt = 1_700_000_000_456L,
                    pendingInteraction = PendingInteractionSnapshot(
                        interactionId = "i-1",
                        kind = "permission",
                        toolName = "Bash",
                        autoResolution = PendingInteractionAutoResolution(
                            state = "snoozed",
                            startedAt = 50L,
                            snoozedAt = 60L,
                        ),
                    ),
                    permissionCount = 4,
                    userInputCount = 5,
                    activeInputClientId = "client-x",
                ),
            ),
            sessions,
        )
        assertTrue(script.listener.upserted.isEmpty())
        assertTrue(script.listener.removed.isEmpty())
        assertTrue(script.listener.resolved.isEmpty())
        assertTrue(script.listener.faults.isEmpty())
        assertEquals("wk", script.observer.currentSessionWorkspaceKey("s-1"))
        assertNull(script.observer.currentSessionWorkspaceKey("missing"))
        script.observer.stop()
        assertNull(script.observer.currentSessionWorkspaceKey("s-1"))
        script.client.disconnect()
    }

    @Test
    fun deltaUpsertAndRemoveAdvanceCursorAndEmitResolvedCleanup() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        script.fireLogicalFrame(
            snapshotFrame(
                toSeq = 3L,
                sessions = listOf(
                    sessionSummaryFrameJson(
                        sessionId = "s-1",
                        workspaceId = "wk",
                        pendingInteraction = pendingInteractionJson("i-1"),
                        permissionCount = 1,
                    ),
                    sessionSummaryFrameJson(
                        sessionId = "s-2",
                        workspaceId = "wk",
                        phase = "draft",
                    ),
                ),
            ),
            deliveryKind = "initial",
        )

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 3L,
                toSeq = 4L,
                deltas = listOf(
                    upsertDeltaJson(
                        sessionSummaryFrameJson(
                            sessionId = "s-1",
                            workspaceId = "wk",
                            title = "Updated",
                            phase = "running",
                            pendingInteraction = pendingInteractionJson("i-1"),
                        ),
                    ),
                    upsertDeltaJson(
                        sessionSummaryFrameJson(
                            sessionId = "s-2",
                            workspaceId = "wk",
                            phase = "completedSuccess",
                        ),
                    ),
                ),
            ),
        )
        assertEquals(1, script.listener.snapshots.size)
        assertEquals(2, script.listener.upserted.size)
        assertEquals("Updated", script.listener.upserted[0].title)
        assertEquals("completedSuccess", script.listener.upserted[1].phase)
        assertTrue(script.listener.removed.isEmpty())
        assertTrue(script.listener.resolved.isEmpty())

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 4L,
                toSeq = 5L,
                deltas = listOf(
                    removedDeltaJson("s-1"),
                    upsertDeltaJson(
                        sessionSummaryFrameJson(
                            sessionId = "s-3",
                            workspaceId = "wk",
                            phase = "error",
                            pendingInteraction = pendingInteractionJson("i-9", kind = "userInput"),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(listOf("s-1"), script.listener.removed)
        assertEquals(listOf("s-1" to "i-1"), script.listener.resolved)
        assertEquals(3, script.listener.upserted.size)
        assertEquals("s-3", script.listener.upserted.last().sessionId)

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 5L,
                toSeq = 5L,
                deltas = listOf(
                    upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-stale", workspaceId = "wk")),
                ),
            ),
        )
        assertEquals(3, script.listener.upserted.size)
        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 5L,
                toSeq = 6L,
                deltas = listOf(
                    upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-4", workspaceId = "wk")),
                ),
            ),
        )
        assertEquals(4, script.listener.upserted.size)
        assertEquals("s-4", script.listener.upserted.last().sessionId)
        script.client.disconnect()
    }

    @Test
    fun seqGapTriggersResyncWithoutDeliveringGapDeltaAndResyncSnapshotReplacesState() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        script.fireLogicalFrame(
            snapshotFrame(
                toSeq = 3L,
                sessions = listOf(
                    sessionSummaryFrameJson(
                        sessionId = "s-1",
                        workspaceId = "wk",
                        pendingInteraction = pendingInteractionJson("i-1"),
                    ),
                    sessionSummaryFrameJson(sessionId = "s-2", workspaceId = "wk"),
                ),
            ),
            deliveryKind = "initial",
        )

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 2L,
                toSeq = 4L,
                deltas = listOf(
                    upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-gap", workspaceId = "wk")),
                ),
            ),
        )
        drive(script.host) { script.callRequests("resyncSessionsIndexV4").size == 1 }
        assertEquals(1, script.listener.snapshots.size)
        assertTrue(script.listener.upserted.isEmpty())
        assertTrue(script.listener.removed.isEmpty())
        val resyncRequests = script.callRequests("resyncSessionsIndexV4")
        assertEquals(1, resyncRequests.size)
        val resyncParams = requestParams(resyncRequests.single())
        assertEquals(RpcValue.Str("/workspace/wk"), resyncParams.fields["workspacePath"])
        assertEquals(RpcValue.Str("sub-1"), resyncParams.fields["subscriptionId"])
        val base = resyncParams.fields["base"] as RpcValue.Obj
        assertEquals(RpcValue.Str("epoch-1"), base.fields["logEpoch"])
        assertEquals(RpcValue.IntValue(3), base.fields["seq"])
        assertEquals(RpcValue.Bool(true), resyncParams.fields["forceSnapshot"])
        assertEquals(RpcValue.Str("existing-only"), resyncParams.fields["runtimePolicy"])

        script.fireLogicalFrame(
            snapshotFrame(
                logEpoch = "epoch-1",
                toSeq = 10L,
                sessions = listOf(
                    sessionSummaryFrameJson(sessionId = "s-3", workspaceId = "wk", phase = "running"),
                ),
            ),
            deliveryKind = "recovery",
        )
        assertEquals(2, script.listener.snapshots.size)
        val (sessions, reconnect) = script.listener.snapshots.last()
        assertEquals(true, reconnect)
        assertEquals(listOf("s-3"), sessions.map { it.sessionId })
        assertEquals(listOf("s-1" to "i-1"), script.listener.resolved)
        assertTrue(script.listener.upserted.isEmpty())
        assertTrue(script.listener.removed.isEmpty())

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 10L,
                toSeq = 11L,
                deltas = listOf(
                    upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-4", workspaceId = "wk")),
                ),
            ),
        )
        assertEquals(listOf("s-4"), script.listener.upserted.map { it.sessionId })
        assertEquals(1, script.callRequests("resyncSessionsIndexV4").size)
        script.client.disconnect()
    }

    @Test
    fun logEpochChangeResetsBaselineAndCursor() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        script.fireLogicalFrame(
            snapshotFrame(
                logEpoch = "epoch-1",
                toSeq = 3L,
                sessions = listOf(
                    sessionSummaryFrameJson(
                        sessionId = "s-1",
                        workspaceId = "wk",
                        pendingInteraction = pendingInteractionJson("i-1"),
                    ),
                ),
            ),
            deliveryKind = "initial",
        )

        script.fireLogicalFrame(
            snapshotFrame(
                logEpoch = "epoch-2",
                toSeq = 0L,
                sessions = listOf(sessionSummaryFrameJson(sessionId = "s-2", workspaceId = "wk")),
            ),
            deliveryKind = "online",
        )
        assertEquals(2, script.listener.snapshots.size)
        val (sessions, reconnect) = script.listener.snapshots.last()
        assertEquals(false, reconnect)
        assertEquals(listOf("s-2"), sessions.map { it.sessionId })
        assertEquals(listOf("s-1" to "i-1"), script.listener.resolved)
        assertTrue(script.listener.upserted.isEmpty())
        assertTrue(script.callRequests("resyncSessionsIndexV4").isEmpty())

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 0L,
                toSeq = 1L,
                deltas = listOf(
                    upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-3", workspaceId = "wk")),
                ),
            ),
        )
        assertEquals(listOf("s-3"), script.listener.upserted.map { it.sessionId })
        assertTrue(script.callRequests("resyncSessionsIndexV4").isEmpty())
        script.client.disconnect()
    }

    @Test
    fun resolvedPendingInteractionTransitionsClearDedup() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        script.fireLogicalFrame(
            snapshotFrame(
                toSeq = 1L,
                sessions = listOf(
                    sessionSummaryFrameJson(
                        sessionId = "s-1",
                        workspaceId = "wk",
                        pendingInteraction = pendingInteractionJson("i-1"),
                    ),
                ),
            ),
            deliveryKind = "initial",
        )

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 1L,
                toSeq = 2L,
                deltas = listOf(
                    upsertDeltaJson(
                        sessionSummaryFrameJson(
                            sessionId = "s-1",
                            workspaceId = "wk",
                            title = "Same interaction",
                            pendingInteraction = pendingInteractionJson("i-1"),
                        ),
                    ),
                ),
            ),
        )
        assertTrue(script.listener.resolved.isEmpty())

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 2L,
                toSeq = 3L,
                deltas = listOf(
                    upsertDeltaJson(
                        sessionSummaryFrameJson(
                            sessionId = "s-1",
                            workspaceId = "wk",
                            phase = "completedSuccess",
                        ),
                    ),
                ),
            ),
        )
        assertEquals(listOf("s-1" to "i-1"), script.listener.resolved)

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 3L,
                toSeq = 4L,
                deltas = listOf(
                    upsertDeltaJson(
                        sessionSummaryFrameJson(
                            sessionId = "s-1",
                            workspaceId = "wk",
                            pendingInteraction = pendingInteractionJson("i-2", kind = "userInput"),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(listOf("s-1" to "i-1"), script.listener.resolved)

        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 4L,
                toSeq = 5L,
                deltas = listOf(
                    upsertDeltaJson(
                        sessionSummaryFrameJson(
                            sessionId = "s-1",
                            workspaceId = "wk",
                            pendingInteraction = pendingInteractionJson("i-3", kind = "userInput"),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf("s-1" to "i-1", "s-1" to "i-2"),
            script.listener.resolved,
        )
        script.client.disconnect()
    }

    @Test
    fun initialDeltaWithoutSnapshotTriggersForceSnapshotResyncWithNullBase() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        script.fireLogicalFrame(
            deltaFrame(
                fromSeq = 0L,
                toSeq = 1L,
                deltas = listOf(
                    upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-1", workspaceId = "wk")),
                ),
            ),
        )
        drive(script.host) { script.callRequests("resyncSessionsIndexV4").size == 1 }
        assertTrue(script.listener.snapshots.isEmpty())
        assertTrue(script.listener.upserted.isEmpty())
        val resyncRequests = script.callRequests("resyncSessionsIndexV4")
        assertEquals(1, resyncRequests.size)
        val params = requestParams(resyncRequests.single())
        assertEquals(RpcValue.Null, params.fields["base"])
        assertEquals(RpcValue.Bool(true), params.fields["forceSnapshot"])
        assertEquals(RpcValue.Str("sub-1"), params.fields["subscriptionId"])
        script.client.disconnect()
    }

    @Test
    fun explicitRequestResyncSendsCurrentBaseAndForceSnapshotFlag() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        script.fireLogicalFrame(
            snapshotFrame(
                toSeq = 3L,
                sessions = listOf(sessionSummaryFrameJson(sessionId = "s-1", workspaceId = "wk")),
            ),
            deliveryKind = "initial",
        )
        script.requestResync(forceSnapshot = false)
        val firstParams = requestParams(script.callRequests("resyncSessionsIndexV4").single())
        val firstBase = firstParams.fields["base"] as RpcValue.Obj
        assertEquals(RpcValue.Str("epoch-1"), firstBase.fields["logEpoch"])
        assertEquals(RpcValue.IntValue(3), firstBase.fields["seq"])
        assertEquals(RpcValue.Bool(false), firstParams.fields["forceSnapshot"])
        assertEquals(RpcValue.Str("sub-1"), firstParams.fields["subscriptionId"])

        script.requestResync(forceSnapshot = true)
        val secondParams = requestParams(script.callRequests("resyncSessionsIndexV4").last())
        assertEquals(RpcValue.Bool(true), secondParams.fields["forceSnapshot"])
        assertEquals(2, script.callRequests("resyncSessionsIndexV4").size)
        script.client.disconnect()
    }

    @Test
    fun preActivationDecoderFaultTriggersResyncAfterSubscribeAck() = runTerminalStateTest {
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
        )
        val listener = RecordingSessionsIndexListener()
        val observer = SessionsIndexObserver(bridge, client, listener)
        val host = TestBridgeHost(relay, bridge)
        val responder = TestObserverResponder(host)
        host.onRequest = { request ->
            if (request.channel == "zcode-agent" && request.name == "subscribeSessionsIndexV4") {
                host.respondSuccess(request, subscribeAckValue("sub-pre", "snapshot", "epoch-1"))
                val listen = host.listens.last { it.name == "onDynamicSessionsIndexFrame" }
                val corruptFrame = JSONObject()
                    .put("topic", "sessions-index/wk")
                    .put("subscriptionId", "sub-pre")
                    .put("fromSeq", 0L)
                    .put("toSeq", 1L)
                    .put("sentAt", 1_700_000_000_000L)
                    .put(
                        "payload",
                        JSONObject().put("kind", "snapshot"),
                    )
                host.fireEvent(
                    listen.id,
                    completeWireCandidate(
                        topic = "sessions-index/wk",
                        subscriptionId = "sub-pre",
                        deliveryKind = "initial",
                        logicalFrameId = "bad-initial",
                        logicalFrameOrdinal = 1,
                        frame = corruptFrame,
                    ),
                )
            } else {
                responder.handle(request)
            }
        }
        host.sendInitialize()
        coroutineScope {
            val start = async(start = CoroutineStart.UNDISPATCHED) { observer.start() }
            drive(host) { start.isCompleted }
            start.await()
        }
        drive(host) { host.requests.any { it.name == "resyncSessionsIndexV4" } }
        val resyncParams = requestParams(host.requests.single { it.name == "resyncSessionsIndexV4" })
        assertEquals(RpcValue.Str("sub-pre"), resyncParams.fields["subscriptionId"])
        assertEquals(RpcValue.Str("/workspace/wk"), resyncParams.fields["workspacePath"])
        assertEquals(RpcValue.Null, resyncParams.fields["base"])
        assertEquals(RpcValue.Bool(true), resyncParams.fields["forceSnapshot"])
        assertTrue(listener.snapshots.isEmpty())
        observer.stop()
        client.disconnect()
    }

    @Test
    fun bridgeDegradedStopsObserverAndReportsFault() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        script.fireLogicalFrame(
            snapshotFrame(
                toSeq = 3L,
                sessions = listOf(sessionSummaryFrameJson(sessionId = "s-1", workspaceId = "wk")),
            ),
            deliveryKind = "initial",
        )
        val listenId = script.listenId()
        script.relay.deliverInbound(
            bridgeDegradedJson(
                script.bridge.bridgeSessionId,
                reason = "terminal-owner-ended",
                bridgeGeneration = script.bridge.bridgeGeneration,
            ),
        )
        assertEquals(listOf("terminal-owner-ended"), script.listener.faults)

        script.host.fireEvent(
            listenId,
            completeWireCandidate(
                topic = "sessions-index/wk",
                subscriptionId = "sub-1",
                deliveryKind = "online",
                logicalFrameId = "late-frame",
                logicalFrameOrdinal = 2,
                frame = deltaFrame(
                    fromSeq = 3L,
                    toSeq = 4L,
                    deltas = listOf(
                        upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-late", workspaceId = "wk")),
                    ),
                ),
            ),
        )
        script.host.pump()
        assertEquals(1, script.listener.snapshots.size)
        assertTrue(script.listener.upserted.isEmpty())
        script.client.disconnect()
    }

    @Test
    fun stopDisposesListenSendsUnsubscribeAndStopsCallbacks() = runTerminalStateTest {
        val script = startObserverTestScript(
            workspaceKey = "wk",
            workspacePath = "/workspace/wk",
        )
        script.fireLogicalFrame(
            snapshotFrame(
                toSeq = 3L,
                sessions = listOf(sessionSummaryFrameJson(sessionId = "s-1", workspaceId = "wk")),
            ),
            deliveryKind = "initial",
        )
        val listenId = script.listenId()
        script.observer.stop()
        drive(script.host) {
            script.callRequests("unsubscribeSessionsIndexV4").size == 1 &&
                script.host.disposes.contains(listenId)
        }

        val unsubscribeParams = requestParams(script.callRequests("unsubscribeSessionsIndexV4").single())
        assertEquals(
            mapOf(
                "workspacePath" to RpcValue.Str("/workspace/wk"),
                "subscriptionId" to RpcValue.Str("sub-1"),
                "runtimePolicy" to RpcValue.Str("existing-only"),
            ),
            unsubscribeParams.fields,
        )
        val snapshotCount = script.listener.snapshots.size
        val upsertCount = script.listener.upserted.size
        val removedCount = script.listener.removed.size

        script.host.fireEvent(
            listenId,
            completeWireCandidate(
                topic = "sessions-index/wk",
                subscriptionId = "sub-1",
                deliveryKind = "online",
                logicalFrameId = "late-frame",
                logicalFrameOrdinal = 2,
                frame = deltaFrame(
                    fromSeq = 3L,
                    toSeq = 4L,
                    deltas = listOf(
                        upsertDeltaJson(sessionSummaryFrameJson(sessionId = "s-late", workspaceId = "wk")),
                    ),
                ),
            ),
        )
        script.host.pump()
        script.observer.requestResync(forceSnapshot = true)
        script.host.pump()

        assertEquals(snapshotCount, script.listener.snapshots.size)
        assertEquals(upsertCount, script.listener.upserted.size)
        assertEquals(removedCount, script.listener.removed.size)
        assertTrue(script.callRequests("resyncSessionsIndexV4").isEmpty())
        script.client.disconnect()
    }
}
