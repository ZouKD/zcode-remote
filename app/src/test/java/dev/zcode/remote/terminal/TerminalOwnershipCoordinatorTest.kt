package dev.zcode.remote.terminal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class ManualScheduler : CoordinatorScheduler {
    private class Scheduled(
        val at: Long,
        val task: () -> Unit,
    ) : CoordinatorScheduledTask {
        var cancelled = false

        override fun cancel() {
            cancelled = true
        }
    }

    private var now = 0L
    private val tasks = mutableListOf<Scheduled>()

    override fun schedule(delayMs: Long, task: () -> Unit): CoordinatorScheduledTask {
        val scheduled = Scheduled(now + delayMs, task)
        tasks.add(scheduled)
        return scheduled
    }

    override fun launch(block: suspend () -> Unit) {
        runBlocking { block() }
    }

    fun advanceBy(ms: Long) {
        val target = now + ms.coerceAtLeast(0L)
        while (true) {
            val next = tasks
                .filter { !it.cancelled && it.at <= target }
                .minByOrNull { it.at }
                ?: break
            tasks.remove(next)
            now = maxOf(now, next.at)
            next.task()
        }
        now = target
    }

    fun pendingCount(): Int = tasks.count { !it.cancelled }
}

private class UnconfinedLaunchScheduler : CoordinatorScheduler {
    private class Scheduled(
        val at: Long,
        val task: () -> Unit,
    ) : CoordinatorScheduledTask {
        var cancelled = false

        override fun cancel() {
            cancelled = true
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var now = 0L
    private val tasks = mutableListOf<Scheduled>()

    override fun schedule(delayMs: Long, task: () -> Unit): CoordinatorScheduledTask {
        val scheduled = Scheduled(now + delayMs, task)
        tasks.add(scheduled)
        return scheduled
    }

    override fun launch(block: suspend () -> Unit) {
        scope.launch {
            block()
        }
    }

    fun advanceBy(ms: Long) {
        val target = now + ms
        while (true) {
            val next = tasks
                .filter { !it.cancelled && it.at <= target }
                .minByOrNull { it.at }
                ?: break
            tasks.remove(next)
            now = maxOf(now, next.at)
            next.task()
        }
        now = target
    }
}

private class FakeWebHost(
    private val log: MutableList<String>,
    var valid: Boolean = true,
    var pauseResult: Boolean = true,
    var pauseFailure: Throwable? = null,
    var readyForHandoff: Boolean = true,
    var reloadResult: Boolean = true,
) : WebTerminalHost {
    var pauseCalls = 0
    var resumeCalls = 0
    var lastPauseTimeoutMs: Long? = null
    var readyCalls = 0
    var reloadCalls = 0
    val reloadUrls = mutableListOf<String?>()
    var onPause: (() -> Unit)? = null
    var pauseHandler: (suspend (Long) -> Boolean)? = null

    override fun isRemotePageValid(): Boolean = valid

    override suspend fun isRemotePageReadyForHandoff(): Boolean {
        readyCalls += 1
        return readyForHandoff
    }

    override fun reloadRemotePage(url: String?): Boolean {
        reloadCalls += 1
        reloadUrls.add(url)
        log.add("reload")
        return reloadResult
    }

    override suspend fun pauseRemoteSockets(timeoutMs: Long): Boolean {
        pauseCalls += 1
        lastPauseTimeoutMs = timeoutMs
        log.add("pause")
        onPause?.invoke()
        pauseHandler?.let { return it(timeoutMs) }
        pauseFailure?.let { throw it }
        return pauseResult
    }

    override fun resumeRemoteSockets() {
        resumeCalls += 1
        log.add("resume")
    }
}

private class Harness(
    hostFactory: (MutableList<String>) -> FakeWebHost? = { FakeWebHost(it) },
    permission: Boolean = true,
    observationAllowed: Boolean = true,
) {
    val log = mutableListOf<String>()
    val host: FakeWebHost? = hostFactory(log)
    val scheduler = ManualScheduler()
    var permissionGranted = permission
    var canStartNativeObservation = observationAllowed
    var failStartNative = false
    var startCalls = 0
    var stopCalls = 0
    var ownerDuringStart: TerminalOwner? = null
    var ownerDuringStop: TerminalOwner? = null
    var ownerDuringPause: TerminalOwner? = null
    private var coordinatorRef: TerminalOwnershipCoordinator? = null
    val coordinator: TerminalOwnershipCoordinator

    init {
        host?.onPause = { ownerDuringPause = coordinatorRef?.owner() }
        val created = TerminalOwnershipCoordinator(
            webHost = host,
            notificationPermissionGranted = { permissionGranted },
            startNative = {
                startCalls += 1
                ownerDuringStart = coordinatorRef?.owner()
                log.add("startNative")
                if (failStartNative) {
                    throw IllegalStateException("native start failed")
                }
            },
            stopNative = {
                stopCalls += 1
                ownerDuringStop = coordinatorRef?.owner()
                log.add("stopNative")
            },
            canStartNativeObservation = { canStartNativeObservation },
            scheduler = scheduler,
            handoffDelayMs = TerminalOwnershipCoordinator.HANDOFF_COALESCE_MS,
        )
        coordinator = created
        coordinatorRef = created
    }

    fun foreground() {
        coordinator.onAppForeground()
    }

    fun backgroundAndAdvance() {
        coordinator.onAppBackground()
        scheduler.advanceBy(TerminalOwnershipCoordinator.HANDOFF_COALESCE_MS)
    }
}

class TerminalOwnershipCoordinatorTest {
    @Test
    fun initialAndForegroundStatesAreExplicitAndIdempotent() {
        val harness = Harness()

        assertEquals(TerminalOwner.NONE, harness.coordinator.owner())
        harness.foreground()
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        harness.foreground()
        harness.foreground()

        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(0, harness.host!!.pauseCalls)
        assertEquals(0, harness.host.resumeCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(0, harness.stopCalls)
        assertTrue(harness.log.isEmpty())
    }

    @Test
    fun backgroundPausesSocketsThenStartsNativeAfterCoalesceWindow() {
        val harness = Harness()
        harness.foreground()

        harness.coordinator.onAppBackground()
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        harness.scheduler.advanceBy(199L)
        assertEquals(0, harness.host!!.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())

        harness.scheduler.advanceBy(1L)
        assertEquals(1, harness.host.pauseCalls)
        assertEquals(300L, harness.host.lastPauseTimeoutMs)
        assertEquals(1, harness.startCalls)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
        assertEquals(TerminalOwner.NONE, harness.ownerDuringPause)
        assertEquals(TerminalOwner.NONE, harness.ownerDuringStart)
        assertEquals(listOf("pause", "startNative"), harness.log)
        assertEquals(0, harness.host.resumeCalls)
        assertEquals(0, harness.stopCalls)
        assertEquals(0, harness.scheduler.pendingCount())
    }

    @Test
    fun pauseFailureKeepsWebOwnedAndDoesNotStartNative() {
        val harness = Harness()
        harness.host!!.pauseResult = false
        harness.foreground()

        harness.backgroundAndAdvance()

        assertEquals(1, harness.host.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(0, harness.stopCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.host.resumeCalls)
        assertEquals(listOf("pause", "resume"), harness.log)
    }

    @Test
    fun pauseExceptionIsTreatedAsFailure() {
        val harness = Harness()
        harness.host!!.pauseFailure = RuntimeException("evaluate threw")
        harness.foreground()

        harness.backgroundAndAdvance()

        assertEquals(1, harness.host.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.host.resumeCalls)
    }

    @Test
    fun invalidRemotePageSkipsPauseAndNativeAndCanRecoverLater() {
        val harness = Harness()
        harness.host!!.valid = false
        harness.foreground()
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())

        harness.backgroundAndAdvance()
        assertEquals(0, harness.host.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())

        harness.host.valid = true
        harness.backgroundAndAdvance()
        assertEquals(1, harness.host.pauseCalls)
        assertEquals(1, harness.startCalls)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
    }

    @Test
    fun missingWebHostNeverStartsNative() {
        val harness = Harness(hostFactory = { null })
        harness.foreground()
        assertEquals(TerminalOwner.NONE, harness.coordinator.owner())

        harness.backgroundAndAdvance()

        assertEquals(TerminalOwner.NONE, harness.coordinator.owner())
        assertEquals(0, harness.startCalls)
        assertEquals(0, harness.stopCalls)
        assertTrue(harness.log.isEmpty())
    }

    @Test
    fun notificationPermissionDeniedSkipsNativeAndAllowsNextHandoffAfterGrant() {
        val harness = Harness(permission = false)
        harness.foreground()

        harness.backgroundAndAdvance()
        assertEquals(0, harness.host!!.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())

        harness.permissionGranted = true
        harness.backgroundAndAdvance()
        assertEquals(1, harness.host.pauseCalls)
        assertEquals(1, harness.startCalls)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
    }

    @Test
    fun pagePairingOrBridgeableWorkspaceGateFalseSkipsNative() {
        val harness = Harness(observationAllowed = false)
        harness.foreground()

        harness.backgroundAndAdvance()
        assertEquals(0, harness.host!!.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())

        harness.canStartNativeObservation = true
        harness.backgroundAndAdvance()
        assertEquals(1, harness.host.pauseCalls)
        assertEquals(1, harness.startCalls)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
    }

    @Test
    fun pageValidityRecheckedAfterPauseFailureToStartNative() {
        val harness = Harness()
        harness.foreground()
        harness.host!!.onPause = {
            harness.host.valid = false
            harness.ownerDuringPause = harness.coordinator.owner()
        }

        harness.backgroundAndAdvance()

        assertEquals(1, harness.host.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.host.resumeCalls)
    }

    @Test
    fun permissionRevokedDuringPausePreventsNativeStart() {
        val harness = Harness()
        harness.foreground()
        harness.host!!.onPause = {
            harness.permissionGranted = false
        }

        harness.backgroundAndAdvance()

        assertEquals(1, harness.host.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.host.resumeCalls)
    }

    @Test
    fun foregroundInsideCoalesceWindowCancelsPendingHandoff() {
        val harness = Harness()
        harness.foreground()
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(100L)
        harness.foreground()
        harness.scheduler.advanceBy(500L)

        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(0, harness.host!!.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(0, harness.stopCalls)
        assertEquals(0, harness.host.resumeCalls)
        assertTrue(harness.log.isEmpty())
        assertEquals(0, harness.scheduler.pendingCount())
    }

    @Test
    fun rapidSwitchInsideWindowCompletesOneFinalHandoff() {
        val harness = Harness()
        harness.foreground()
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(100L)
        harness.foreground()
        harness.scheduler.advanceBy(50L)
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(199L)
        assertEquals(0, harness.host!!.pauseCalls)
        assertEquals(0, harness.startCalls)

        harness.scheduler.advanceBy(1L)
        harness.scheduler.advanceBy(1000L)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
        assertEquals(1, harness.host.pauseCalls)
        assertEquals(1, harness.startCalls)
        assertEquals(0, harness.stopCalls)

        harness.foreground()
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host.resumeCalls)
        assertEquals(listOf("pause", "startNative", "stopNative", "resume"), harness.log)
    }

    @Test
    fun repeatedBackgroundAndForegroundCallsAreIdempotent() {
        val harness = Harness()
        harness.foreground()

        harness.coordinator.onAppBackground()
        harness.coordinator.onAppBackground()
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(200L)
        assertEquals(1, harness.host!!.pauseCalls)
        assertEquals(1, harness.startCalls)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())

        harness.coordinator.onAppBackground()
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(1000L)
        assertEquals(1, harness.host.pauseCalls)
        assertEquals(1, harness.startCalls)

        harness.coordinator.onAppForeground()
        harness.coordinator.onAppForeground()
        harness.scheduler.advanceBy(1000L)
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host.resumeCalls)
        assertEquals(1, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
    }

    @Test
    fun foregroundStopsNativeBeforeResumingSocketsAndNeverReconnects() {
        val harness = Harness()
        harness.foreground()
        harness.backgroundAndAdvance()
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
        harness.log.clear()

        harness.foreground()

        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host!!.resumeCalls)
        assertEquals(TerminalOwner.NONE, harness.ownerDuringStop)
        assertEquals(listOf("stopNative", "resume"), harness.log)

        harness.scheduler.advanceBy(5000L)
        harness.foreground()
        assertEquals(1, harness.startCalls)
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host.resumeCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
    }

    @Test
    fun backgroundFailureOrKickedDoesNotRestartNativeAutomatically() {
        val harness = Harness()
        harness.foreground()
        harness.backgroundAndAdvance()
        assertEquals(1, harness.startCalls)

        // 后台期间原生连接失败/KICKED 后服务自行停止；coordinator 不自动重启
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(1000L)
        assertEquals(1, harness.startCalls)
        assertEquals(1, harness.host!!.pauseCalls)

        harness.foreground()
        harness.scheduler.advanceBy(1000L)
        assertEquals(1, harness.startCalls)
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host.resumeCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
    }

    @Test
    fun nativeStartFailureRollsBackToWebAndRestoresPage() {
        val harness = Harness()
        harness.failStartNative = true
        harness.foreground()

        harness.backgroundAndAdvance()

        assertEquals(1, harness.host!!.pauseCalls)
        assertEquals(1, harness.startCalls)
        assertEquals(0, harness.stopCalls)
        assertEquals(1, harness.host.resumeCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(listOf("pause", "startNative", "resume"), harness.log)

        harness.foreground()
        harness.scheduler.advanceBy(1000L)
        assertEquals(0, harness.stopCalls)
        assertEquals(1, harness.host.resumeCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())

        harness.failStartNative = false
        harness.backgroundAndAdvance()
        assertEquals(2, harness.startCalls)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
    }

    @Test
    fun webPageClosedCancelsPendingHandoff() {
        val harness = Harness()
        harness.foreground()
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(100L)

        harness.coordinator.onWebPageClosed()
        harness.scheduler.advanceBy(1000L)

        assertEquals(TerminalOwner.NONE, harness.coordinator.owner())
        assertEquals(0, harness.host!!.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(0, harness.stopCalls)
        assertEquals(0, harness.host.resumeCalls)
    }

    @Test
    fun webPageClosedStopsNativeAndStaysNoneUntilPageAvailableAgain() {
        val harness = Harness()
        harness.foreground()
        harness.backgroundAndAdvance()
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
        harness.log.clear()

        harness.coordinator.onWebPageClosed()
        harness.coordinator.onWebPageClosed()
        harness.scheduler.advanceBy(1000L)

        assertEquals(TerminalOwner.NONE, harness.coordinator.owner())
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host!!.resumeCalls)
        assertEquals(listOf("stopNative", "resume"), harness.log)

        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(1000L)
        assertEquals(1, harness.startCalls)

        harness.coordinator.onAppForeground()
        assertEquals(TerminalOwner.NONE, harness.coordinator.owner())
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(1000L)
        assertEquals(1, harness.startCalls)

        harness.coordinator.onAppForeground()
        harness.coordinator.onWebPageAvailable()
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        harness.backgroundAndAdvance()
        assertEquals(2, harness.startCalls)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
    }

    @Test
    fun foregroundOrPageCloseDuringPauseInvalidatesHandoff() {
        val foregroundHarness = Harness()
        foregroundHarness.foreground()
        foregroundHarness.host!!.onPause = {
            foregroundHarness.coordinator.onAppForeground()
        }
        foregroundHarness.backgroundAndAdvance()
        assertEquals(TerminalOwner.WEB, foregroundHarness.coordinator.owner())
        assertEquals(0, foregroundHarness.startCalls)
        assertEquals(0, foregroundHarness.stopCalls)
        assertTrue(foregroundHarness.host.resumeCalls >= 1)

        val closeHarness = Harness()
        closeHarness.foreground()
        closeHarness.host!!.onPause = {
            closeHarness.coordinator.onWebPageClosed()
        }
        closeHarness.backgroundAndAdvance()
        assertEquals(TerminalOwner.NONE, closeHarness.coordinator.owner())
        assertEquals(0, closeHarness.startCalls)
        assertEquals(0, closeHarness.stopCalls)
        assertEquals(1, closeHarness.host.resumeCalls)
    }

    @Test
    fun handoffOnlyRunsOncePerBackgroundWindowWhenPauseCompletesLate() {
        val harness = Harness()
        harness.foreground()
        harness.coordinator.onAppBackground()
        harness.scheduler.advanceBy(200L)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
        assertEquals(1, harness.startCalls)

        harness.coordinator.onAppForeground()
        harness.coordinator.onAppForeground()
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host!!.resumeCalls)
        assertFalse(harness.ownerDuringStop == TerminalOwner.WEB)
    }

    @Test
    fun stalePauseSuccessDoesNotResumeWhileNewerHandoffInProgress() {
        val log = mutableListOf<String>()
        val firstPause = CompletableDeferred<Boolean>()
        val secondPause = CompletableDeferred<Boolean>()
        val gates = ArrayDeque(listOf(firstPause, secondPause))
        val host = FakeWebHost(log).apply {
            pauseHandler = { gates.removeFirst().await() }
        }
        val scheduler = UnconfinedLaunchScheduler()
        var startCalls = 0
        var stopCalls = 0
        val coordinator = TerminalOwnershipCoordinator(
            webHost = host,
            notificationPermissionGranted = { true },
            startNative = {
                startCalls += 1
                log.add("startNative")
            },
            stopNative = {
                stopCalls += 1
                log.add("stopNative")
            },
            canStartNativeObservation = { true },
            scheduler = scheduler,
            handoffDelayMs = 200L,
        )

        coordinator.onAppForeground()
        coordinator.onAppBackground()
        scheduler.advanceBy(200L)
        assertEquals(1, host.pauseCalls)
        coordinator.onAppForeground()
        assertEquals(TerminalOwner.WEB, coordinator.owner())
        assertEquals(1, host.resumeCalls)

        coordinator.onAppBackground()
        scheduler.advanceBy(200L)
        assertEquals(2, host.pauseCalls)
        assertEquals(TerminalOwner.NONE, coordinator.owner())

        firstPause.complete(true)
        assertEquals(1, host.resumeCalls)
        assertEquals(0, startCalls)

        secondPause.complete(true)
        assertEquals(1, startCalls)
        assertEquals(TerminalOwner.NATIVE, coordinator.owner())
        assertEquals(1, host.resumeCalls)
        assertEquals(0, stopCalls)
    }

    @Test
    fun stalePauseSuccessDoesNotResumeWhileNativeOwnsConnection() {
        val log = mutableListOf<String>()
        val oldPause = CompletableDeferred<Boolean>()
        val newPause = CompletableDeferred<Boolean>().apply { complete(true) }
        val gates = ArrayDeque(listOf(oldPause, newPause))
        val host = FakeWebHost(log).apply {
            pauseHandler = { gates.removeFirst().await() }
        }
        val scheduler = UnconfinedLaunchScheduler()
        var startCalls = 0
        val coordinator = TerminalOwnershipCoordinator(
            webHost = host,
            notificationPermissionGranted = { true },
            startNative = {
                startCalls += 1
                log.add("startNative")
            },
            stopNative = { log.add("stopNative") },
            canStartNativeObservation = { true },
            scheduler = scheduler,
            handoffDelayMs = 200L,
        )

        coordinator.onAppForeground()
        coordinator.onAppBackground()
        scheduler.advanceBy(200L)
        assertEquals(1, host.pauseCalls)
        coordinator.onAppForeground()
        coordinator.onAppBackground()
        scheduler.advanceBy(200L)
        assertEquals(2, host.pauseCalls)
        assertEquals(1, startCalls)
        assertEquals(TerminalOwner.NATIVE, coordinator.owner())
        assertEquals(1, host.resumeCalls)

        oldPause.complete(true)
        assertEquals(1, host.resumeCalls)
        assertEquals(1, startCalls)
        assertEquals(TerminalOwner.NATIVE, coordinator.owner())
    }

    @Test
    fun pageNotReadyForHandoffSkipsPauseAndNativeAndReturnsToWeb() {
        val harness = Harness()
        harness.foreground()
        harness.host!!.readyForHandoff = false

        harness.backgroundAndAdvance()

        assertEquals(1, harness.host.readyCalls)
        assertEquals(0, harness.host.pauseCalls)
        assertEquals(0, harness.startCalls)
        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(0, harness.host.resumeCalls)

        harness.host.readyForHandoff = true
        harness.backgroundAndAdvance()
        assertEquals(1, harness.host.pauseCalls)
        assertEquals(1, harness.startCalls)
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
    }

    @Test
    fun foregroundReloadsRemotePageInsteadOfResumingStaleBridge() {
        val harness = Harness()
        harness.foreground()
        harness.backgroundAndAdvance()
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
        val targetUrl = "https://zcode.z.ai/remote/v4?sid=sid-1"

        harness.coordinator.onAppForeground(forceReloadPage = true, reloadUrl = targetUrl)

        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host!!.reloadCalls)
        assertEquals(listOf<String?>(targetUrl), harness.host.reloadUrls)
        assertEquals(0, harness.host.resumeCalls)
        assertEquals(listOf("pause", "startNative", "stopNative", "reload"), harness.log)
    }

    @Test
    fun foregroundFallsBackToResumeWhenPageReloadFails() {
        val harness = Harness()
        harness.foreground()
        harness.backgroundAndAdvance()
        harness.host!!.reloadResult = false

        harness.coordinator.onAppForeground(forceReloadPage = true)

        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.host.reloadCalls)
        assertEquals(listOf<String?>(null), harness.host.reloadUrls)
        assertEquals(1, harness.host.resumeCalls)
    }

    @Test
    fun foregroundWithoutNativeHandoffDoesNotReloadPage() {
        val harness = Harness()
        harness.coordinator.onAppForeground(forceReloadPage = true)

        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(0, harness.host!!.reloadCalls)
        assertEquals(0, harness.host.readyCalls)
    }

    @Test
    fun foregroundReloadUrlTriggersReloadWithoutForceFlag() {
        val harness = Harness()
        harness.foreground()
        harness.backgroundAndAdvance()
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())
        val targetUrl = "https://zcode.z.ai/remote/v4?sid=sid-1&mid=mid-1"

        harness.coordinator.onAppForeground(reloadUrl = targetUrl)

        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.stopCalls)
        assertEquals(1, harness.host!!.reloadCalls)
        assertEquals(listOf<String?>(targetUrl), harness.host.reloadUrls)
        assertEquals(0, harness.host.resumeCalls)
    }

    @Test
    fun foregroundWithoutReloadRequestUsesHostResumePath() {
        val harness = Harness()
        harness.foreground()
        harness.backgroundAndAdvance()
        assertEquals(TerminalOwner.NATIVE, harness.coordinator.owner())

        harness.coordinator.onAppForeground()

        assertEquals(TerminalOwner.WEB, harness.coordinator.owner())
        assertEquals(1, harness.stopCalls)
        assertEquals(0, harness.host!!.reloadCalls)
        assertEquals(1, harness.host.resumeCalls)
    }

    @Test
    fun resumeDecisionReloadsOnlyAfterConfirmedPauseWithValidUrl() {
        assertEquals(
            HandoffResumeAction.RELOAD_PAGE,
            decideHandoffResumeAction(pauseConfirmed = true, hasValidRemoteUrl = true),
        )
        assertEquals(
            HandoffResumeAction.RESUME_PAGE,
            decideHandoffResumeAction(pauseConfirmed = true, hasValidRemoteUrl = false),
        )
        assertEquals(
            HandoffResumeAction.RESUME_PAGE,
            decideHandoffResumeAction(pauseConfirmed = false, hasValidRemoteUrl = true),
        )
        assertEquals(
            HandoffResumeAction.RESUME_PAGE,
            decideHandoffResumeAction(pauseConfirmed = false, hasValidRemoteUrl = false),
        )
    }

    @Test
    fun terminalSessionFailureClassificationKeepsRecoverableErrorsNonFatal() {
        for (reason in TRANSIENT_TERMINAL_SESSION_FAILURE_REASONS) {
            assertFalse(
                reason,
                isFatalTerminalSessionFailure(
                    RemoteControlSessionException(reason, "transient"),
                ),
            )
        }
        val fatalReasons = listOf(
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
        for (reason in fatalReasons) {
            assertTrue(
                reason,
                isFatalTerminalSessionFailure(
                    RemoteControlSessionException(reason, "fatal"),
                ),
            )
        }
        assertTrue(isFatalTerminalSessionFailure(IllegalStateException("unexpected")))
    }

    @Test
    fun observerFaultClassificationHonorsFatalAndRecoverableReasons() {
        val fatalReasons = listOf(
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
        for (reason in fatalReasons) {
            assertTrue("expected fatal observer fault: $reason", isFatalObserverFaultReason(reason))
        }
        val recoverableReasons = listOf(
            "relay-unavailable",
            "desktop-disconnected",
            "desktop-bootstrap-timeout",
            "connection-recovery-timeout",
            "rpc-transport-fault",
            "rpc-frame-gap",
            "buffer-overflow",
            "buffer-timeout",
            "source-session-replaced",
            "terminal-owner-ended",
            "resync-failed",
            "remote.rpcFrame.fragmentGap",
            "proto.frameAssemblyInvalidJson",
        )
        for (reason in recoverableReasons) {
            assertFalse("expected recoverable observer fault: $reason", isFatalObserverFaultReason(reason))
        }
    }

    @Test
    fun sessionRestartBudgetBoundsPostSnapshotFaultsUntilRelayReconnectOrObservationReset() {
        val budget = SessionRestartBudget()
        val delays = mutableListOf<Long>()
        repeat(MAX_SESSION_RESTART_ATTEMPTS) { attempt ->
            budget.onSnapshotObserved()
            val delayMs = budget.onRecoverableFault()
            assertTrue("attempt ${attempt + 1} should be scheduled", delayMs != null)
            delays.add(delayMs!!)
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 10_000L), delays)
        assertEquals(MAX_SESSION_RESTART_ATTEMPTS, budget.currentAttempts())
        budget.onSnapshotObserved()
        assertNull("snapshot must not reset exhausted budget", budget.onRecoverableFault())
        budget.onSnapshotObserved()
        assertNull(budget.onRecoverableFault())

        budget.onRelayReconnect()
        assertEquals(0, budget.currentAttempts())
        assertEquals(1_000L, budget.onRecoverableFault())
        repeat(MAX_SESSION_RESTART_ATTEMPTS - 1) {
            assertTrue(budget.onRecoverableFault() != null)
        }
        assertNull(budget.onRecoverableFault())

        budget.onObservationStarted()
        assertEquals(0, budget.currentAttempts())
        assertEquals(1_000L, budget.onRecoverableFault())
    }

    @Test
    fun terminalScriptsExposeSocketCloseAndHandoffReadinessHooks() {
        val script = WebViewTerminalScripts.documentStart("sid-1", "mid-1")
        assertTrue(script.contains("window.__zcodePauseRemoteSockets = function"))
        assertTrue(script.contains("window.__zcodeResumeRemoteSockets = function"))
        assertTrue(script.contains("window.__zcodeRemoteSocketsClosed = function"))
        assertTrue(script.contains("window.__zcodeRemoteReadyForHandoff = function"))
        assertTrue(script.contains("socket.readyState !== 3"))
        assertTrue(script.contains("auth_ack"))
        assertTrue(script.contains("pair_status_ack"))
        assertTrue(script.contains("mobile-view-state-update"))
        assertEquals("window.__zcodePauseRemoteSockets()", WebViewTerminalScripts.PAUSE_FUNCTION)
        assertEquals("window.__zcodeResumeRemoteSockets()", WebViewTerminalScripts.RESUME_FUNCTION)
        assertEquals(
            "window.__zcodeRemoteSocketsClosed()",
            WebViewTerminalScripts.SOCKETS_CLOSED_FUNCTION,
        )
        assertEquals("window.__zcodeRemoteReadyForHandoff()", WebViewTerminalScripts.READY_FUNCTION)
    }
}
