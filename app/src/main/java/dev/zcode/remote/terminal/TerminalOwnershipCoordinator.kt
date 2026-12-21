package dev.zcode.remote.terminal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class TerminalOwner {
    NONE,
    WEB,
    NATIVE,
}

internal enum class HandoffResumeAction {
    RESUME_PAGE,
    RELOAD_PAGE,
}

// 只有页面 socket 已确认关闭且当前仍是合法远控 URL 时才用重载重建 bridge，否则保留原恢复脚本行为
internal fun decideHandoffResumeAction(
    pauseConfirmed: Boolean,
    hasValidRemoteUrl: Boolean,
): HandoffResumeAction =
    if (pauseConfirmed && hasValidRemoteUrl) {
        HandoffResumeAction.RELOAD_PAGE
    } else {
        HandoffResumeAction.RESUME_PAGE
    }

interface WebTerminalHost {
    fun isRemotePageValid(): Boolean

    suspend fun isRemotePageReadyForHandoff(): Boolean = true

    suspend fun pauseRemoteSockets(timeoutMs: Long = 300): Boolean

    fun resumeRemoteSockets()

    fun reloadRemotePage(url: String? = null): Boolean = false
}

internal interface CoordinatorScheduledTask {
    fun cancel()
}

internal interface CoordinatorScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): CoordinatorScheduledTask

    fun launch(block: suspend () -> Unit)
}

private class MainCoordinatorScheduler : CoordinatorScheduler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun schedule(delayMs: Long, task: () -> Unit): CoordinatorScheduledTask {
        val job = scope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            task()
        }
        return object : CoordinatorScheduledTask {
            override fun cancel() {
                job.cancel()
            }
        }
    }

    override fun launch(block: suspend () -> Unit) {
        scope.launch {
            block()
        }
    }
}

class TerminalOwnershipCoordinator internal constructor(
    private val webHost: WebTerminalHost?,
    private val notificationPermissionGranted: () -> Boolean,
    private val startNative: () -> Unit,
    private val stopNative: () -> Unit,
    private val canStartNativeObservation: () -> Boolean,
    private val scheduler: CoordinatorScheduler,
    private val handoffDelayMs: Long,
) {
    constructor(
        webHost: WebTerminalHost?,
        notificationPermissionGranted: () -> Boolean,
        startNative: () -> Unit,
        stopNative: () -> Unit,
    ) : this(
        webHost = webHost,
        notificationPermissionGranted = notificationPermissionGranted,
        startNative = startNative,
        stopNative = stopNative,
        canStartNativeObservation = { true },
        scheduler = MainCoordinatorScheduler(),
        handoffDelayMs = HANDOFF_COALESCE_MS,
    )

    private enum class Phase {
        NONE,
        WEB,
        HANDOFF_TO_NATIVE,
        NATIVE,
        HANDOFF_TO_WEB,
    }

    private val lock = Any()
    private var phase = Phase.NONE
    private var appForeground = false
    private var pageClosed = false
    private var pauseApplied = false
    private var nativeStarted = false
    private var pendingBackground: CoordinatorScheduledTask? = null
    private var generation = 0L

    fun onAppForeground(forceReloadPage: Boolean = false, reloadUrl: String? = null) {
        synchronized(lock) {
            appForeground = true
            generation += 1
            cancelPendingBackgroundLocked()
            val host = webHost
            val stopNeeded = nativeStarted
            val resumeNeeded = pauseApplied ||
                phase == Phase.NATIVE ||
                (phase == Phase.HANDOFF_TO_NATIVE && host != null)
            val wasTransitioning = phase == Phase.HANDOFF_TO_NATIVE ||
                phase == Phase.NATIVE ||
                phase == Phase.HANDOFF_TO_WEB
            nativeStarted = false
            pauseApplied = false
            if (wasTransitioning || stopNeeded || resumeNeeded) {
                phase = Phase.HANDOFF_TO_WEB
                if (stopNeeded) {
                    runCatching { stopNative() }
                }
                if (resumeNeeded && host != null) {
                    // 原生 bootstrap 会结束官方页面 owner 并释放旧 bridge，回前台必须重载页面走全新 bootstrap
                    val reloadRequested = forceReloadPage || reloadUrl != null
                    val reloaded = reloadRequested &&
                        runCatching { host.reloadRemotePage(reloadUrl) }.getOrDefault(false)
                    if (!reloaded) {
                        runCatching { host.resumeRemoteSockets() }
                    }
                }
            }
            phase = if (pageClosed || host == null) Phase.NONE else Phase.WEB
        }
    }

    fun onAppBackground() {
        synchronized(lock) {
            appForeground = false
            if (pageClosed || webHost == null || phase != Phase.WEB) {
                cancelPendingBackgroundLocked()
                return
            }
            if (pendingBackground != null) {
                return
            }
            val scheduledGeneration = generation
            pendingBackground = scheduler.schedule(handoffDelayMs) {
                runBackgroundHandoff(scheduledGeneration)
            }
        }
    }

    /** 页面关闭时取消待执行交接、停止原生服务；需要恢复页面时仅恢复已被暂停的 socket */
    fun onWebPageClosed() {
        synchronized(lock) {
            pageClosed = true
            generation += 1
            cancelPendingBackgroundLocked()
            val host = webHost
            val stopNeeded = nativeStarted
            val resumeNeeded = pauseApplied
            nativeStarted = false
            pauseApplied = false
            if (stopNeeded || resumeNeeded) {
                phase = Phase.HANDOFF_TO_WEB
                if (stopNeeded) {
                    runCatching { stopNative() }
                }
                if (resumeNeeded && host != null) {
                    runCatching { host.resumeRemoteSockets() }
                }
            }
            phase = Phase.NONE
        }
    }

    /** 远控页重新加载为合法页面后恢复前台所有权，不主动重建原生连接 */
    fun onWebPageAvailable() {
        synchronized(lock) {
            pageClosed = false
            if (appForeground && phase == Phase.NONE && webHost != null) {
                phase = Phase.WEB
            }
        }
    }

    /** 交接进行中不归属任何一方，统一返回 NONE；稳定态返回 WEB 或 NATIVE */
    fun owner(): TerminalOwner = synchronized(lock) {
        when (phase) {
            Phase.WEB -> TerminalOwner.WEB
            Phase.NATIVE -> TerminalOwner.NATIVE
            Phase.NONE, Phase.HANDOFF_TO_NATIVE, Phase.HANDOFF_TO_WEB -> TerminalOwner.NONE
        }
    }

    private fun cancelPendingBackgroundLocked() {
        pendingBackground?.cancel()
        pendingBackground = null
    }

    private fun runBackgroundHandoff(scheduledGeneration: Long) {
        val host: WebTerminalHost
        synchronized(lock) {
            pendingBackground = null
            if (scheduledGeneration != generation || appForeground || pageClosed ||
                phase != Phase.WEB
            ) {
                return
            }
            val currentHost = webHost ?: return
            if (!currentHost.isRemotePageValid() ||
                !notificationPermissionGranted() ||
                !canStartNativeObservation()
            ) {
                return
            }
            phase = Phase.HANDOFF_TO_NATIVE
            host = currentHost
        }
        scheduler.launch {
            val ready = try {
                host.isRemotePageReadyForHandoff()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                false
            }
            if (!ready) {
                rollbackBackgroundHandoff(scheduledGeneration)
                return@launch
            }
            val paused = try {
                host.pauseRemoteSockets(PAUSE_TIMEOUT_MS)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                false
            }
            handlePauseResult(scheduledGeneration, host, paused)
        }
    }

    private fun rollbackBackgroundHandoff(scheduledGeneration: Long) {
        synchronized(lock) {
            if (scheduledGeneration == generation &&
                !appForeground &&
                !pageClosed &&
                phase == Phase.HANDOFF_TO_NATIVE
            ) {
                phase = Phase.WEB
            }
        }
    }

    private fun canResumeAfterStalePauseLocked(): Boolean =
        appForeground ||
            phase == Phase.WEB ||
            phase == Phase.NONE ||
            phase == Phase.HANDOFF_TO_WEB

    private fun handlePauseResult(
        scheduledGeneration: Long,
        host: WebTerminalHost,
        paused: Boolean,
    ) {
        synchronized(lock) {
            if (scheduledGeneration != generation || appForeground ||
                phase != Phase.HANDOFF_TO_NATIVE
            ) {
                // 仅当前没有更新的原生交接/持有时才补发恢复，避免旧 pause 晚到恢复新交接的页面 socket
                if (paused && canResumeAfterStalePauseLocked()) {
                    runCatching { host.resumeRemoteSockets() }
                }
                return
            }
            if (!paused) {
                phase = Phase.WEB
                pauseApplied = false
                runCatching { host.resumeRemoteSockets() }
                return
            }
            pauseApplied = true
            if (!host.isRemotePageValid() ||
                !notificationPermissionGranted() ||
                !canStartNativeObservation()
            ) {
                pauseApplied = false
                phase = Phase.WEB
                runCatching { host.resumeRemoteSockets() }
                return
            }
            val started = runCatching { startNative() }.isSuccess
            if (!started) {
                pauseApplied = false
                phase = Phase.WEB
                runCatching { host.resumeRemoteSockets() }
                return
            }
            nativeStarted = true
            phase = Phase.NATIVE
        }
    }

    companion object {
        const val HANDOFF_COALESCE_MS = 200L
        private const val PAUSE_TIMEOUT_MS = 300L
    }
}
