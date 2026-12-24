package dev.zcode.remote.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import dev.zcode.remote.BuildConfig
import dev.zcode.remote.InstanceStore
import dev.zcode.remote.MainActivity
import dev.zcode.remote.Notifier
import dev.zcode.remote.R
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

internal const val SESSION_RESTART_BASE_DELAY_MS = 1_000L
internal const val SESSION_RESTART_MAX_DELAY_MS = 10_000L
internal const val MAX_SESSION_RESTART_ATTEMPTS = 5

internal class SessionRestartBudget(
    private val maxAttempts: Int = MAX_SESSION_RESTART_ATTEMPTS,
    private val baseDelayMs: Long = SESSION_RESTART_BASE_DELAY_MS,
    private val maxDelayMs: Long = SESSION_RESTART_MAX_DELAY_MS,
) {
    private var attempts = 0

    /** 记录一次可恢复故障并返回下次重启延迟，预算耗尽返回 null */
    @Synchronized
    fun onRecoverableFault(): Long? {
        if (attempts >= maxAttempts) {
            return null
        }
        attempts += 1
        val shift = (attempts - 1).coerceAtMost(30)
        return minOf(maxDelayMs, baseDelayMs shl shift)
    }

    // 成功 snapshot 不重置预算，避免 post-snapshot 持续故障退化为无界重启循环
    @Synchronized
    fun onSnapshotObserved() = Unit

    @Synchronized
    fun onRelayReconnect() {
        attempts = 0
    }

    @Synchronized
    fun onObservationStarted() {
        attempts = 0
    }

    @Synchronized
    fun currentAttempts(): Int = attempts
}

internal val TRANSIENT_TERMINAL_SESSION_FAILURE_REASONS = setOf(
    "relay-unavailable",
    "desktop-disconnected",
    "desktop-bootstrap-timeout",
    "connection-recovery-timeout",
)

internal val FATAL_TERMINAL_SESSION_FAILURE_REASONS = setOf(
    "protocol-error",
    "session-conflict",
    "session-expired",
    "session-not-found",
    "workspace-closed",
    "invalid-mobile-connection",
    "unsupported-action",
    "unexpected-error",
    "auth-required",
)

internal fun isFatalTerminalSessionFailure(error: Throwable): Boolean {
    if (error !is RemoteControlSessionException) {
        return true
    }
    return error.reason !in TRANSIENT_TERMINAL_SESSION_FAILURE_REASONS
}

internal fun isFatalObserverFaultReason(reason: String): Boolean =
    reason in FATAL_TERMINAL_SESSION_FAILURE_REASONS

class NativeTerminalService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var destroyed = false
    private var observationRequested = false
    private var observationActive = false
    private var observationGeneration = 0L
    private var sessionRunId = 0L
    private var observationJob: Job? = null
    private var sessionJob: Job? = null
    private var sessionRestartJob: Job? = null
    private var sessionRestartScheduledRunId = 0L
    private val sessionRestartBudget = SessionRestartBudget()
    private var relay: RelayTerminalClient? = null
    private var relayListener: RelayTerminalListener? = null
    private var sessionClient: RemoteControlSessionClient? = null
    private var observer: SessionsIndexObserver? = null
    private var instanceId: String = ""
    private var instanceName: String = ""

    override fun onCreate() {
        super.onCreate()
        synchronized(instanceLock) {
            instance = this
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        applyInstanceExtras(intent)
        if (!ensureForegroundNotification()) {
            stopSelfSafely()
            return START_NOT_STICKY
        }
        if (!Notifier.canPost(applicationContext)) {
            deactivateObservation()
            stopSelfSafely()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_OBSERVE -> {
                val requested = synchronized(instanceLock) { processObservationRequested }
                if (requested) {
                    synchronized(lock) {
                        observationRequested = true
                    }
                    beginObservation()
                }
            }
            ACTION_PREPARE -> deactivateObservation()
            else -> deactivateObservation()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        synchronized(lock) {
            destroyed = true
            observationRequested = false
        }
        mainHandler.removeCallbacksAndMessages(null)
        stopObservation()
        runCatching { serviceScope.cancel() }
        synchronized(instanceLock) {
            processObservationRequested = false
            if (instance === this) {
                instance = null
            }
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int) {
        handleTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout()
    }

    private fun handleTimeout() {
        deactivateObservation()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelfSafely()
    }

    private fun applyInstanceExtras(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_INSTANCE_ID)?.trim().orEmpty()
        if (id.isEmpty()) {
            return
        }
        val name = intent?.getStringExtra(EXTRA_INSTANCE_NAME)?.trim().orEmpty()
        synchronized(lock) {
            instanceId = id
            instanceName = name
        }
    }

    private fun updateInstance(id: String, name: String) {
        synchronized(lock) {
            instanceId = id.trim()
            instanceName = name.trim()
        }
    }

    private fun requestObservationStart(): Boolean {
        synchronized(lock) {
            if (destroyed) {
                return false
            }
            observationRequested = true
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return applyObservationRequest()
        }
        mainHandler.post {
            applyObservationRequest()
        }
        return true
    }

    private fun applyObservationRequest(): Boolean {
        val shouldStart = synchronized(lock) {
            !destroyed && observationRequested
        }
        if (!shouldStart || !isProcessObservationRequested()) {
            synchronized(lock) {
                if (!observationActive) {
                    observationRequested = false
                }
            }
            return false
        }
        if (!ensureForegroundNotification()) {
            deactivateObservation()
            stopSelfSafely()
            return false
        }
        if (!Notifier.canPost(applicationContext)) {
            deactivateObservation()
            stopSelfSafely()
            return false
        }
        beginObservation()
        return true
    }

    private fun deactivateObservation() {
        synchronized(lock) {
            observationRequested = false
        }
        synchronized(instanceLock) {
            processObservationRequested = false
        }
        // 前台/页面关闭时立即断开 relay 与订阅，只保留预启动的前台服务壳
        stopObservation()
    }

    private fun beginObservation() {
        val generation: Long
        synchronized(lock) {
            if (destroyed || observationActive || !observationRequested) {
                return
            }
            observationActive = true
            observationGeneration += 1
            generation = observationGeneration
            sessionRestartBudget.onObservationStarted()
        }
        if (!isProcessObservationRequested()) {
            synchronized(lock) {
                if (!destroyed && observationActive && observationGeneration == generation) {
                    observationActive = false
                    observationRequested = false
                }
            }
            return
        }
        val job = serviceScope.launch {
            runObservation(generation)
        }
        synchronized(lock) {
            if (observationActive && observationGeneration == generation) {
                observationJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun isProcessObservationRequested(): Boolean =
        synchronized(instanceLock) { processObservationRequested }

    private suspend fun runObservation(generation: Long) {
        try {
            if (!Notifier.canPost(applicationContext)) {
                failObservation(generation)
                return
            }
            val store = CredentialStore(applicationContext)
            if (store.load() == null) {
                ProcessNotificationBaseline.reset()
                failObservation(generation)
                return
            }
            val listener = ServiceRelayListener(generation)
            val client = RelayTerminalClient(
                context = applicationContext,
                credentialsProvider = { store.load() },
                listener = listener,
            )
            var installed = false
            synchronized(lock) {
                if (observationActive && observationGeneration == generation && relay == null) {
                    relay = client
                    relayListener = listener
                    installed = true
                    // 安装与启动同临界区，避免 stopObservation 取走 client 后 start 形成幽灵连接
                    client.start()
                }
            }
            if (!installed) {
                runCatching { client.removeListener(listener) }
                runCatching { client.stop() }
                return
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            failObservation(generation)
        }
    }

    private fun startSessionRun(expectedGeneration: Long) {
        val runId: Long
        synchronized(lock) {
            if (!observationActive || observationGeneration != expectedGeneration) {
                return
            }
            if (sessionJob?.isActive == true || sessionClient != null || observer != null) {
                return
            }
            sessionRestartJob = null
            sessionRunId += 1
            runId = sessionRunId
        }
        val job = serviceScope.launch {
            runSession(expectedGeneration, runId)
        }
        synchronized(lock) {
            if (observationActive && observationGeneration == expectedGeneration &&
                sessionRunId == runId
            ) {
                sessionJob = job
            } else {
                job.cancel()
            }
        }
    }

    private suspend fun runSession(expectedGeneration: Long, runId: Long) {
        try {
            val credentials = CredentialStore(applicationContext).load()
            if (credentials == null) {
                ProcessNotificationBaseline.reset()
                failObservation(expectedGeneration)
                return
            }
            val relayClient: RelayTerminalClient
            val targetInstanceId: String
            synchronized(lock) {
                if (!observationActive || observationGeneration != expectedGeneration ||
                    sessionRunId != runId
                ) {
                    return
                }
                relayClient = relay ?: return
                targetInstanceId = instanceId
            }
            val prepared = ProcessNotificationBaseline.prepare(targetInstanceId, credentials)
            val session = RemoteControlSessionClient(
                relay = relayClient,
                terminalClientSessionId = UUID.randomUUID().toString(),
            )
            if (!installSessionClient(expectedGeneration, runId, session)) {
                runCatching { session.disconnect() }
                return
            }
            val workspaceList = session.listWorkspaces()
            if (!isRunCurrent(expectedGeneration, runId)) {
                return
            }
            val workspaceKey = selectBridgeableWorkspaceKey(workspaceList)
            if (workspaceKey == null) {
                // activeWorkspaceKey 缺省或目标不可 bridge 时不打开 bridge，不认领 terminal owner
                failObservation(expectedGeneration, expectedRunId = runId)
                return
            }
            // 先确认存在可 bridge 活跃工作区，再 bootstrap 认领 owner，避免无工作区时结束官方页面 owner
            session.bootstrap()
            if (!isRunCurrent(expectedGeneration, runId)) {
                return
            }
            val bridge = session.openBridge(
                workspaceKey = workspaceKey,
                taskId = null,
                recoveryId = UUID.randomUUID().toString(),
            )
            if (!isRunCurrent(expectedGeneration, runId)) {
                return
            }
            val listener = ObserverListener(
                expectedGeneration = expectedGeneration,
                runId = runId,
                prepared = prepared,
            )
            val indexObserver = SessionsIndexObserver(bridge, session, listener)
            if (!installObserver(expectedGeneration, runId, indexObserver)) {
                runCatching { indexObserver.stop() }
                return
            }
            indexObserver.start()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            handleSessionFailure(expectedGeneration, runId, error)
        }
    }

    private fun handleSessionFailure(
        expectedGeneration: Long,
        runId: Long,
        error: Throwable,
    ) {
        val relayClient: RelayTerminalClient? = synchronized(lock) {
            if (!observationActive || observationGeneration != expectedGeneration ||
                sessionRunId != runId
            ) {
                return
            }
            relay
        }
        val relayState = relayClient?.currentState() ?: return
        if (relayState != RelayState.Paired) {
            stopSessionRun(expectedRunId = runId)
            return
        }
        if (isFatalTerminalSessionFailure(error)) {
            failObservation(expectedGeneration, expectedRunId = runId)
            return
        }
        scheduleSessionRestart(
            expectedGeneration = expectedGeneration,
            expectedRunId = runId,
            reason = error.message ?: error.javaClass.simpleName,
        )
    }

    // 观察期间出现桥接失效/错误时按新 bridge identity 有界重建会话，避免静默停摆或直接永久停止服务
    private fun scheduleSessionRestart(
        expectedGeneration: Long,
        expectedRunId: Long?,
        reason: String,
    ) {
        var delayMs = 0L
        var failed = false
        synchronized(lock) {
            if (destroyed || !observationActive || observationGeneration != expectedGeneration) {
                return
            }
            if (expectedRunId != null && sessionRunId != expectedRunId) {
                return
            }
            if (relay?.currentState() != RelayState.Paired) {
                return
            }
            // 同一运行实例可能同时收到会话异常与观察器 fault，只允许一个重启调度
            if (expectedRunId != null && sessionRestartScheduledRunId == expectedRunId) {
                return
            }
            if (expectedRunId != null) {
                sessionRestartScheduledRunId = expectedRunId
            }
            val nextDelayMs = sessionRestartBudget.onRecoverableFault()
            if (nextDelayMs == null) {
                failed = true
            } else {
                delayMs = nextDelayMs
            }
        }
        if (failed) {
            failObservation(expectedGeneration, expectedRunId = expectedRunId)
            return
        }
        if (BuildConfig.DEBUG) {
            safeLog("session-restart delay=$delayMs reason=$reason")
        }
        stopSessionRun(expectedRunId = expectedRunId)
        val job = serviceScope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            val canStart = synchronized(lock) {
                !destroyed && observationActive && observationGeneration == expectedGeneration &&
                    relay?.currentState() == RelayState.Paired
            }
            if (canStart) {
                startSessionRun(expectedGeneration)
            }
        }
        synchronized(lock) {
            if (observationActive && observationGeneration == expectedGeneration) {
                sessionRestartJob?.cancel()
                sessionRestartJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun resetSessionRestartAttempts(expectedGeneration: Long) {
        synchronized(lock) {
            if (observationActive && observationGeneration == expectedGeneration) {
                sessionRestartBudget.onRelayReconnect()
            }
        }
    }

    private fun installSessionClient(
        expectedGeneration: Long,
        runId: Long,
        client: RemoteControlSessionClient,
    ): Boolean = synchronized(lock) {
        if (!observationActive || observationGeneration != expectedGeneration ||
            sessionRunId != runId
        ) {
            false
        } else {
            sessionClient = client
            true
        }
    }

    private fun installObserver(
        expectedGeneration: Long,
        runId: Long,
        indexObserver: SessionsIndexObserver,
    ): Boolean = synchronized(lock) {
        if (!observationActive || observationGeneration != expectedGeneration ||
            sessionRunId != runId
        ) {
            false
        } else {
            observer = indexObserver
            true
        }
    }

    private fun isRunCurrent(expectedGeneration: Long, runId: Long): Boolean =
        synchronized(lock) {
            observationActive &&
                observationGeneration == expectedGeneration &&
                sessionRunId == runId
        }

    private fun stopSessionRun(expectedRunId: Long? = null) {
        var job: Job? = null
        var restartJob: Job? = null
        var observerToStop: SessionsIndexObserver? = null
        var clientToDisconnect: RemoteControlSessionClient? = null
        synchronized(lock) {
            if (expectedRunId != null && sessionRunId != expectedRunId) {
                return
            }
            sessionRunId += 1
            job = sessionJob
            sessionJob = null
            restartJob = sessionRestartJob
            sessionRestartJob = null
            observerToStop = observer
            observer = null
            clientToDisconnect = sessionClient
            sessionClient = null
        }
        restartJob?.cancel()
        job?.cancel()
        observerToStop?.let { runCatching { it.stop() } }
        clientToDisconnect?.let { runCatching { it.disconnect() } }
    }

    private fun failObservation(expectedGeneration: Long, expectedRunId: Long? = null) {
        val shouldFail = synchronized(lock) {
            observationActive && observationGeneration == expectedGeneration &&
                (expectedRunId == null || sessionRunId == expectedRunId)
        }
        if (!shouldFail) {
            return
        }
        serviceScope.launch {
            val relayToCheck = synchronized(lock) {
                if (!observationActive || observationGeneration != expectedGeneration ||
                    (expectedRunId != null && sessionRunId != expectedRunId)
                ) {
                    return@launch
                }
                relay
            }
            if (expectedRunId != null && relayToCheck?.currentState() != RelayState.Paired) {
                return@launch
            }
            val stillCurrent = synchronized(lock) {
                observationActive && observationGeneration == expectedGeneration &&
                    (expectedRunId == null || sessionRunId == expectedRunId)
            }
            if (!stillCurrent) {
                return@launch
            }
            stopObservation()
            stopSelfSafely()
        }
    }

    private fun stopObservation() {
        synchronized(instanceLock) {
            processObservationRequested = false
        }
        var job: Job? = null
        var runJob: Job? = null
        var restartJob: Job? = null
        var observerToStop: SessionsIndexObserver? = null
        var clientToDisconnect: RemoteControlSessionClient? = null
        var relayToStop: RelayTerminalClient? = null
        var listenerToRemove: RelayTerminalListener? = null
        synchronized(lock) {
            observationRequested = false
            observationActive = false
            observationGeneration += 1
            sessionRunId += 1
            sessionRestartScheduledRunId = 0L
            sessionRestartBudget.onObservationStarted()
            job = observationJob
            observationJob = null
            runJob = sessionJob
            sessionJob = null
            restartJob = sessionRestartJob
            sessionRestartJob = null
            observerToStop = observer
            observer = null
            clientToDisconnect = sessionClient
            sessionClient = null
            relayToStop = relay
            relay = null
            listenerToRemove = relayListener
            relayListener = null
        }
        job?.cancel()
        runJob?.cancel()
        restartJob?.cancel()
        observerToStop?.let { runCatching { it.stop() } }
        clientToDisconnect?.let { runCatching { it.disconnect() } }
        listenerToRemove?.let { listener ->
            relayToStop?.let { runCatching { it.removeListener(listener) } }
        }
        relayToStop?.let { runCatching { it.stop() } }
        ProcessNotificationBaseline.clearObservationBaseline()
    }

    private fun ensureForegroundNotification(): Boolean {
        return try {
            ensureNotificationChannel()
            val notification = buildPersistentNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) {
                safeLog("startForeground failed: ${error.javaClass.simpleName}")
            }
            false
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) {
            return
        }
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.native_observer_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.native_observer_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildPersistentNotification(): Notification {
        val openRemote = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pendingIntent = PendingIntent.getActivity(
            this,
            CONTENT_INTENT_REQUEST_CODE,
            openRemote,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_computer)
            .setContentTitle(getString(R.string.native_observer_title))
            .setContentText(getString(R.string.native_observer_text))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(Notification.PRIORITY_LOW)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun showNotifications(notifications: List<TaskNotification>) {
        if (notifications.isEmpty()) {
            return
        }
        val (targetInstanceId, targetInstanceName) = synchronized(lock) {
            instanceId to instanceName
        }
        if (targetInstanceId.isEmpty()) {
            return
        }
        for (notification in notifications) {
            runCatching {
                val context = applicationContext
                InstanceStore.markDone(context, targetInstanceId)
                Notifier.post(
                    context = context,
                    instanceId = targetInstanceId,
                    instanceName = targetInstanceName.ifEmpty { targetInstanceId },
                    outcome = outcomeFor(notification.kind),
                    sessionTitle = notification.sessionTitle,
                )
            }.onFailure { error ->
                if (BuildConfig.DEBUG) {
                    safeLog("notification failed: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun outcomeFor(kind: TaskNotificationKind): String = when (kind) {
        TaskNotificationKind.APPROVAL -> "needsPermission"
        TaskNotificationKind.QUESTION -> "needsInput"
        TaskNotificationKind.PLAN -> "plan"
        TaskNotificationKind.TASK_COMPLETED -> "completed"
        TaskNotificationKind.TASK_FAILED -> "failed"
    }

    private fun isObservationActive(): Boolean = synchronized(lock) {
        !destroyed && observationActive
    }

    private fun stopSelfSafely() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { stopSelf() }
        } else {
            mainHandler.post {
                runCatching { stopSelf() }
            }
        }
    }

    private fun safeLog(message: String) {
        if (BuildConfig.DEBUG) {
            runCatching { Log.d(LOG_TAG, message) }
        }
    }

    private inner class ServiceRelayListener(
        private val expectedGeneration: Long,
    ) : RelayTerminalListener {
        override fun onStateChanged(state: RelayState) {
            val current = synchronized(lock) {
                observationActive && observationGeneration == expectedGeneration
            }
            if (!current) {
                return
            }
            when (state) {
                RelayState.Paired -> startSessionRun(expectedGeneration)
                is RelayState.Failed -> {
                    if (state.failure == RelayFailure.AUTH_REQUIRED) {
                        ProcessNotificationBaseline.reset()
                    }
                    failObservation(expectedGeneration)
                }
                is RelayState.Reconnecting,
                RelayState.Authenticating,
                RelayState.Waiting,
                RelayState.Stopped,
                -> {
                    resetSessionRestartAttempts(expectedGeneration)
                    stopSessionRun()
                }
                RelayState.Idle -> Unit
            }
        }

        override fun onAppPayload(payload: JSONObject) = Unit

        override fun onDiagnostic(event: String, fields: Map<String, Any?>) = Unit
    }

    private inner class ObserverListener(
        private val expectedGeneration: Long,
        private val runId: Long,
        private val prepared: ProcessNotificationBaseline.Prepared,
    ) : SessionsIndexListener {
        private val snapshotLock = Any()
        private var firstSnapshot = true

        override fun onSnapshot(sessions: List<SessionStatus>, reconnect: Boolean) {
            synchronized(snapshotLock) {
                if (!isRunCurrent(expectedGeneration, runId)) {
                    return
                }
                sessionRestartBudget.onSnapshotObserved()
                val effectiveReconnect = if (firstSnapshot) {
                    prepared.hasExistingBaseline
                } else {
                    reconnect
                }
                firstSnapshot = false
                val notifications = prepared.classifier.onSnapshot(sessions, effectiveReconnect)
                ProcessNotificationBaseline.markBaselineEstablished(prepared.signature)
                showNotifications(notifications)
            }
        }

        override fun onUpserted(session: SessionStatus) {
            synchronized(snapshotLock) {
                if (!isRunCurrent(expectedGeneration, runId)) {
                    return
                }
                showNotifications(prepared.classifier.onUpserted(session))
            }
        }

        override fun onRemoved(sessionId: String) {
            synchronized(snapshotLock) {
                if (!isRunCurrent(expectedGeneration, runId)) {
                    return
                }
                prepared.classifier.onRemoved(sessionId)
            }
        }

        override fun onInteractionResolved(sessionId: String, interactionId: String) {
            synchronized(snapshotLock) {
                if (!isRunCurrent(expectedGeneration, runId)) {
                    return
                }
                prepared.classifier.onInteractionResolved(sessionId, interactionId)
            }
        }

        override fun onFault(reason: String) {
            if (!isRunCurrent(expectedGeneration, runId)) {
                return
            }
            serviceScope.launch {
                if (isFatalObserverFaultReason(reason)) {
                    failObservation(expectedGeneration, expectedRunId = runId)
                } else {
                    scheduleSessionRestart(
                        expectedGeneration = expectedGeneration,
                        expectedRunId = runId,
                        reason = reason,
                    )
                }
            }
        }
    }

    companion object {
        private const val LOG_TAG = "ZcodeNativeTerminal"
        private const val CHANNEL_ID = "zcode_native_terminal_observer"
        private const val NOTIFICATION_ID = 1002
        private const val CONTENT_INTENT_REQUEST_CODE = 1003
        private const val ACTION_PREPARE = "dev.zcode.remote.terminal.action.PREPARE"
        private const val ACTION_OBSERVE = "dev.zcode.remote.terminal.action.OBSERVE"
        private const val EXTRA_INSTANCE_ID = "dev.zcode.remote.terminal.extra.INSTANCE_ID"
        private const val EXTRA_INSTANCE_NAME = "dev.zcode.remote.terminal.extra.INSTANCE_NAME"

        private val instanceLock = Any()
        private var instance: NativeTerminalService? = null
        // 取消尚未创建的 ACTION_OBSERVE 启动与并发停止竞态
        private var processObservationRequested = false

        private fun serviceIntent(
            context: Context,
            action: String,
            instanceId: String,
            instanceName: String,
        ): Intent = Intent(context, NativeTerminalService::class.java)
            .setAction(action)
            .putExtra(EXTRA_INSTANCE_ID, instanceId)
            .putExtra(EXTRA_INSTANCE_NAME, instanceName)

        // Android 12+ 禁止后台启动前台服务，因此在前台远控页打开时预先进入前台但不建立 relay 连接
        fun prepare(context: Context, instanceId: String, instanceName: String) {
            val appContext = context.applicationContext
            val current = synchronized(instanceLock) {
                processObservationRequested = false
                instance
            }
            if (current != null) {
                current.updateInstance(instanceId, instanceName)
                current.deactivateObservation()
                return
            }
            if (!Notifier.canPost(appContext)) {
                return
            }
            try {
                appContext.startForegroundService(
                    serviceIntent(appContext, ACTION_PREPARE, instanceId, instanceName),
                )
            } catch (error: RuntimeException) {
                if (BuildConfig.DEBUG) {
                    runCatching { Log.d(LOG_TAG, "prepare rejected: ${error.javaClass.simpleName}") }
                }
            }
        }

        fun start(context: Context, instanceId: String, instanceName: String) {
            startObservation(context, instanceId, instanceName)
        }

        internal fun startObservation(
            context: Context,
            instanceId: String,
            instanceName: String,
        ): Boolean {
            val appContext = context.applicationContext
            if (!Notifier.canPost(appContext)) {
                return false
            }
            val current = synchronized(instanceLock) {
                processObservationRequested = true
                instance
            }
            if (current != null) {
                current.updateInstance(instanceId, instanceName)
                val started = current.requestObservationStart()
                val stillRequested = synchronized(instanceLock) { processObservationRequested }
                if (!started || !stillRequested) {
                    current.deactivateObservation()
                    return false
                }
                return true
            }
            return try {
                appContext.startForegroundService(
                    serviceIntent(appContext, ACTION_OBSERVE, instanceId, instanceName),
                )
                true
            } catch (error: RuntimeException) {
                synchronized(instanceLock) {
                    processObservationRequested = false
                }
                if (BuildConfig.DEBUG) {
                    runCatching {
                        Log.d(LOG_TAG, "startObservation rejected: ${error.javaClass.simpleName}")
                    }
                }
                false
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            synchronized(instanceLock) {
                processObservationRequested = false
            }
            runCatching {
                appContext.stopService(Intent(appContext, NativeTerminalService::class.java))
            }
        }

        internal fun stopObservation(context: Context) {
            val current = synchronized(instanceLock) {
                processObservationRequested = false
                instance
            }
            current?.deactivateObservation()
        }

        internal fun hasActiveObservation(): Boolean {
            val current = synchronized(instanceLock) { instance } ?: return false
            return current.isObservationActive()
        }

        private fun selectBridgeableWorkspaceKey(workspaceList: WorkspaceListResult): String? {
            val activeKey = workspaceList.activeWorkspaceKey?.takeIf { it.isNotBlank() }
                ?: return null
            val target = workspaceList.workspaces.firstOrNull {
                canonicalWorkspaceKey(it) == activeKey
            } ?: return null
            return if (isBridgeableWorkspace(target)) activeKey else null
        }
    }
}

// 基线用于桥接重连，待确认去重记录跨同一实例的前后台交接保留
internal object ProcessNotificationBaseline {
    data class Prepared(
        val classifier: NotificationClassifier,
        val signature: String,
        val hasExistingBaseline: Boolean,
    )

    private val lock = Any()
    private var classifier: NotificationClassifier? = null
    private var accountSignature: String? = null
    private var hasBaseline = false

    fun prepare(instanceId: String, credentials: TerminalCredentials): Prepared {
        val signature = signatureOf(instanceId, credentials)
        synchronized(lock) {
            val instance = classifier ?: NotificationClassifier().also { classifier = it }
            if (accountSignature != signature) {
                instance.resetBaseline(emptyList())
                accountSignature = signature
                hasBaseline = false
            }
            return Prepared(instance, signature, hasBaseline)
        }
    }

    fun markBaselineEstablished(signature: String) {
        synchronized(lock) {
            if (accountSignature == signature) {
                hasBaseline = true
            }
        }
    }

    fun clearObservationBaseline() {
        synchronized(lock) {
            classifier?.clearObservationBaseline()
            hasBaseline = false
        }
    }

    fun reset() {
        synchronized(lock) {
            classifier?.resetBaseline(emptyList())
            accountSignature = null
            hasBaseline = false
        }
    }

    private fun signatureOf(instanceId: String, credentials: TerminalCredentials): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val material = buildString {
            append(instanceId)
            append('\n')
            append(credentials.endpointOrigin.trim())
            append('\n')
            append(credentials.deviceSid.trim())
            append('\n')
            append(credentials.deviceMid?.trim().orEmpty())
            append('\n')
            append(credentials.jwt.trim())
        }
        val bytes = digest.digest(material.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            builder.append(HEX_CHARS[value ushr 4])
            builder.append(HEX_CHARS[value and 0x0f])
        }
        return builder.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
