package dev.zcode.remote.terminal

import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val TEST_CHANNEL = "zcode-agent"

private const val TS_CALL_EMPTY =
    "040406640600010b7a636f64652d6167656e74011368656c6c6f436f6e766572736174696f6e56340400"
private const val TS_CALL_ARGS =
    "040406640600010b7a636f64652d6167656e740118696e697469616c697a65436f6e766572736174696f6e5634040105ac017b226b696e64223a22636c69656e7448656c6c6f222c2270726f746f636f6c56657273696f6e223a332c22636c69656e744964223a22636964222c22636c69656e744b696e64223a22776562222c2261707056657273696f6e223a22756e6b6e6f776e222c226361706162696c6974696573223a7b22776f726b7370616365486f6f6b5265766965775569223a747275652c22776f726b666c6f7752756e44656c746173223a747275657d7d"
private const val TS_LISTEN =
    "040406660600010b7a636f64652d6167656e74011b6f6e44796e616d696353657373696f6e73496e6465784672616d65052f7b22776f726b737061636550617468223a222f77222c22776f726b73706163654964656e74697479223a226964227d"
private const val TS_LISTEN_DEFAULT =
    "040406660600010b7a636f64652d6167656e7401176f6e4167656e7452756e74696d6552657374617274656400"
private const val TS_CANCEL = "04020665060000"
private const val TS_EVENT_DISPOSE = "04020667060000"
private const val TS_INITIALIZE = "040106c80100"
private const val TS_PROMISE_SUCCESS = "040206c9010600050b7b226f6b223a747275657d"
private const val TS_PROMISE_ERROR =
    "040206ca010600057f7b226d657373616765223a2264656e696564222c226e616d65223a224572726f72222c22737461636b223a5b226c696e6531222c226c696e6532225d2c22636f6465223a22455f44454e494544222c22737461747573223a3430332c2270726f66696c654964223a227031222c22726574727961626c65223a66616c73657d"
private const val TS_PROMISE_ERROR_OBJ = "040206cb010600040201037261770601"
private const val TS_EVENT_FIRE =
    "040206cc01060005267b22736571223a312c227473223a313730303030303030303030302c226f6b223a747275657d"
private const val TS_EVENT_ERROR =
    "040206cd01060005337b226e616d65223a224572726f72222c226d657373616765223a22626f6f6d222c22737461636b223a5b2261222c2262225d7d"

private fun hexToBytes(hex: String): ByteArray =
    hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun ByteArray.toHex(): String =
    joinToString("") { String.format(Locale.US, "%02x", it) }

private class FakeProtocol(
    var sendFailure: Exception? = null,
) : RpcMessageProtocol {
    val sent = mutableListOf<ByteArray>()
    private var listener: ((ByteArray) -> Unit)? = null

    override fun send(bytes: ByteArray) {
        sendFailure?.let { throw it }
        sent.add(bytes.copyOf())
    }

    override fun setOnMessage(listener: (ByteArray) -> Unit) {
        this.listener = listener
    }

    fun deliver(bytes: ByteArray) {
        val current = listener ?: error("listener not registered")
        current(bytes)
    }

    fun deliverFrame(header: List<RpcValue>, body: RpcValue = RpcValue.Undefined) {
        deliver(
            VqlCodec.serializeValues(
                listOf(RpcValue.Arr(header), body),
            ),
        )
    }

    fun sentHex(): List<String> = sent.map { it.toHex() }
}

private fun initializeFrame(): ByteArray = hexToBytes(TS_INITIALIZE)

private fun successFrame(id: Int, data: RpcValue): ByteArray =
    VqlCodec.serializeValues(
        listOf(
            RpcValue.Arr(listOf(RpcValue.IntValue(201), RpcValue.IntValue(id))),
            data,
        ),
    )

private fun errorFrame(id: Int, data: RpcValue): ByteArray =
    VqlCodec.serializeValues(
        listOf(
            RpcValue.Arr(listOf(RpcValue.IntValue(202), RpcValue.IntValue(id))),
            data,
        ),
    )

private fun eventFireFrame(id: Int, data: RpcValue): ByteArray =
    VqlCodec.serializeValues(
        listOf(
            RpcValue.Arr(listOf(RpcValue.IntValue(204), RpcValue.IntValue(id))),
            data,
        ),
    )

private fun eventErrorFrame(id: Int, data: RpcValue): ByteArray =
    VqlCodec.serializeValues(
        listOf(
            RpcValue.Arr(listOf(RpcValue.IntValue(205), RpcValue.IntValue(id))),
            data,
        ),
    )

private fun initializedClient(protocol: FakeProtocol): RpcChannelClient {
    val client = RpcChannelClient(protocol)
    protocol.deliver(initializeFrame())
    return client
}

private suspend fun failureOf(block: suspend () -> Unit): Throwable {
    try {
        block()
    } catch (error: Throwable) {
        return error
    }
    fail("expected failure")
    throw AssertionError("unreachable")
}

private fun runChannelTest(block: suspend CoroutineScope.() -> Unit) {
    runBlocking {
        supervisorScope {
            block()
        }
    }
}

private fun frameHeader(frame: ByteArray): List<RpcValue> {
    val values = VqlCodec.deserializeValues(frame)
    assertTrue("frame must contain header and body", values.size >= 2)
    return (values[0] as RpcValue.Arr).values
}

private fun frameBody(frame: ByteArray): RpcValue =
    VqlCodec.deserializeValues(frame)[1]

class RpcChannelClientTest {
    @Test
    fun requestsQueueUntilInitializeAndFlushInOrder() = runChannelTest {
        val protocol = FakeProtocol()
        val client = RpcChannelClient(protocol)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "initializeConversationV4", listOf(RpcValue.Str("x")))
        }
        val events = mutableListOf<RpcValue>()
        val subscription = client.listen(TEST_CHANNEL, "onAgentRuntimeRestarted") {
            events.add(it)
        }
        assertTrue(protocol.sent.isEmpty())
        val initialized = async(start = CoroutineStart.UNDISPATCHED) {
            client.awaitInitialized(1_000)
            Unit
        }
        protocol.deliver(initializeFrame())
        initialized.await()
        assertEquals(3, protocol.sent.size)

        val firstHeader = frameHeader(protocol.sent[0])
        assertEquals(
            listOf(
                RpcValue.IntValue(100),
                RpcValue.IntValue(0),
                RpcValue.Str(TEST_CHANNEL),
                RpcValue.Str("helloConversationV4"),
            ),
            firstHeader,
        )
        assertEquals(RpcValue.Arr(emptyList()), frameBody(protocol.sent[0]))

        val secondHeader = frameHeader(protocol.sent[1])
        assertEquals(
            listOf(
                RpcValue.IntValue(100),
                RpcValue.IntValue(1),
                RpcValue.Str(TEST_CHANNEL),
                RpcValue.Str("initializeConversationV4"),
            ),
            secondHeader,
        )
        assertEquals(RpcValue.Arr(listOf(RpcValue.Str("x"))), frameBody(protocol.sent[1]))

        val listenHeader = frameHeader(protocol.sent[2])
        assertEquals(
            listOf(
                RpcValue.IntValue(102),
                RpcValue.IntValue(2),
                RpcValue.Str(TEST_CHANNEL),
                RpcValue.Str("onAgentRuntimeRestarted"),
            ),
            listenHeader,
        )
        assertEquals(RpcValue.Undefined, frameBody(protocol.sent[2]))

        protocol.deliver(successFrame(0, RpcValue.Str("hello-result")))
        assertEquals(RpcValue.Str("hello-result"), first.await())
        protocol.deliver(successFrame(1, RpcValue.Bool(true)))
        assertEquals(RpcValue.Bool(true), second.await())
        protocol.deliver(
            eventFireFrame(
                2,
                RpcValue.Obj(linkedMapOf("restarted" to RpcValue.Bool(true))),
            ),
        )
        assertEquals(
            listOf(RpcValue.Obj(linkedMapOf("restarted" to RpcValue.Bool(true)))),
            events,
        )
        subscription.dispose()
    }

    @Test
    fun firstCallFrameMatchesTsGoldenVector() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        assertEquals(listOf(TS_CALL_EMPTY), protocol.sentHex())

        protocol.deliver(hexToBytes(TS_PROMISE_SUCCESS))
        assertEquals(
            RpcValue.Obj(linkedMapOf("ok" to RpcValue.Bool(true))),
            call.await(),
        )
    }

    @Test
    fun callWithArgsFrameMatchesTsGoldenVector() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val args = listOf(
            RpcValue.Obj(
                linkedMapOf(
                    "kind" to RpcValue.Str("clientHello"),
                    "protocolVersion" to RpcValue.IntValue(3),
                    "clientId" to RpcValue.Str("cid"),
                    "clientKind" to RpcValue.Str("web"),
                    "appVersion" to RpcValue.Str("unknown"),
                    "capabilities" to RpcValue.Obj(
                        linkedMapOf(
                            "workspaceHookReviewUi" to RpcValue.Bool(true),
                            "workflowRunDeltas" to RpcValue.Bool(true),
                        ),
                    ),
                ),
            ),
        )
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "initializeConversationV4", args)
        }
        assertEquals(listOf(TS_CALL_ARGS), protocol.sentHex())
        protocol.deliver(successFrame(0, RpcValue.Undefined))
        assertEquals(RpcValue.Undefined, call.await())
    }

    @Test
    fun listenFrameMatchesTsGoldenVectorAndDisposeSendsEventDispose() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val events = mutableListOf<RpcValue>()
        val subscription = client.listen(
            TEST_CHANNEL,
            "onDynamicSessionsIndexFrame",
            RpcValue.Obj(
                linkedMapOf(
                    "workspacePath" to RpcValue.Str("/w"),
                    "workspaceIdentity" to RpcValue.Str("id"),
                ),
            ),
        ) { events.add(it) }
        assertEquals(listOf(TS_LISTEN), protocol.sentHex())

        protocol.deliver(hexToBytes(TS_EVENT_FIRE))
        assertEquals(
            listOf(
                RpcValue.Obj(
                    linkedMapOf(
                        "seq" to RpcValue.IntValue(1),
                        "ts" to RpcValue.LongValue(1_700_000_000_000L),
                        "ok" to RpcValue.Bool(true),
                    ),
                ),
            ),
            events,
        )

        subscription.dispose()
        assertEquals(listOf(TS_LISTEN, TS_EVENT_DISPOSE), protocol.sentHex())
        protocol.deliver(hexToBytes(TS_EVENT_FIRE))
        assertEquals(1, events.size)

        subscription.dispose()
        assertEquals(2, protocol.sent.size)
    }

    @Test
    fun listenWithoutArgMatchesTsGoldenVector() {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val subscription = client.listen(TEST_CHANNEL, "onAgentRuntimeRestarted") { }
        assertEquals(listOf(TS_LISTEN_DEFAULT), protocol.sentHex())
        subscription.dispose()
    }

    @Test
    fun promiseErrorGoldenVectorFieldsPassThrough() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        protocol.deliver(hexToBytes(TS_PROMISE_ERROR))
        val error = failureOf { call.await() }
        assertTrue(error is RpcChannelException)
        val rpcError = error as RpcChannelException
        assertEquals("denied", rpcError.message)
        assertEquals("Error", rpcError.errorName)
        assertEquals("line1\nline2", rpcError.stack)
        assertEquals(
            setOf("code", "status", "profileId", "retryable"),
            rpcError.passthrough.keys,
        )
        assertEquals(RpcValue.Str("E_DENIED"), rpcError.passthrough["code"])
        assertEquals(RpcValue.IntValue(403), rpcError.passthrough["status"])
        assertEquals(RpcValue.Str("p1"), rpcError.passthrough["profileId"])
        assertEquals(RpcValue.Bool(false), rpcError.passthrough["retryable"])
    }

    @Test
    fun promiseErrorObjRejectsWithRawPayload() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        protocol.deliver(hexToBytes(TS_PROMISE_ERROR_OBJ))
        val error = failureOf { call.await() }
        assertTrue(error is RpcChannelException)
        val rpcError = error as RpcChannelException
        assertEquals(
            RpcValue.Arr(listOf(RpcValue.Str("raw"), RpcValue.IntValue(1))),
            rpcError.raw,
        )
    }

    @Test
    fun responsesDispatchById() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "first")
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "second")
        }
        protocol.deliver(successFrame(1, RpcValue.Str("second-result")))
        assertEquals(RpcValue.Str("second-result"), second.await())

        val errorData = RpcValue.Obj(
            linkedMapOf(
                "message" to RpcValue.Str("first-failed"),
                "name" to RpcValue.Str("RemoteError"),
                "stack" to RpcValue.Arr(listOf(RpcValue.Str("at one"))),
                "code" to RpcValue.Str("E_FIRST"),
                "details" to RpcValue.Obj(linkedMapOf("field" to RpcValue.Str("x"))),
            ),
        )
        protocol.deliver(errorFrame(0, errorData))
        val error = failureOf { first.await() }
        assertTrue(error is RpcChannelException)
        val rpcError = error as RpcChannelException
        assertEquals("first-failed", rpcError.message)
        assertEquals("RemoteError", rpcError.errorName)
        assertEquals("at one", rpcError.stack)
        assertEquals(RpcValue.Str("E_FIRST"), rpcError.passthrough["code"])
        assertEquals(
            RpcValue.Obj(linkedMapOf("field" to RpcValue.Str("x"))),
            rpcError.passthrough["details"],
        )
    }

    @Test
    fun eventErrorStopsDeliveringEvents() {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val events = mutableListOf<RpcValue>()
        val subscription = client.listen(TEST_CHANNEL, "onDynamicSessionsIndexFrame") {
            events.add(it)
        }
        protocol.deliver(
            eventErrorFrame(
                0,
                RpcValue.Obj(
                    linkedMapOf(
                        "name" to RpcValue.Str("Error"),
                        "message" to RpcValue.Str("subscription failed"),
                        "stack" to RpcValue.Arr(listOf(RpcValue.Str("at two"))),
                    ),
                ),
            ),
        )
        protocol.deliver(eventFireFrame(0, RpcValue.Str("late")))
        assertTrue(events.isEmpty())
        assertEquals(1, protocol.sent.size)
        subscription.dispose()
        assertEquals(2, protocol.sent.size)
        assertEquals(TS_EVENT_DISPOSE, protocol.sentHex()[1])
    }

    @Test
    fun cancelledCallSendsPromiseCancelFrame() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        assertEquals(1, protocol.sent.size)
        call.cancelAndJoin()
        assertEquals(listOf(TS_CALL_EMPTY, TS_CANCEL), protocol.sentHex())
        protocol.deliver(successFrame(0, RpcValue.Str("late")))
        assertTrue(call.isCancelled)
        assertEquals(listOf(TS_CALL_EMPTY, TS_CANCEL), protocol.sentHex())
    }

    @Test
    fun cancelledQueuedCallDoesNotSendRequestAfterInitialize() = runChannelTest {
        val protocol = FakeProtocol()
        val client = RpcChannelClient(protocol)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        assertTrue(protocol.sent.isEmpty())
        call.cancelAndJoin()
        assertEquals(listOf(TS_CANCEL), protocol.sentHex())
        protocol.deliver(initializeFrame())
        assertEquals(listOf(TS_CANCEL), protocol.sentHex())
        client.awaitInitialized(1_000)
    }

    @Test
    fun disposeRejectsQueuedAndPendingCallsAndStopsSending() = runChannelTest {
        val protocol = FakeProtocol()
        val client = RpcChannelClient(protocol)
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        client.dispose("closed by test")
        val queuedError = failureOf { queued.await() }
        assertTrue(queuedError is RpcChannelException)
        assertEquals("closed by test", queuedError.message)
        assertEquals("Error", (queuedError as RpcChannelException).errorName)
        assertTrue(protocol.sent.isEmpty())

        protocol.deliver(initializeFrame())
        assertTrue(protocol.sent.isEmpty())
        val afterDispose = failureOf { client.call(TEST_CHANNEL, "helloConversationV4") }
        assertTrue(afterDispose is RpcChannelException)
        assertEquals("ChannelClient is disposed", afterDispose.message)
        assertTrue(protocol.sent.isEmpty())

        client.dispose("again")
        assertTrue(protocol.sent.isEmpty())
    }

    @Test
    fun disposeRejectsActiveCallAndDropsEventSubscriptionsWithoutSending() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        val events = mutableListOf<RpcValue>()
        val subscription = client.listen(TEST_CHANNEL, "onDynamicSessionsIndexFrame") {
            events.add(it)
        }
        val beforeDispose = protocol.sent.size
        client.dispose()
        val error = failureOf { pending.await() }
        assertTrue(error is RpcChannelException)
        assertEquals("ChannelClient disposed", error.message)
        assertEquals("ConnectionClosed", (error as RpcChannelException).errorName)
        assertEquals(beforeDispose, protocol.sent.size)

        subscription.dispose()
        assertEquals(beforeDispose, protocol.sent.size)
        protocol.deliver(hexToBytes(TS_EVENT_FIRE))
        assertTrue(events.isEmpty())
        protocol.deliver(successFrame(0, RpcValue.Str("late")))
        assertTrue(protocol.sent.size == beforeDispose)

        val awaitError = failureOf { client.awaitInitialized(1_000) }
        assertTrue(awaitError is RpcChannelException)
        assertEquals("ChannelClient is disposed", awaitError.message)
        assertEquals("Error", (awaitError as RpcChannelException).errorName)

        val laterSubscription = client.listen(TEST_CHANNEL, "onAgentRuntimeRestarted") { }
        laterSubscription.dispose()
        assertEquals(beforeDispose, protocol.sent.size)
    }

    @Test
    fun awaitInitializedTimesOutAndRejectsOnDispose() = runChannelTest {
        val protocol = FakeProtocol()
        val client = RpcChannelClient(protocol)
        val timeout = failureOf { client.awaitInitialized(30) }
        assertTrue(timeout is RpcChannelTimeoutException)
        assertTrue(timeout.message!!.contains("30"))

        protocol.deliver(initializeFrame())
        client.awaitInitialized(1_000)

        val protocol2 = FakeProtocol()
        val client2 = RpcChannelClient(protocol2)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            client2.awaitInitialized(5_000)
        }
        client2.dispose()
        val disposed = failureOf { waiting.await() }
        assertTrue(disposed is RpcChannelException)
        assertEquals("ConnectionClosed", (disposed as RpcChannelException).errorName)
    }

    @Test
    fun duplicateInitializeDoesNotResendQueuedRequests() = runChannelTest {
        val protocol = FakeProtocol()
        val client = RpcChannelClient(protocol)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        assertTrue(protocol.sent.isEmpty())
        protocol.deliver(initializeFrame())
        protocol.deliver(initializeFrame())
        assertEquals(1, protocol.sent.size)
        protocol.deliver(successFrame(0, RpcValue.Str("ok")))
        assertEquals(RpcValue.Str("ok"), call.await())
    }

    @Test
    fun malformedAndUnknownFramesAreIgnored() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        protocol.deliver(byteArrayOf(0xff.toByte(), 0x01, 0x02))
        protocol.deliver(ByteArray(0))
        protocol.deliver(hexToBytes("0500"))
        protocol.deliver(VqlCodec.serializeValues(listOf(RpcValue.Str("not-array"), RpcValue.Undefined)))
        protocol.deliver(
            VqlCodec.serializeValues(
                listOf(
                    RpcValue.Arr(listOf(RpcValue.IntValue(299), RpcValue.IntValue(0))),
                    RpcValue.Str("unknown"),
                ),
            ),
        )
        protocol.deliver(
            VqlCodec.serializeValues(
                listOf(
                    RpcValue.Arr(
                        listOf(
                            RpcValue.IntValue(100),
                            RpcValue.IntValue(0),
                            RpcValue.Str(TEST_CHANNEL),
                            RpcValue.Str("helloConversationV4"),
                        ),
                    ),
                    RpcValue.Arr(emptyList()),
                ),
            ),
        )
        protocol.deliver(
            VqlCodec.serializeValues(
                listOf(RpcValue.Arr(listOf(RpcValue.IntValue(201), RpcValue.IntValue(0)))),
            ),
        )
        protocol.deliver(successFrame(0, RpcValue.Str("survived")))
        assertEquals(RpcValue.Str("survived"), call.await())
    }

    @Test
    fun sendFailuresDoNotCrashAndRemainRejectable() = runChannelTest {
        val protocol = FakeProtocol(sendFailure = IllegalStateException("transport down"))
        val client = initializedClient(protocol)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        assertTrue(protocol.sent.isEmpty())
        client.dispose("gone")
        val error = failureOf { call.await() }
        assertTrue(error is RpcChannelException)
        assertEquals("gone", error.message)
    }

    @Test
    fun eventCallbackCanReenterClient() {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val events = mutableListOf<RpcValue>()
        var nestedSubscription: RpcSubscription? = null
        val subscription = client.listen(TEST_CHANNEL, "onDynamicSessionsIndexFrame") {
            events.add(it)
            nestedSubscription = client.listen(TEST_CHANNEL, "onAgentRuntimeRestarted") { }
        }
        protocol.deliver(eventFireFrame(0, RpcValue.Str("fire")))
        assertEquals(listOf(RpcValue.Str("fire")), events)
        assertNotNull(nestedSubscription)
        assertEquals(2, protocol.sent.size)
        nestedSubscription!!.dispose()
        subscription.dispose()
        assertEquals(
            listOf(
                VqlCodec.serializeValues(
                    listOf(
                        RpcValue.Arr(
                            listOf(
                                RpcValue.IntValue(102),
                                RpcValue.IntValue(0),
                                RpcValue.Str(TEST_CHANNEL),
                                RpcValue.Str("onDynamicSessionsIndexFrame"),
                            ),
                        ),
                        RpcValue.Undefined,
                    ),
                ).toHex(),
                VqlCodec.serializeValues(
                    listOf(
                        RpcValue.Arr(
                            listOf(
                                RpcValue.IntValue(102),
                                RpcValue.IntValue(1),
                                RpcValue.Str(TEST_CHANNEL),
                                RpcValue.Str("onAgentRuntimeRestarted"),
                            ),
                        ),
                        RpcValue.Undefined,
                    ),
                ).toHex(),
                VqlCodec.serializeValues(
                    listOf(
                        RpcValue.Arr(
                            listOf(
                                RpcValue.IntValue(103),
                                RpcValue.IntValue(1),
                            ),
                        ),
                        RpcValue.Undefined,
                    ),
                ).toHex(),
                VqlCodec.serializeValues(
                    listOf(
                        RpcValue.Arr(
                            listOf(
                                RpcValue.IntValue(103),
                                RpcValue.IntValue(0),
                            ),
                        ),
                        RpcValue.Undefined,
                    ),
                ).toHex(),
            ),
            protocol.sentHex(),
        )
    }

    @Test
    fun disposeCarriesStructuredReasonToPendingAndLaterCalls() = runChannelTest {
        val protocol = FakeProtocol()
        val client = initializedClient(protocol)
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            client.call(TEST_CHANNEL, "helloConversationV4")
        }
        assertTrue(protocol.sent.isNotEmpty())
        client.dispose(
            "Bridge degraded: rpc-transport-fault",
            disposeReason = "desktop-disconnected",
        )
        val pendingError = failureOf { pending.await() } as RpcChannelException
        assertEquals("desktop-disconnected", pendingError.disposeReason)
        assertEquals("Bridge degraded: rpc-transport-fault", pendingError.message)
        val laterError = failureOf {
            client.call(TEST_CHANNEL, "helloConversationV4")
        } as RpcChannelException
        assertEquals("desktop-disconnected", laterError.disposeReason)

        val uninitializedProtocol = FakeProtocol()
        val uninitialized = RpcChannelClient(uninitializedProtocol)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            uninitialized.awaitInitialized(1_000)
        }
        uninitialized.dispose(
            "Bridge degraded: terminal-owner-ended",
            disposeReason = "workspace-closed",
        )
        val waiterError = failureOf { waiter.await() } as RpcChannelException
        assertEquals("workspace-closed", waiterError.disposeReason)
        val disposedUninitialized = failureOf {
            uninitialized.awaitInitialized(1_000)
        } as RpcChannelException
        assertEquals("workspace-closed", disposedUninitialized.disposeReason)
    }
}
