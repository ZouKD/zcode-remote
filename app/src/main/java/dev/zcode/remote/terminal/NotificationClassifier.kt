package dev.zcode.remote.terminal

import java.util.Locale

enum class TaskNotificationKind {
    APPROVAL,
    QUESTION,
    PLAN,
    TASK_COMPLETED,
    TASK_FAILED,
}

data class TaskNotification(
    val eventKey: String,
    val kind: TaskNotificationKind,
    val workspaceId: String,
    val sessionId: String,
    val title: String,
    val body: String,
    val tag: String,
    val sessionTitle: String? = null,
)

internal const val MAX_SEEN_NOTIFICATION_KEYS = 512

private const val RUNNING_PHASE = "running"
private const val PREWARMING_PHASE = "prewarming"
private const val COMPLETED_SUCCESS_PHASE = "completedSuccess"
private const val ERROR_PHASE = "error"
private const val ZBOT_DISPATCH_CLIENT_ID_PREFIX = "zworker-dispatch-"
private const val EXIT_PLAN_MODE_TOOL = "ExitPlanMode"
private const val WORKSPACE_HOOK_REVIEW = "workspaceHookReview"

private data class SessionKey(val workspaceId: String, val sessionId: String)

private data class InteractionKey(
    val workspaceId: String,
    val sessionId: String,
    val interactionId: String,
)

private data class TerminalKey(
    val workspaceId: String,
    val sessionId: String,
    val lastActivityAt: Long,
    val kind: TaskNotificationKind,
)

private data class NotificationCopy(val title: String, val body: String)

class NotificationClassifier(
    private val locale: Locale = Locale.getDefault(),
) {
    private val baseline = LinkedHashMap<SessionKey, SessionStatus>()
    private val executionInitiators = HashMap<SessionKey, String>()
    private val seenInteractions = LinkedHashMap<InteractionKey, Unit>()
    private val seenTerminals = LinkedHashMap<TerminalKey, Unit>()

    @Synchronized
    fun clearObservationBaseline() {
        baseline.clear()
        executionInitiators.clear()
        seenTerminals.clear()
    }

    @Synchronized
    fun resetBaseline(sessions: List<SessionStatus>) {
        clearObservationBaseline()
        seenInteractions.clear()
        for (session in sessions) {
            baseline[keyOf(session)] = session
        }
        for ((key, session) in baseline) {
            if (isRunningPhase(session.phase)) {
                session.activeInputClientId?.let { executionInitiators[key] = it }
            }
        }
    }

    @Synchronized
    fun onSnapshot(sessions: List<SessionStatus>, reconnect: Boolean): List<TaskNotification> {
        if (!reconnect) seenTerminals.clear()
        val previousBaseline = LinkedHashMap(baseline)
        val previousInitiators = HashMap(executionInitiators)
        val nextSessions = LinkedHashMap<SessionKey, SessionStatus>()
        for (session in sessions) {
            nextSessions[keyOf(session)] = session
        }
        val notifications = ArrayList<TaskNotification>()
        for ((key, session) in nextSessions) {
            val previous = previousBaseline[key]
            val initiator = effectiveInitiator(
                previous = previous,
                next = session,
                tracked = previousInitiators[key],
            )
            collectEvents(previous, session, initiator, notifications, reportTerminal = reconnect)
        }
        for ((key, previous) in previousBaseline) {
            if (nextSessions.containsKey(key)) continue
            val previousPending = previous.pendingInteraction
            if (previousPending != null && previousPending.autoResolution == null) {
                seenInteractions.remove(
                    InteractionKey(
                        previous.workspaceId,
                        previous.sessionId,
                        previousPending.interactionId,
                    ),
                )
            }
        }
        baseline.clear()
        baseline.putAll(nextSessions)
        executionInitiators.clear()
        for ((key, session) in nextSessions) {
            if (!isRunningPhase(session.phase)) continue
            val previous = previousBaseline[key]
            val previousWasRunning = previous != null && isRunningPhase(previous.phase)
            val initiator = session.activeInputClientId
                ?: if (previousWasRunning) {
                    previousInitiators[key] ?: previous.activeInputClientId
                } else {
                    null
                }
            if (initiator != null) {
                executionInitiators[key] = initiator
            }
        }
        return notifications
    }

    @Synchronized
    fun onUpserted(session: SessionStatus): List<TaskNotification> {
        val key = keyOf(session)
        val previous = baseline[key]
        val notifications = ArrayList<TaskNotification>()
        val initiator = effectiveInitiator(previous, session, executionInitiators[key])
        collectEvents(previous, session, initiator, notifications)
        baseline[key] = session
        updateInitiator(key, previous, session)
        return notifications
    }

    @Synchronized
    fun onRemoved(sessionId: String) {
        val keys = baseline.keys.filter { it.sessionId == sessionId }
        for (key in keys) {
            baseline.remove(key)
            executionInitiators.remove(key)
        }
        executionInitiators.keys.removeAll { it.sessionId == sessionId }
        seenInteractions.keys.removeAll { it.sessionId == sessionId }
        seenTerminals.keys.removeAll { it.sessionId == sessionId }
    }

    @Synchronized
    fun onInteractionResolved(sessionId: String, interactionId: String) {
        val keys = baseline.keys.filter { it.sessionId == sessionId }
        for (key in keys) {
            val previous = baseline[key] ?: continue
            val previousPending = previous.pendingInteraction ?: continue
            if (previousPending.interactionId != interactionId) continue
            // collectMobilePushEvents 不为 autoResolution 交互生成 resolved 事件，跳过对应清理
            if (previousPending.autoResolution != null) continue
            seenInteractions.remove(
                InteractionKey(previous.workspaceId, previous.sessionId, interactionId),
            )
        }
    }

    private fun collectEvents(
        previous: SessionStatus?,
        next: SessionStatus,
        initiator: String?,
        notifications: MutableList<TaskNotification>,
        reportTerminal: Boolean = true,
    ) {
        val suppressed = isZBotDispatch(initiator)
        val previousPending = previous?.pendingInteraction
        val nextPending = next.pendingInteraction
        if (previousPending?.interactionId != nextPending?.interactionId) {
            if (previous != null && previousPending != null && previousPending.autoResolution == null) {
                seenInteractions.remove(
                    InteractionKey(
                        previous.workspaceId,
                        previous.sessionId,
                        previousPending.interactionId,
                    ),
                )
            }
            if (nextPending != null) {
                tryEmitInteraction(next, nextPending, suppressed, notifications)
            }
        }
        if (reportTerminal && previous != null && previous.phase != next.phase && isRunningPhase(previous.phase)) {
            val kind = when (next.phase) {
                COMPLETED_SUCCESS_PHASE -> TaskNotificationKind.TASK_COMPLETED
                ERROR_PHASE -> TaskNotificationKind.TASK_FAILED
                else -> null
            }
            if (kind != null) {
                tryEmitTerminal(next, kind, suppressed, notifications)
            }
        }
    }

    private fun tryEmitInteraction(
        session: SessionStatus,
        pending: PendingInteractionSnapshot,
        suppressed: Boolean,
        notifications: MutableList<TaskNotification>,
    ) {
        if (suppressed) return
        if (pending.autoResolution != null) return
        if (pending.kind == WORKSPACE_HOOK_REVIEW || pending.toolName == WORKSPACE_HOOK_REVIEW) return
        val interactionId = pending.interactionId
        if (interactionId.isBlank()) return
        val kind = when {
            pending.kind == "permission" -> TaskNotificationKind.APPROVAL
            pending.kind == "userInput" && pending.toolName == EXIT_PLAN_MODE_TOOL ->
                TaskNotificationKind.PLAN
            pending.kind == "userInput" -> TaskNotificationKind.QUESTION
            else -> return
        }
        val seenKey = InteractionKey(session.workspaceId, session.sessionId, interactionId)
        if (seenInteractions.containsKey(seenKey)) return
        recordSeen(seenInteractions, seenKey)
        val copy = copyFor(kind)
        val pendingCount = pendingCount(session)
        val body = if (pendingCount > 1) {
            copy.body + pendingCountSuffix(pendingCount)
        } else {
            copy.body
        }
        notifications.add(
            TaskNotification(
                eventKey = "${session.workspaceId}:${session.sessionId}:${interactionId}:open",
                kind = kind,
                workspaceId = session.workspaceId,
                sessionId = session.sessionId,
                title = copy.title,
                body = body,
                tag = tagFor(session.sessionId),
                sessionTitle = session.title.trim().takeIf { it.isNotEmpty() },
            ),
        )
    }

    private fun tryEmitTerminal(
        session: SessionStatus,
        kind: TaskNotificationKind,
        suppressed: Boolean,
        notifications: MutableList<TaskNotification>,
    ) {
        if (suppressed) return
        val seenKey = TerminalKey(
            session.workspaceId,
            session.sessionId,
            session.lastActivityAt,
            kind,
        )
        if (seenTerminals.containsKey(seenKey)) return
        recordSeen(seenTerminals, seenKey)
        val copy = copyFor(kind)
        notifications.add(
            TaskNotification(
                eventKey = "${session.workspaceId}:${session.sessionId}:" +
                    "${session.lastActivityAt}:${wireKind(kind)}",
                kind = kind,
                workspaceId = session.workspaceId,
                sessionId = session.sessionId,
                title = copy.title,
                body = copy.body,
                tag = tagFor(session.sessionId),
                sessionTitle = session.title.trim().takeIf { it.isNotEmpty() },
            ),
        )
    }

    private fun effectiveInitiator(
        previous: SessionStatus?,
        next: SessionStatus,
        tracked: String?,
    ): String? {
        next.activeInputClientId?.let { return it }
        if (previous == null || !isRunningPhase(previous.phase)) return null
        previous.activeInputClientId?.let { return it }
        return tracked
    }

    private fun updateInitiator(
        key: SessionKey,
        previous: SessionStatus?,
        next: SessionStatus,
    ) {
        if (!isRunningPhase(next.phase)) {
            executionInitiators.remove(key)
            return
        }
        next.activeInputClientId?.let {
            executionInitiators[key] = it
            return
        }
        val continuingRun = previous != null && isRunningPhase(previous.phase)
        if (!continuingRun) {
            executionInitiators.remove(key)
            return
        }
        val carried = previous?.activeInputClientId ?: executionInitiators[key]
        if (carried != null) {
            executionInitiators[key] = carried
        } else {
            executionInitiators.remove(key)
        }
    }

    private fun <K> recordSeen(map: LinkedHashMap<K, Unit>, key: K) {
        map[key] = Unit
        while (map.size > MAX_SEEN_NOTIFICATION_KEYS) {
            val oldest = map.keys.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
    }

    private fun pendingCount(session: SessionStatus): Int {
        val summaryCount = session.permissionCount + session.userInputCount
        if (summaryCount > 0) return summaryCount
        return if (session.pendingInteraction != null) 1 else 0
    }

    private fun pendingCountSuffix(count: Int): String =
        if (isChineseLocale()) "（$count 项待确认）" else " ($count pending)"

    // 文案取自 packages/ui/src/i18n/locales/zh-CN.ts:3915-3921、en-US.ts:4205-4211
    // 及 docs/web-remote-control/mobile-event-push.md:303 的五类通知文案
    private fun copyFor(kind: TaskNotificationKind): NotificationCopy =
        if (isChineseLocale()) {
            when (kind) {
                TaskNotificationKind.APPROVAL ->
                    NotificationCopy("需要你的确认", "有一项操作等待你确认")
                TaskNotificationKind.QUESTION ->
                    NotificationCopy("需要你的回复", "有问题需要你回复")
                TaskNotificationKind.PLAN ->
                    NotificationCopy("计划等待确认", "有一份计划等待你确认")
                TaskNotificationKind.TASK_COMPLETED ->
                    NotificationCopy("任务已完成", "任务已完成")
                TaskNotificationKind.TASK_FAILED ->
                    NotificationCopy("任务出错", "任务执行失败，请查看")
            }
        } else {
            when (kind) {
                TaskNotificationKind.APPROVAL ->
                    NotificationCopy("Your confirmation is needed", "Task waiting for your confirmation")
                TaskNotificationKind.QUESTION ->
                    NotificationCopy("Your response is needed", "Your response is needed")
                TaskNotificationKind.PLAN ->
                    NotificationCopy("Plan awaiting approval", "Review the plan to continue.")
                TaskNotificationKind.TASK_COMPLETED ->
                    NotificationCopy("Task completed", "Task completed")
                TaskNotificationKind.TASK_FAILED ->
                    NotificationCopy("Task error occurred", "Task error occurred")
            }
        }

    private fun isChineseLocale(): Boolean =
        locale.language.equals("zh", ignoreCase = true)

    private fun wireKind(kind: TaskNotificationKind): String = when (kind) {
        TaskNotificationKind.APPROVAL -> "approval"
        TaskNotificationKind.QUESTION -> "question"
        TaskNotificationKind.PLAN -> "plan"
        TaskNotificationKind.TASK_COMPLETED -> "task_completed"
        TaskNotificationKind.TASK_FAILED -> "task_failed"
    }

    private fun tagFor(sessionId: String): String =
        sessionId.trim().ifEmpty { "zcode_task" }

    private fun isRunningPhase(phase: String): Boolean =
        phase == RUNNING_PHASE || phase == PREWARMING_PHASE

    private fun isZBotDispatch(clientId: String?): Boolean =
        clientId?.startsWith(ZBOT_DISPATCH_CLIENT_ID_PREFIX) == true

    private fun keyOf(session: SessionStatus): SessionKey =
        SessionKey(session.workspaceId, session.sessionId)
}
