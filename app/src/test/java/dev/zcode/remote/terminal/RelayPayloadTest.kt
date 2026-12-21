package dev.zcode.remote.terminal

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import kotlin.random.Random
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayPayloadTest {
    private class RecordingListener : RelayTerminalListener {
        val states = CopyOnWriteArrayList<RelayState>()
        val payloads = CopyOnWriteArrayList<JSONObject>()
        val diagnostics = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()

        override fun onStateChanged(state: RelayState) {
            states.add(state)
        }

        override fun onAppPayload(payload: JSONObject) {
            payloads.add(payload)
        }

        override fun onDiagnostic(event: String, fields: Map<String, Any?>) {
            diagnostics.add(event to fields)
        }

        fun awaitDiagnostic(
            timeoutMs: Long = 5_000,
            predicate: (Pair<String, Map<String, Any?>>) -> Boolean,
        ): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (diagnostics.any(predicate)) {
                    return true
                }
                Thread.sleep(10)
            }
            return diagnostics.any(predicate)
        }

        fun awaitState(
            timeoutMs: Long = 5_000,
            predicate: (RelayState) -> Boolean,
        ): BinaryOutcome {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val current = states.lastOrNull()
                if (current != null && predicate(current)) {
                    return BinaryOutcome.Reached(current)
                }
                Thread.sleep(10)
            }
            return BinaryOutcome.TimedOut(states.lastOrNull())
        }
    }

    private sealed interface BinaryOutcome {
        data class Reached(val state: RelayState) : BinaryOutcome
        data class TimedOut(val state: RelayState?) : BinaryOutcome
    }

    private val servers = mutableListOf<TestServer>()
    private val clients = mutableListOf<OkHttpClient>()

    @After
    fun tearDown() {
        for (client in clients) {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        for (server in servers) {
            server.stop()
        }
    }

    @Test
    fun authInitPayloadMatchesRelayContract() {
        val meta = JSONObject()
            .put("platform", "android")
            .put("version", "1.0")
            .put("name", "ZCode")
        val message = RelayWire.authInit("sid-1", meta, 1_700_000_000_999L)

        assertEquals("auth_init", message.getString("type"))
        assertEquals("sid-1", message.getString("device_sid"))
        val clientTs = message.get("client_ts") as? Number
        assertNotNull(clientTs)
        assertEquals(1_700_000_000L, clientTs!!.toLong())
        assertTrue(message.get("client_ts") is Int || message.get("client_ts") is Long)
        assertFalse(message.has("role"))
        assertEquals(meta.toString(), message.getJSONObject("meta").toString())
        assertEquals(
            setOf("type", "device_sid", "meta", "client_ts"),
            message.keys().asSequence().toSet(),
        )
    }

    @Test
    fun pairStatusQueryAndDataPayloadMatchContract() {
        val query = RelayWire.pairStatusQuery(1_700_000_000_500L)
        assertEquals("pair_status_query", query.getString("type"))
        assertEquals(1_700_000_000L, (query.get("client_ts") as Number).toLong())
        assertFalse(query.has("device_sid"))
        assertEquals(setOf("type", "client_ts"), query.keys().asSequence().toSet())

        val payload = JSONObject()
            .put("zcode_type", "bootstrap-request")
            .put("requestId", "r1")
        val data = RelayWire.dataMessage(payload, 1_700_000_000_500L)
        assertEquals("data", data.getString("type"))
        assertEquals(payload.toString(), data.getJSONObject("payload").toString())
        assertEquals(1_700_000_000L, (data.get("client_ts") as Number).toLong())
        assertFalse(data.has("device_sid"))
        assertEquals(setOf("type", "payload", "client_ts"), data.keys().asSequence().toSet())
    }

    @Test
    fun webSocketUrlConvertsOriginSchemeAndCarriesTokenAndOptionalMid() {
        val httpUrl = RelayWire.webSocketUrl(
            endpointOrigin = "http://127.0.0.1:8080",
            token = "tok-1_A",
            deviceMid = "mid 1",
        )
        assertNotNull(httpUrl)
        assertTrue(httpUrl!!.startsWith("ws://127.0.0.1:8080/"))
        val parsedHttp = httpUrl.replaceFirst("ws://", "http://").toHttpUrl()
        assertEquals("127.0.0.1", parsedHttp.host)
        assertEquals(8080, parsedHttp.port)
        assertEquals("/api/v1/remote/ws2", parsedHttp.encodedPath)
        assertEquals("tok-1_A", parsedHttp.queryParameter("token"))
        assertEquals("mid 1", parsedHttp.queryParameter("mid"))

        val httpsUrl = RelayWire.webSocketUrl(
            endpointOrigin = "https://zcode.z.ai",
            token = "tok",
            deviceMid = null,
        )
        assertNotNull(httpsUrl)
        assertTrue(httpsUrl!!.startsWith("wss://zcode.z.ai/"))
        val parsedHttps = httpsUrl.replaceFirst("wss://", "https://").toHttpUrl()
        assertEquals("zcode.z.ai", parsedHttps.host)
        assertEquals("tok", parsedHttps.queryParameter("token"))
        assertNull(parsedHttps.queryParameter("mid"))
        assertEquals(setOf("token"), parsedHttps.queryParameterNames)
    }

    @Test
    fun tokenRequestUsesPostPathBearerAndTerminalRole() {
        val recorded = AtomicReference<CapturedRequest?>()
        val server = startServer { exchange ->
            recorded.set(capture(exchange))
            respond(exchange, 401, "")
        }
        val listener = RecordingListener()
        val client = clientFor(server, listener, jwt = "jwt-test", sid = "sid-1", mid = "mid-1")
        try {
            client.start()
            val outcome = listener.awaitState { it == RelayState.Failed(RelayFailure.AUTH_REQUIRED) }
            assertTrue("expected AUTH_REQUIRED failure, got $outcome", outcome is BinaryOutcome.Reached)
            assertEquals(RelayState.Failed(RelayFailure.AUTH_REQUIRED), client.currentState())

            val request = recorded.get()
            assertNotNull(request)
            assertEquals("POST", request!!.method)
            assertEquals("/api/v1/remote/token", request.path)
            assertEquals("Bearer jwt-test", request.authorization)
            assertTrue(request.contentType.orEmpty().startsWith("application/json"))
            val body = JSONObject(request.body)
            assertEquals("terminal", body.getString("role"))
            assertEquals(setOf("role"), body.keys().asSequence().toSet())
        } finally {
            client.stop()
        }
    }

    @Test
    fun unauthorizedTokenResponseMapsToAuthRequiredWithoutRetry() {
        val requestCount = AtomicInteger(0)
        val server = startServer { exchange ->
            requestCount.incrementAndGet()
            capture(exchange)
            respond(exchange, 401, "")
        }
        val listener = RecordingListener()
        val client = clientFor(server, listener)
        try {
            client.start()
            val outcome = listener.awaitState { it == RelayState.Failed(RelayFailure.AUTH_REQUIRED) }
            assertTrue("expected AUTH_REQUIRED failure, got $outcome", outcome is BinaryOutcome.Reached)
            assertEquals(RelayState.Failed(RelayFailure.AUTH_REQUIRED), client.currentState())

            Thread.sleep(350)
            assertEquals(1, requestCount.get())
            assertEquals(RelayState.Failed(RelayFailure.AUTH_REQUIRED), client.currentState())
            assertTrue(
                listener.states.contains(RelayState.Failed(RelayFailure.AUTH_REQUIRED)),
            )
        } finally {
            client.stop()
            Thread.sleep(100)
        }
        assertEquals(1, requestCount.get())
    }

    @Test
    fun missingOrBlankJwtFailsAuthRequiredWithoutSendingRequests() {
        val requestCount = AtomicInteger(0)
        val server = startServer { exchange ->
            requestCount.incrementAndGet()
            respond(exchange, 401, "")
        }

        val nullCredentialsListener = RecordingListener()
        val nullCredentialsClient = RelayTerminalClient(
            credentialsProvider = { null },
            listener = nullCredentialsListener,
            httpClient = freshClient(),
            meta = JSONObject().put("platform", "android"),
        )
        try {
            nullCredentialsClient.start()
            val outcome = nullCredentialsListener.awaitState {
                it == RelayState.Failed(RelayFailure.AUTH_REQUIRED)
            }
            assertTrue("expected AUTH_REQUIRED failure, got $outcome", outcome is BinaryOutcome.Reached)
            assertFalse(nullCredentialsClient.sendAppPayload(JSONObject()))
        } finally {
            nullCredentialsClient.stop()
        }

        val blankJwtListener = RecordingListener()
        val blankJwtClient = RelayTerminalClient(
            credentialsProvider = {
                TerminalCredentials(
                    jwt = "   ",
                    endpointOrigin = server.origin,
                    deviceSid = "sid-1",
                    deviceMid = "mid-1",
                )
            },
            listener = blankJwtListener,
            httpClient = freshClient(),
            meta = JSONObject().put("platform", "android"),
        )
        try {
            blankJwtClient.start()
            val outcome = blankJwtListener.awaitState {
                it == RelayState.Failed(RelayFailure.AUTH_REQUIRED)
            }
            assertTrue("expected AUTH_REQUIRED failure, got $outcome", outcome is BinaryOutcome.Reached)
        } finally {
            blankJwtClient.stop()
        }

        assertEquals(0, requestCount.get())
    }

    @Test
    fun tokenRequestTimeoutSchedulesReconnectAndRetriesWithFreshToken() {
        val requestCount = AtomicInteger(0)
        val server = startServer { exchange ->
            val count = requestCount.incrementAndGet()
            if (count == 1) {
                Thread.sleep(300)
                runCatching { respond(exchange, 500, """{"code":500,"msg":"error"}""") }
            } else {
                respond(exchange, 401, "")
            }
        }
        val listener = RecordingListener()
        val client = RelayTerminalClient(
            credentialsProvider = {
                TerminalCredentials(
                    jwt = "jwt-test",
                    endpointOrigin = server.origin,
                    deviceSid = "sid-1",
                    deviceMid = "mid-1",
                )
            },
            listener = listener,
            httpClient = freshClient(),
            meta = JSONObject().put("platform", "android"),
            tokenTimeoutMs = 80L,
        )
        try {
            client.start()
            val outcome = listener.awaitState(timeoutMs = 7_000) {
                it == RelayState.Failed(RelayFailure.AUTH_REQUIRED)
            }
            assertTrue("expected timeout reconnect then AUTH_REQUIRED, got $outcome", outcome is BinaryOutcome.Reached)
            assertTrue(listener.states.any { it is RelayState.Reconnecting })
            assertTrue("expected at least two token requests", requestCount.get() >= 2)
        } finally {
            client.stop()
        }
    }

    @Test
    fun serverErrorRetriesWithFreshTokenRequestThenStopsOnUnauthorized() {
        val requestCount = AtomicInteger(0)
        val server = startServer { exchange ->
            val count = requestCount.incrementAndGet()
            capture(exchange)
            if (count == 1) {
                respond(exchange, 500, """{"code":500,"msg":"error"}""")
            } else {
                respond(exchange, 401, "")
            }
        }
        val listener = RecordingListener()
        val client = clientFor(server, listener)
        try {
            client.start()
            val outcome = listener.awaitState(timeoutMs = 7_000) {
                it == RelayState.Failed(RelayFailure.AUTH_REQUIRED)
            }
            assertTrue("expected second request to reach AUTH_REQUIRED, got $outcome", outcome is BinaryOutcome.Reached)
            assertEquals(2, requestCount.get())
            assertTrue(listener.states.any { it is RelayState.Reconnecting })
        } finally {
            client.stop()
        }
    }

    @Test
    fun addedListenerReceivesStatesAndRemovedListenerStopsReceiving() {
        val initialListener = RecordingListener()
        val extraListener = RecordingListener()
        val client = RelayTerminalClient(
            credentialsProvider = { null },
            listener = initialListener,
            httpClient = freshClient(),
            meta = JSONObject().put("platform", "android"),
        )
        try {
            client.addListener(extraListener)
            client.start()
            val initialOutcome = initialListener.awaitState {
                it == RelayState.Failed(RelayFailure.AUTH_REQUIRED)
            }
            val extraOutcome = extraListener.awaitState {
                it == RelayState.Failed(RelayFailure.AUTH_REQUIRED)
            }
            assertTrue(initialOutcome is BinaryOutcome.Reached)
            assertTrue(extraOutcome is BinaryOutcome.Reached)

            client.removeListener(extraListener)
            val extraCountBeforeStop = extraListener.states.size
            client.stop()
            val stoppedOutcome = initialListener.awaitState { it == RelayState.Stopped }
            assertTrue(stoppedOutcome is BinaryOutcome.Reached)
            assertEquals(RelayState.Stopped, client.currentState())
            assertEquals(extraCountBeforeStop, extraListener.states.size)
            assertFalse(client.sendAppPayload(JSONObject()))
        } finally {
            client.stop()
        }
    }


    @Test
    fun kickedWindowSurvivesMatchedReconnectAndSecondKickedConflicts() {
        val server = tokenServer()
        val listener = RecordingListener()
        val factory = FakeSocketFactory()
        val client = fakeRelayClient(server, listener, factory)
        try {
            client.start()
            val first = connectSocketPaired(factory, listener, 1)
            first.listener.onMessage(first.socket, relayError("KICKED"))
            val kickedState = listener.awaitState { it is RelayState.Reconnecting }
            assertTrue(
                "expected Reconnecting after first KICKED, got $kickedState",
                kickedState is BinaryOutcome.Reached,
            )

            val second = connectSocketPaired(factory, listener, 2)
            second.listener.onFailure(second.socket, IOException("socket closed"), null)

            val third = connectSocketPaired(factory, listener, 3)
            third.listener.onMessage(third.socket, relayError("KICKED"))
            val conflict = listener.awaitState(timeoutMs = 2_000) {
                it == RelayState.Failed(RelayFailure.SESSION_CONFLICT)
            }
            assertTrue(
                "second KICKED within 60s must enter SESSION_CONFLICT, got $conflict",
                conflict is BinaryOutcome.Reached,
            )
            assertEquals(RelayState.Failed(RelayFailure.SESSION_CONFLICT), client.currentState())
        } finally {
            client.stop()
        }
    }

    @Test
    fun nonContractInboundMessagesAreDroppedWithoutTerminalFailure() {
        val server = tokenServer()
        val listener = RecordingListener()
        val factory = FakeSocketFactory()
        val client = fakeRelayClient(server, listener, factory)
        try {
            client.start()
            val entry = connectSocketPaired(factory, listener, 1)
            entry.listener.onMessage(entry.socket, "not-json")
            entry.listener.onMessage(
                entry.socket,
                """{"type":"auth_ack","device_sid":"sid-1","terminal_sid":"t1","pair_status":"matched","extra":1}""",
            )
            entry.listener.onMessage(entry.socket, "x".repeat(1_048_577))
            entry.listener.onMessage(entry.socket, "{}".encodeUtf8())

            assertTrue(listener.awaitDiagnostic { it.first == "relay-message-invalid" })
            assertTrue(listener.awaitDiagnostic { it.first == "relay-message-oversize" })
            assertTrue(listener.awaitDiagnostic { it.first == "binary-message" })
            assertEquals(RelayState.Paired, client.currentState())

            entry.listener.onMessage(
                entry.socket,
                """{"type":"pair_status_ack","terminal_sid":"t1","pair_status":"waiting"}""",
            )
            val waiting = listener.awaitState { it == RelayState.Waiting }
            assertTrue(
                "expected Waiting after ignored malformed messages, got $waiting",
                waiting is BinaryOutcome.Reached,
            )
        } finally {
            client.stop()
        }
    }

    @Test
    fun listenerCallbacksDoNotHoldClientLock() {
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val blockingListener = object : RelayTerminalListener {
            override fun onStateChanged(state: RelayState) {
                if (state == RelayState.Authenticating) {
                    callbackEntered.countDown()
                    releaseCallback.await(3, TimeUnit.SECONDS)
                }
            }

            override fun onAppPayload(payload: JSONObject) = Unit

            override fun onDiagnostic(event: String, fields: Map<String, Any?>) = Unit
        }
        val client = RelayTerminalClient(
            credentialsProvider = { null },
            listener = blockingListener,
            httpClient = freshClient(),
            meta = JSONObject().put("platform", "android"),
        )
        val startExecutor = Executors.newSingleThreadExecutor()
        val stateExecutor = Executors.newSingleThreadExecutor()
        try {
            val startFuture = startExecutor.submit { client.start() }
            assertTrue("listener callback was not invoked", callbackEntered.await(3, TimeUnit.SECONDS))
            val stateFuture = stateExecutor.submit<RelayState> { client.currentState() }
            val state = stateFuture.get(1, TimeUnit.SECONDS)
            assertNotNull(state)
            startFuture.get(2, TimeUnit.SECONDS)
        } finally {
            releaseCallback.countDown()
            startExecutor.shutdownNow()
            stateExecutor.shutdownNow()
            client.stop()
        }
    }

    private fun tokenServer(): TestServer {
        val token = "a".repeat(21) + "A"
        return startServer { exchange ->
            capture(exchange)
            respond(
                exchange,
                200,
                """{"code":0,"msg":"ok","data":{"token":"$token","expires_in":60}}""",
            )
        }
    }

    private fun fakeRelayClient(
        server: TestServer,
        listener: RecordingListener,
        factory: FakeSocketFactory,
    ): RelayTerminalClient {
        return RelayTerminalClient(
            credentialsProvider = {
                TerminalCredentials(
                    jwt = "jwt-test",
                    endpointOrigin = server.origin,
                    deviceSid = "sid-1",
                    deviceMid = "mid-1",
                )
            },
            listener = listener,
            httpClient = freshClient(),
            meta = JSONObject().put("platform", "android").put("version", "1.0"),
            webSocketFactory = factory,
            policyFactory = { RelayRetryPolicy(random = ZeroRandom) },
        )
    }

    private fun connectSocketPaired(
        factory: FakeSocketFactory,
        listener: RecordingListener,
        socketIndex: Int,
    ): FakeSocketFactory.Entry {
        val entry = factory.awaitSocketCount(socketIndex)
        entry.listener.onOpen(entry.socket, upgradeResponse(entry.socket))
        entry.listener.onMessage(
            entry.socket,
            """{"type":"auth_ack","device_sid":"sid-1","terminal_sid":"t1","pair_status":"matched"}""",
        )
        val outcome = listener.awaitState { it == RelayState.Paired }
        assertTrue("expected Paired for socket $socketIndex, got $outcome", outcome is BinaryOutcome.Reached)
        return entry
    }

    private fun relayError(code: String): String = """{"type":"error","code":"$code"}"""

    private fun upgradeResponse(socket: FakeWebSocket): Response {
        return Response.Builder()
            .request(socket.request())
            .protocol(Protocol.HTTP_1_1)
            .code(101)
            .message("Switching Protocols")
            .build()
    }

    private object ZeroRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    private class FakeWebSocket : WebSocket {
        private val request = Request.Builder().url("http://127.0.0.1:1/api/v1/remote/ws2").build()
        val sentMessages = CopyOnWriteArrayList<String>()

        override fun request(): Request = request

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            sentMessages.add(text)
            return true
        }

        override fun send(bytes: ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private class FakeSocketFactory : WebSocket.Factory {
        data class Entry(val socket: FakeWebSocket, val listener: WebSocketListener)

        val entries = CopyOnWriteArrayList<Entry>()

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val socket = FakeWebSocket()
            entries.add(Entry(socket, listener))
            return socket
        }

        fun awaitSocketCount(count: Int, timeoutMs: Long = 6_000): Entry {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val snapshot = entries.toList()
                if (snapshot.size >= count) {
                    return snapshot[count - 1]
                }
                Thread.sleep(10)
            }
            throw AssertionError("expected $count websocket(s), got ${entries.size}")
        }
    }

    private fun clientFor(
        server: TestServer,
        listener: RecordingListener,
        jwt: String = "jwt-test",
        sid: String = "sid-1",
        mid: String? = "mid-1",
    ): RelayTerminalClient {
        return RelayTerminalClient(
            credentialsProvider = {
                TerminalCredentials(
                    jwt = jwt,
                    endpointOrigin = server.origin,
                    deviceSid = sid,
                    deviceMid = mid,
                )
            },
            listener = listener,
            httpClient = freshClient(),
            meta = JSONObject().put("platform", "android").put("version", "1.0"),
        )
    }

    private fun freshClient(): OkHttpClient {
        val client = OkHttpClient()
        clients.add(client)
        return client
    }

    private class TestServer(
        private val socket: ServerSocket,
        val origin: String,
    ) {
        @Volatile
        private var running = true
        private val acceptThread = Thread {
            while (running) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                Thread { serve(client) }.apply { isDaemon = true; start() }
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun stop() {
            running = false
            runCatching { socket.close() }
        }

        private fun serve(client: Socket) {
            try {
                client.soTimeout = 5_000
                val input = BufferedInputStream(client.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = runCatching { URI(parts[1]).path }.getOrNull() ?: parts[1]
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val separator = line.indexOf(':')
                    if (separator > 0) {
                        headers[line.substring(0, separator).trim().lowercase()] =
                            line.substring(separator + 1).trim()
                    }
                }
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(length.coerceAtLeast(0))
                var offset = 0
                while (offset < body.size) {
                    val read = input.read(body, offset, body.size - offset)
                    if (read < 0) break
                    offset += read
                }
                val exchange = TestExchange(
                    socket = client,
                    requestMethod = method,
                    path = path,
                    headers = headers,
                    requestBody = ByteArrayInputStream(body.copyOf(offset)),
                )
                try {
                    handler?.invoke(exchange)
                } catch (_: Throwable) {
                    runCatching { exchange.sendResponse(500, "") }
                } finally {
                    exchange.close()
                }
            } catch (_: Throwable) {
                runCatching { client.close() }
            }
        }

        private fun readLine(input: InputStream): String? {
            val builder = StringBuilder()
            while (true) {
                val value = input.read()
                if (value < 0) return if (builder.isEmpty()) null else builder.toString()
                if (value == '\n'.code) return builder.toString().trimEnd('\r')
                builder.append(value.toChar())
            }
        }

        var handler: ((TestExchange) -> Unit)? = null
            private set

        fun onRequest(block: (TestExchange) -> Unit) {
            handler = block
        }
    }

    private class TestExchange(
        private val socket: Socket,
        val requestMethod: String,
        val path: String,
        private val headers: Map<String, String>,
        val requestBody: InputStream,
    ) {
        fun header(name: String): String? = headers[name.lowercase()]

        fun sendResponse(status: Int, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val reason = when (status) {
                200 -> "OK"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                404 -> "Not Found"
                500 -> "Internal Server Error"
                else -> "Status"
            }
            val output = socket.getOutputStream()
            val head = "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            output.write(head.toByteArray(Charsets.UTF_8))
            if (bytes.isNotEmpty()) {
                output.write(bytes)
            }
            output.flush()
        }

        fun close() {
            runCatching { socket.close() }
        }
    }

    private data class CapturedRequest(
        val method: String,
        val path: String,
        val authorization: String?,
        val contentType: String?,
        val body: String,
    )

    private fun startServer(handler: (TestExchange) -> Unit): TestServer {
        val socket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val server = TestServer(socket, "http://127.0.0.1:${socket.localPort}")
        server.onRequest(handler)
        servers.add(server)
        return server
    }

    private fun capture(exchange: TestExchange): CapturedRequest {
        val body = exchange.requestBody.use { input ->
            input.readBytes().toString(Charsets.UTF_8)
        }
        return CapturedRequest(
            method = exchange.requestMethod,
            path = exchange.path,
            authorization = exchange.header("Authorization"),
            contentType = exchange.header("Content-Type"),
            body = body,
        )
    }

    private fun respond(exchange: TestExchange, status: Int, body: String) {
        exchange.sendResponse(status, body)
    }
}
