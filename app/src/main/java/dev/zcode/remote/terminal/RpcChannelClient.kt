package dev.zcode.remote.terminal

import java.util.ArrayDeque
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout

interface RpcMessageProtocol {
    fun send(bytes: ByteArray)

    fun setOnMessage(listener: (ByteArray) -> Unit)
}

interface RpcSubscription {
    fun dispose()
}

class RpcChannelException(
    message: String,
    val errorName: String = "Error",
    val stack: String? = null,
    val passthrough: Map<String, RpcValue> = emptyMap(),
    val raw: RpcValue? = null,
    val disposeReason: String? = null,
) : Exception(message) {
    val name: String
        get() = errorName
}

class RpcChannelTimeoutException(message: String) : Exception(message)

class RpcChannelClient(private val protocol: RpcMessageProtocol) {
    private enum class State {
        Uninitialized,
        Idle,
    }

    private sealed interface Handler {
        class Promise(val continuation: CancellableContinuation<RpcValue>) : Handler

        class Event(val onEvent: (RpcValue) -> Unit) : Handler
    }

    private data class PendingSend(
        val type: Int,
        val id: Int,
        val channel: String = "",
        val name: String = "",
        val arg: RpcValue = RpcValue.Undefined,
    )

    private val lock = Any()
    private val sendLock = Any()
    private var state = State.Uninitialized
    private var isDisposed = false
    private var disposedReason: String? = null
    private var nextRequestId = 0
    private val handlers = HashMap<Int, Handler>()
    private val pendingRejections = HashMap<Int, CancellableContinuation<RpcValue>>()
    private val pendingQueue = ArrayDeque<PendingSend>()
    private val initializeWaiters = ArrayList<CancellableContinuation<Unit>>()

    init {
        protocol.setOnMessage { bytes -> handleMessage(bytes) }
    }

    suspend fun awaitInitialized(timeoutMs: Long = 15_000) {
        if (timeoutMs <= 0L) {
            var immediateError: RpcChannelException? = null
            var initialized = false
            synchronized(lock) {
                if (isDisposed) {
                    immediateError = disposedExceptionLocked()
                } else {
                    initialized = state == State.Idle
                }
            }
            immediateError?.let { throw it }
            if (initialized) return
            throw RpcChannelTimeoutException(
                "Timed out waiting for RPC channel initialization after ${timeoutMs}ms",
            )
        }
        try {
            withTimeout(timeoutMs) {
                awaitInitializedInternal()
            }
        } catch (_: TimeoutCancellationException) {
            throw RpcChannelTimeoutException(
                "Timed out waiting for RPC channel initialization after ${timeoutMs}ms",
            )
        }
    }

    suspend fun call(
        channel: String,
        command: String,
        args: List<RpcValue> = emptyList(),
    ): RpcValue {
        return suspendCancellableCoroutine { continuation ->
            var immediateFailure: RpcChannelException? = null
            var id = -1
            var immediateSend: PendingSend? = null
            synchronized(lock) {
                if (isDisposed) {
                    immediateFailure = disposedExceptionLocked()
                } else {
                    id = nextRequestId
                    nextRequestId += 1
                    pendingRejections[id] = continuation
                    val request = PendingSend(
                        type = REQUEST_TYPE_PROMISE,
                        id = id,
                        channel = channel,
                        name = command,
                        arg = RpcValue.Arr(args),
                    )
                    if (state == State.Idle) {
                        handlers[id] = Handler.Promise(continuation)
                        immediateSend = request
                    } else {
                        pendingQueue.addLast(request)
                    }
                }
            }
            if (immediateFailure != null) {
                continuation.resumeWithException(immediateFailure!!)
                return@suspendCancellableCoroutine
            }
            immediateSend?.let { sendQueued(it) }
            continuation.invokeOnCancellation {
                handleCallCancellation(id)
            }
        }
    }

    fun listen(
        channel: String,
        event: String,
        arg: RpcValue = RpcValue.Undefined,
        onEvent: (RpcValue) -> Unit,
    ): RpcSubscription {
        var subscription: EventSubscription? = null
        var immediateSend: PendingSend? = null
        synchronized(lock) {
            if (isDisposed) return NoopSubscription
            val id = nextRequestId
            nextRequestId += 1
            subscription = EventSubscription(id)
            handlers[id] = Handler.Event(onEvent)
            val request = PendingSend(
                type = REQUEST_TYPE_EVENT_LISTEN,
                id = id,
                channel = channel,
                name = event,
                arg = arg,
            )
            if (state == State.Idle) {
                immediateSend = request
            } else {
                pendingQueue.addLast(request)
            }
        }
        immediateSend?.let { sendQueued(it) }
        return subscription!!
    }

    fun dispose(reason: String? = null, disposeReason: String? = null) {
        val rejection = RpcChannelException(
            message = reason ?: "ChannelClient disposed",
            errorName = if (reason == null) "ConnectionClosed" else "Error",
            disposeReason = disposeReason,
        )
        var pending: List<CancellableContinuation<RpcValue>> = emptyList()
        var waiters: List<CancellableContinuation<Unit>> = emptyList()
        synchronized(lock) {
            if (isDisposed) return
            isDisposed = true
            disposedReason = disposeReason
            pending = pendingRejections.values.toList()
            pendingRejections.clear()
            handlers.clear()
            pendingQueue.clear()
            waiters = initializeWaiters.toList()
            initializeWaiters.clear()
        }
        // 等待已在发送中的帧落盘，确保 dispose 返回后不再产生新帧
        synchronized(sendLock) {}
        pending.forEach { resumeFailure(it, rejection) }
        waiters.forEach { resumeFailure(it, rejection) }
    }

    private suspend fun awaitInitializedInternal() {
        suspendCancellableCoroutine<Unit> { continuation ->
            var immediateError: RpcChannelException? = null
            var initialized = false
            var waiting = false
            synchronized(lock) {
                if (isDisposed) {
                    immediateError = disposedExceptionLocked()
                } else if (state == State.Idle) {
                    initialized = true
                } else {
                    initializeWaiters.add(continuation)
                    waiting = true
                }
            }
            if (waiting) {
                continuation.invokeOnCancellation {
                    synchronized(lock) {
                        initializeWaiters.removeAll { it === continuation }
                    }
                }
            }
            if (immediateError != null) {
                continuation.resumeWithException(immediateError!!)
            } else if (initialized) {
                continuation.resume(Unit)
            }
        }
    }

    private fun handleCallCancellation(id: Int) {
        var sendCancel = false
        synchronized(lock) {
            if (!pendingRejections.containsKey(id)) return
            pendingRejections.remove(id)
            handlers.remove(id)
            sendCancel = !isDisposed
        }
        if (sendCancel) {
            sendFrame(encodeCancelOrDispose(REQUEST_TYPE_PROMISE_CANCEL, id))
        }
    }

    private fun handleMessage(bytes: ByteArray) {
        val values = try {
            VqlCodec.deserializeValues(bytes)
        } catch (_: Exception) {
            return
        }
        if (values.isEmpty()) return
        val header = values[0] as? RpcValue.Arr ?: return
        val type = (header.values.getOrNull(0) as? RpcValue.IntValue)?.value ?: return
        when (type) {
            RESPONSE_TYPE_INITIALIZE -> handleInitialize()
            RESPONSE_TYPE_PROMISE_SUCCESS,
            RESPONSE_TYPE_PROMISE_ERROR,
            RESPONSE_TYPE_PROMISE_ERROR_OBJ,
            RESPONSE_TYPE_EVENT_FIRE,
            RESPONSE_TYPE_EVENT_ERROR,
            -> {
                val id = (header.values.getOrNull(1) as? RpcValue.IntValue)?.value ?: return
                val body = values.getOrNull(1) ?: return
                handleResponse(type, id, body)
            }
            else -> Unit
        }
    }

    private fun handleInitialize() {
        var queued: List<PendingSend> = emptyList()
        var waiters: List<CancellableContinuation<Unit>> = emptyList()
        var accepted = false
        synchronized(lock) {
            if (isDisposed) return
            if (state == State.Uninitialized) {
                state = State.Idle
                accepted = true
                queued = pendingQueue.toList()
                pendingQueue.clear()
                for (request in queued) {
                    if (request.type == REQUEST_TYPE_PROMISE) {
                        val continuation = pendingRejections[request.id]
                        if (continuation != null) {
                            handlers[request.id] = Handler.Promise(continuation)
                        }
                    }
                }
                waiters = initializeWaiters.toList()
                initializeWaiters.clear()
            }
        }
        if (!accepted) return
        queued.forEach { sendQueued(it) }
        waiters.forEach { resumeSuccess(it, Unit) }
    }

    private fun handleResponse(type: Int, id: Int, body: RpcValue) {
        var promiseContinuation: CancellableContinuation<RpcValue>? = null
        var promiseSuccess: RpcValue = RpcValue.Undefined
        var promiseFailure: RpcChannelException? = null
        var eventCallback: ((RpcValue) -> Unit)? = null
        synchronized(lock) {
            if (isDisposed) return
            val handler = handlers[id] ?: return
            when (type) {
                RESPONSE_TYPE_PROMISE_SUCCESS -> if (handler is Handler.Promise) {
                    handlers.remove(id)
                    pendingRejections.remove(id)
                    promiseContinuation = handler.continuation
                    promiseSuccess = body
                }
                RESPONSE_TYPE_PROMISE_ERROR -> if (handler is Handler.Promise) {
                    handlers.remove(id)
                    pendingRejections.remove(id)
                    promiseContinuation = handler.continuation
                    promiseFailure = buildPromiseError(body)
                }
                RESPONSE_TYPE_PROMISE_ERROR_OBJ -> if (handler is Handler.Promise) {
                    handlers.remove(id)
                    pendingRejections.remove(id)
                    promiseContinuation = handler.continuation
                    promiseFailure = buildPromiseErrorObject(body)
                }
                RESPONSE_TYPE_EVENT_FIRE -> if (handler is Handler.Event) {
                    eventCallback = handler.onEvent
                }
                RESPONSE_TYPE_EVENT_ERROR -> if (handler is Handler.Event) {
                    handlers.remove(id)
                }
            }
        }
        val continuation = promiseContinuation
        if (continuation != null) {
            val failure = promiseFailure
            if (failure != null) {
                resumeFailure(continuation, failure)
            } else {
                resumeSuccess(continuation, promiseSuccess)
            }
            return
        }
        val callback = eventCallback
        if (callback != null) {
            try {
                callback.invoke(body)
            } catch (_: Exception) {
            }
        }
    }

    private fun sendQueued(request: PendingSend) {
        synchronized(sendLock) {
            val activeBeforeEncode = synchronized(lock) {
                !isDisposed && isQueuedEntryActiveLocked(request)
            }
            if (!activeBeforeEncode) return
            val bytes = try {
                if (request.type == REQUEST_TYPE_PROMISE || request.type == REQUEST_TYPE_EVENT_LISTEN) {
                    encodeRequest(request.type, request.id, request.channel, request.name, request.arg)
                } else {
                    return
                }
            } catch (_: Exception) {
                return
            }
            val activeBeforeSend = synchronized(lock) {
                !isDisposed && isQueuedEntryActiveLocked(request)
            }
            if (!activeBeforeSend) return
            sendBytesLocked(bytes)
        }
    }

    private fun sendFrame(bytes: ByteArray) {
        synchronized(sendLock) {
            val disposed = synchronized(lock) { isDisposed }
            if (disposed) return
            sendBytesLocked(bytes)
        }
    }

    private fun sendBytesLocked(bytes: ByteArray) {
        try {
            protocol.send(bytes)
        } catch (_: Exception) {
        }
    }

    private fun isQueuedEntryActiveLocked(request: PendingSend): Boolean =
        when (request.type) {
            REQUEST_TYPE_PROMISE ->
                pendingRejections.containsKey(request.id) && handlers[request.id] is Handler.Promise
            REQUEST_TYPE_EVENT_LISTEN -> handlers[request.id] is Handler.Event
            else -> false
        }

    private fun encodeRequest(
        type: Int,
        id: Int,
        channel: String,
        name: String,
        arg: RpcValue,
    ): ByteArray {
        val header = RpcValue.Arr(
            listOf(
                RpcValue.IntValue(type),
                RpcValue.IntValue(id),
                RpcValue.Str(channel),
                RpcValue.Str(name),
            ),
        )
        return VqlCodec.serializeValues(listOf(header, arg))
    }

    private fun encodeCancelOrDispose(type: Int, id: Int): ByteArray {
        val header = RpcValue.Arr(
            listOf(
                RpcValue.IntValue(type),
                RpcValue.IntValue(id),
            ),
        )
        return VqlCodec.serializeValues(listOf(header, RpcValue.Undefined))
    }

    private fun buildPromiseError(body: RpcValue): RpcChannelException {
        val fields = (body as? RpcValue.Obj)?.fields ?: emptyMap()
        val message = (fields["message"] as? RpcValue.Str)?.value ?: "Remote RPC error"
        val name = (fields["name"] as? RpcValue.Str)?.value ?: "Error"
        val stack = when (val rawStack = fields["stack"]) {
            is RpcValue.Arr -> rawStack.values.joinToString("\n") { entry ->
                when (entry) {
                    is RpcValue.Str -> entry.value
                    RpcValue.Null, RpcValue.Undefined -> ""
                    is RpcValue.IntValue -> entry.value.toString()
                    is RpcValue.LongValue -> entry.value.toString()
                    is RpcValue.DoubleValue -> entry.value.toString()
                    is RpcValue.Bool -> entry.value.toString()
                    else -> entry.toString()
                }
            }
            else -> null
        }
        val passthrough = LinkedHashMap<String, RpcValue>()
        for (key in PASSTHROUGH_KEYS) {
            val value = fields[key] ?: continue
            if (value === RpcValue.Undefined) continue
            passthrough[key] = value
        }
        return RpcChannelException(
            message = message,
            errorName = name,
            stack = stack,
            passthrough = passthrough,
        )
    }

    private fun buildPromiseErrorObject(body: RpcValue): RpcChannelException {
        val message = (body as? RpcValue.Str)?.value ?: "Remote RPC error object"
        return RpcChannelException(message = message, raw = body)
    }

    private fun <T> resumeSuccess(continuation: CancellableContinuation<T>, value: T) {
        continuation.resume(value)
    }

    private fun <T> resumeFailure(continuation: CancellableContinuation<T>, error: Throwable) {
        continuation.resumeWithException(error)
    }

    private fun disposedExceptionLocked(): RpcChannelException =
        RpcChannelException("ChannelClient is disposed", disposeReason = disposedReason)

    private inner class EventSubscription(private val id: Int) : RpcSubscription {
        private var disposed = false

        override fun dispose() {
            var frame: ByteArray? = null
            synchronized(lock) {
                if (disposed) return
                disposed = true
                handlers.remove(id)
                if (!isDisposed) {
                    frame = encodeCancelOrDispose(REQUEST_TYPE_EVENT_DISPOSE, id)
                }
            }
            frame?.let { sendFrame(it) }
        }
    }

    private object NoopSubscription : RpcSubscription {
        override fun dispose() = Unit
    }

    private companion object {
        const val REQUEST_TYPE_PROMISE = 100
        const val REQUEST_TYPE_PROMISE_CANCEL = 101
        const val REQUEST_TYPE_EVENT_LISTEN = 102
        const val REQUEST_TYPE_EVENT_DISPOSE = 103

        const val RESPONSE_TYPE_INITIALIZE = 200
        const val RESPONSE_TYPE_PROMISE_SUCCESS = 201
        const val RESPONSE_TYPE_PROMISE_ERROR = 202
        const val RESPONSE_TYPE_PROMISE_ERROR_OBJ = 203
        const val RESPONSE_TYPE_EVENT_FIRE = 204
        const val RESPONSE_TYPE_EVENT_ERROR = 205

        val PASSTHROUGH_KEYS = listOf(
            "code",
            "kind",
            "status",
            "retryAfterMs",
            "data",
            "detail",
            "details",
            "taskId",
            "traceId",
            "retryable",
            "profileId",
        )
    }
}
