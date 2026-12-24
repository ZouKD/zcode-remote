package dev.zcode.remote.terminal

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private fun pending(
    interactionId: String,
    kind: String = "permission",
    toolName: String? = null,
    autoResolution: PendingInteractionAutoResolution? = null,
): PendingInteractionSnapshot = PendingInteractionSnapshot(
    interactionId = interactionId,
    kind = kind,
    toolName = toolName,
    autoResolution = autoResolution,
)

private fun autoResolution(state: String = "visibleCountdown"): PendingInteractionAutoResolution =
    when (state) {
        "snoozed" -> PendingInteractionAutoResolution(
            state = state,
            startedAt = 10L,
            snoozedAt = 20L,
        )
        else -> PendingInteractionAutoResolution(
            state = state,
            startedAt = 10L,
            visibleAt = 15L,
            deadlineAt = 30L,
        )
    }

private fun session(
    sessionId: String = "s-1",
    workspaceId: String = "ws-1",
    title: String = "Task $sessionId",
    phase: String = "running",
    lastOutcome: String? = null,
    lastActivityAt: Long = 1_000L,
    pendingInteraction: PendingInteractionSnapshot? = null,
    permissionCount: Int = 0,
    userInputCount: Int = 0,
    activeInputClientId: String? = null,
): SessionStatus = SessionStatus(
    sessionId = sessionId,
    workspaceId = workspaceId,
    title = title,
    phase = phase,
    lastOutcome = lastOutcome,
    lastActivityAt = lastActivityAt,
    pendingInteraction = pendingInteraction,
    permissionCount = permissionCount,
    userInputCount = userInputCount,
    activeInputClientId = activeInputClientId,
)

class NotificationClassifierTest {
    private fun chineseClassifier(): NotificationClassifier =
        NotificationClassifier(locale = Locale.SIMPLIFIED_CHINESE)

    private fun englishClassifier(): NotificationClassifier =
        NotificationClassifier(locale = Locale.US)

    @Test
    fun firstSnapshotReportsPendingInteractionsWithoutReportingCompletedHistory() {
        val approval = session(pendingInteraction = pending("i-1"))
        val question = session(sessionId = "s-2", pendingInteraction = pending("i-2", kind = "userInput"))
        val plan = session(
            sessionId = "s-3",
            pendingInteraction = pending("i-3", kind = "userInput", toolName = "ExitPlanMode"),
        )
        val autoResolved = session(
            sessionId = "s-4",
            pendingInteraction = pending("i-4", autoResolution = autoResolution()),
        )
        val dispatched = session(
            sessionId = "s-5",
            pendingInteraction = pending("i-5"),
            activeInputClientId = "zworker-dispatch-1",
        )
        val completed = session(sessionId = "s-6", phase = "completedSuccess")
        val sessions = listOf(approval, question, plan, autoResolved, dispatched, completed)
        val classifier = chineseClassifier()

        assertEquals(
            listOf(TaskNotificationKind.APPROVAL, TaskNotificationKind.QUESTION, TaskNotificationKind.PLAN),
            classifier.onSnapshot(sessions, reconnect = false).map { it.kind },
        )
        assertTrue(classifier.onSnapshot(sessions, reconnect = true).isEmpty())
        assertTrue(classifier.onUpserted(question).isEmpty())
    }

    @Test
    fun permissionMapsToApprovalWithExistingChineseCopyAndNoSensitiveContent() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(listOf(session()))
        val sensitiveTitle = "rm -rf / secret code and question text"

        val notifications = classifier.onUpserted(
            session(
                title = sensitiveTitle,
                pendingInteraction = pending("i-1", kind = "permission", toolName = "Bash"),
            ),
        )

        assertEquals(1, notifications.size)
        val notification = notifications.single()
        assertEquals(TaskNotificationKind.APPROVAL, notification.kind)
        assertEquals("ws-1", notification.workspaceId)
        assertEquals("s-1", notification.sessionId)
        assertEquals("需要你的确认", notification.title)
        assertEquals("有一项操作等待你确认", notification.body)
        assertEquals("s-1", notification.tag)
        assertEquals("ws-1:s-1:i-1:open", notification.eventKey)
        assertFalse(notification.title.contains(sensitiveTitle))
        assertFalse(notification.body.contains(sensitiveTitle))
        assertFalse(notification.title.contains("Bash"))
        assertFalse(notification.body.contains("Bash"))

        assertTrue(
            classifier.onUpserted(
                session(
                    title = sensitiveTitle,
                    pendingInteraction = pending("i-1", kind = "permission", toolName = "Bash"),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun userInputMapsToQuestionOrPlanByExitPlanMode() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(
            listOf(
                session(sessionId = "s-question"),
                session(sessionId = "s-plan"),
                session(sessionId = "s-plain"),
            ),
        )

        val question = classifier.onUpserted(
            session(
                sessionId = "s-question",
                title = "hidden user question",
                pendingInteraction = pending(
                    "i-q",
                    kind = "userInput",
                    toolName = "AskUserQuestion",
                ),
            ),
        ).single()
        assertEquals(TaskNotificationKind.QUESTION, question.kind)
        assertEquals("需要你的回复", question.title)
        assertEquals("有问题需要你回复", question.body)
        assertFalse(question.title.contains("hidden user question"))
        assertFalse(question.body.contains("hidden user question"))

        val plan = classifier.onUpserted(
            session(
                sessionId = "s-plan",
                pendingInteraction = pending(
                    "i-p",
                    kind = "userInput",
                    toolName = "ExitPlanMode",
                ),
            ),
        ).single()
        assertEquals(TaskNotificationKind.PLAN, plan.kind)
        assertEquals("计划等待确认", plan.title)
        assertEquals("有一份计划等待你确认", plan.body)

        val plain = classifier.onUpserted(
            session(
                sessionId = "s-plain",
                pendingInteraction = pending("i-plain", kind = "userInput"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.QUESTION, plain.kind)
    }

    @Test
    fun englishCopyFollowsExistingResourcesAndDefaultLocale() {
        val classifier = englishClassifier()
        classifier.resetBaseline(
            listOf(
                session(sessionId = "s-permission"),
                session(sessionId = "s-question"),
                session(sessionId = "s-plan"),
                session(sessionId = "s-completed"),
                session(sessionId = "s-failed"),
            ),
        )

        val permission = classifier.onUpserted(
            session(
                sessionId = "s-permission",
                pendingInteraction = pending("i-1"),
            ),
        ).single()
        assertEquals("Your confirmation is needed", permission.title)
        assertEquals("Task waiting for your confirmation", permission.body)

        val question = classifier.onUpserted(
            session(
                sessionId = "s-question",
                pendingInteraction = pending("i-2", kind = "userInput"),
            ),
        ).single()
        assertEquals("Your response is needed", question.title)
        assertEquals("Your response is needed", question.body)

        val plan = classifier.onUpserted(
            session(
                sessionId = "s-plan",
                pendingInteraction = pending("i-3", kind = "userInput", toolName = "ExitPlanMode"),
            ),
        ).single()
        assertEquals("Plan awaiting approval", plan.title)
        assertEquals("Review the plan to continue.", plan.body)

        val completed = classifier.onUpserted(
            session(sessionId = "s-completed", phase = "completedSuccess", lastActivityAt = 2_000L),
        ).single()
        assertEquals(TaskNotificationKind.TASK_COMPLETED, completed.kind)
        assertEquals("Task completed", completed.title)
        assertEquals("Task completed", completed.body)

        val failed = classifier.onUpserted(
            session(sessionId = "s-failed", phase = "error", lastActivityAt = 2_001L),
        ).single()
        assertEquals(TaskNotificationKind.TASK_FAILED, failed.kind)
        assertEquals("Task error occurred", failed.title)
        assertEquals("Task error occurred", failed.body)

        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
            val defaultChinese = NotificationClassifier()
            defaultChinese.resetBaseline(listOf(session()))
            val chineseNotification = defaultChinese.onUpserted(
                session(pendingInteraction = pending("i-zh")),
            ).single()
            assertEquals("需要你的确认", chineseNotification.title)

            Locale.setDefault(Locale.US)
            val defaultEnglish = NotificationClassifier()
            defaultEnglish.resetBaseline(listOf(session()))
            val englishNotification = defaultEnglish.onUpserted(
                session(pendingInteraction = pending("i-en")),
            ).single()
            assertEquals("Your confirmation is needed", englishNotification.title)
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun multiplePendingInteractionsIncludeSummaryCountWithoutContent() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(
            listOf(
                session(sessionId = "s-approval"),
                session(sessionId = "s-plan"),
                session(sessionId = "s-single"),
            ),
        )

        val approval = classifier.onUpserted(
            session(
                sessionId = "s-approval",
                title = "sensitive prompt body",
                pendingInteraction = pending("i-1", kind = "permission"),
                permissionCount = 2,
                userInputCount = 1,
            ),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, approval.kind)
        assertTrue(approval.body.contains("3 项待确认"))
        assertEquals("需要你的确认", approval.title)
        assertFalse(approval.title.contains("sensitive prompt body"))
        assertFalse(approval.body.contains("sensitive prompt body"))

        val plan = classifier.onUpserted(
            session(
                sessionId = "s-plan",
                pendingInteraction = pending("i-2", kind = "userInput", toolName = "ExitPlanMode"),
                permissionCount = 1,
                userInputCount = 1,
            ),
        ).single()
        assertEquals(TaskNotificationKind.PLAN, plan.kind)
        assertTrue(plan.body.contains("2 项待确认"))

        val single = classifier.onUpserted(
            session(
                sessionId = "s-single",
                pendingInteraction = pending("i-3", kind = "permission"),
                permissionCount = 1,
            ),
        ).single()
        assertEquals("有一项操作等待你确认", single.body)

        val english = englishClassifier()
        english.resetBaseline(listOf(session(sessionId = "s-en")))
        val englishApproval = english.onUpserted(
            session(
                sessionId = "s-en",
                pendingInteraction = pending("i-4", kind = "permission"),
                permissionCount = 3,
            ),
        ).single()
        assertTrue(englishApproval.body.contains("3 pending"))
    }

    @Test
    fun excludesAutoResolutionWorkspaceHookReviewAndCompletedInterrupted() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(
            listOf(
                session(sessionId = "s-auto"),
                session(sessionId = "s-auto-visible"),
                session(sessionId = "s-hook"),
                session(sessionId = "s-interrupted"),
                session(sessionId = "s-prewarm-int"),
                session(sessionId = "s-draft", phase = "draft"),
                session(sessionId = "s-running"),
                session(sessionId = "s-done", phase = "completedSuccess"),
            ),
        )

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-auto",
                    pendingInteraction = pending(
                        "i-auto",
                        kind = "permission",
                        autoResolution = autoResolution("snoozed"),
                    ),
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-auto-visible",
                    pendingInteraction = pending(
                        "i-auto-visible",
                        kind = "userInput",
                        autoResolution = autoResolution("visibleCountdown"),
                    ),
                ),
            ).isEmpty(),
        )
        val afterAuto = classifier.onUpserted(
            session(
                sessionId = "s-auto",
                pendingInteraction = pending("i-normal", kind = "permission"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, afterAuto.kind)
        assertTrue(afterAuto.eventKey.contains("i-normal"))

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-hook",
                    pendingInteraction = pending("i-hook", kind = "workspaceHookReview"),
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-hook",
                    pendingInteraction = pending(
                        "i-hook-tool",
                        kind = "permission",
                        toolName = "workspaceHookReview",
                    ),
                ),
            ).isEmpty(),
        )

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-interrupted",
                    phase = "completedInterrupted",
                    lastActivityAt = 2_000L,
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-interrupted",
                    phase = "error",
                    lastActivityAt = 2_001L,
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-prewarm-int",
                    phase = "prewarming",
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-prewarm-int",
                    phase = "completedInterrupted",
                    lastActivityAt = 2_002L,
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-draft",
                    phase = "completedSuccess",
                    lastActivityAt = 2_003L,
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-running",
                    phase = "running",
                    lastOutcome = "error",
                    lastActivityAt = 2_004L,
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-done",
                    phase = "error",
                    lastActivityAt = 2_005L,
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun zbotDispatchSuppressesAllEventsForRunAndCarriesInitiatorToTerminal() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(
            listOf(
                session(
                    sessionId = "s-zbot",
                    activeInputClientId = "zworker-dispatch-42",
                ),
                session(sessionId = "s-user", activeInputClientId = "client-user"),
                session(sessionId = "s-draft", phase = "draft"),
            ),
        )

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-zbot",
                    pendingInteraction = pending("i-z1", kind = "permission"),
                    activeInputClientId = null,
                ),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-zbot",
                    phase = "completedSuccess",
                    lastActivityAt = 2_000L,
                    activeInputClientId = null,
                ),
            ).isEmpty(),
        )

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-zbot",
                    phase = "running",
                    lastActivityAt = 2_001L,
                    activeInputClientId = "client-user-new",
                ),
            ).isEmpty(),
        )
        val userQuestion = classifier.onUpserted(
            session(
                sessionId = "s-zbot",
                phase = "running",
                lastActivityAt = 2_002L,
                pendingInteraction = pending("i-user", kind = "userInput"),
                activeInputClientId = null,
            ),
        ).single()
        assertEquals(TaskNotificationKind.QUESTION, userQuestion.kind)

        val userPermission = classifier.onUpserted(
            session(
                sessionId = "s-user",
                pendingInteraction = pending("i-u1", kind = "permission"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, userPermission.kind)

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-draft",
                    pendingInteraction = pending("i-z2", kind = "permission"),
                    activeInputClientId = "zworker-dispatch-99",
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun terminalTransitionsNotifyFromRunningOrPrewarmingOnlyAndDedupTerminalKeys() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(
            listOf(
                session(sessionId = "s-run", phase = "running"),
                session(sessionId = "s-pre", phase = "prewarming"),
                session(sessionId = "s-error", phase = "running"),
                session(sessionId = "s-pre-error", phase = "prewarming"),
            ),
        )

        val completed = classifier.onUpserted(
            session(sessionId = "s-run", phase = "completedSuccess", lastActivityAt = 2_000L),
        ).single()
        assertEquals(TaskNotificationKind.TASK_COMPLETED, completed.kind)
        assertEquals("任务已完成", completed.title)
        assertEquals("任务已完成", completed.body)
        assertEquals("ws-1:s-run:2000:task_completed", completed.eventKey)
        assertEquals("s-run", completed.tag)

        assertTrue(
            classifier.onUpserted(
                session(sessionId = "s-run", phase = "completedSuccess", lastActivityAt = 2_000L),
            ).isEmpty(),
        )

        val prewarming = classifier.onUpserted(
            session(sessionId = "s-pre", phase = "completedSuccess", lastActivityAt = 2_001L),
        ).single()
        assertEquals(TaskNotificationKind.TASK_COMPLETED, prewarming.kind)

        val failed = classifier.onUpserted(
            session(sessionId = "s-error", phase = "error", lastActivityAt = 2_002L),
        ).single()
        assertEquals(TaskNotificationKind.TASK_FAILED, failed.kind)
        assertEquals("任务出错", failed.title)
        assertEquals("任务执行失败，请查看", failed.body)

        val prewarmingFailed = classifier.onUpserted(
            session(sessionId = "s-pre-error", phase = "error", lastActivityAt = 2_003L),
        ).single()
        assertEquals(TaskNotificationKind.TASK_FAILED, prewarmingFailed.kind)

        assertTrue(
            classifier.onUpserted(
                session(sessionId = "s-run", phase = "running", lastActivityAt = 2_004L),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(sessionId = "s-run", phase = "completedSuccess", lastActivityAt = 2_000L),
            ).isEmpty(),
        )
        assertTrue(
            classifier.onUpserted(
                session(sessionId = "s-run", phase = "running", lastActivityAt = 2_005L),
            ).isEmpty(),
        )
        val nextCompletion = classifier.onUpserted(
            session(sessionId = "s-run", phase = "completedSuccess", lastActivityAt = 2_005L),
        ).single()
        assertEquals(TaskNotificationKind.TASK_COMPLETED, nextCompletion.kind)
        assertNotEquals(completed.eventKey, nextCompletion.eventKey)
    }

    @Test
    fun resolvedCleanupDoesNotNotifyAndClearsPendingDedup() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(listOf(session(sessionId = "s-1"), session(sessionId = "s-2")))

        val first = classifier.onUpserted(
            session(
                sessionId = "s-1",
                pendingInteraction = pending("i-1", kind = "permission"),
            ),
        ).single()
        assertTrue(
            classifier.onUpserted(
                session(sessionId = "s-1", phase = "running"),
            ).isEmpty(),
        )
        val reopened = classifier.onUpserted(
            session(
                sessionId = "s-1",
                pendingInteraction = pending("i-1", kind = "permission"),
            ),
        ).single()
        assertEquals(first.eventKey, reopened.eventKey)

        val second = classifier.onUpserted(
            session(
                sessionId = "s-2",
                pendingInteraction = pending("i-2", kind = "userInput"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.QUESTION, second.kind)
        classifier.onInteractionResolved("s-2", "i-2")
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-2",
                    pendingInteraction = pending("i-2", kind = "userInput"),
                ),
            ).isEmpty(),
        )
        assertTrue(classifier.onUpserted(session(sessionId = "s-2", phase = "running")).isEmpty())
    }

    @Test
    fun autoResolutionResolvedSkipsCleanupPerOfficialSemantics() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(listOf(session(sessionId = "s-1")))

        val notified = classifier.onUpserted(
            session(
                sessionId = "s-1",
                pendingInteraction = pending("i-1", kind = "permission"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, notified.kind)

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-1",
                    pendingInteraction = pending(
                        "i-1",
                        kind = "permission",
                        autoResolution = autoResolution("hiddenGrace"),
                    ),
                ),
            ).isEmpty(),
        )
        classifier.onInteractionResolved("s-1", "i-1")

        val next = classifier.onUpserted(
            session(
                sessionId = "s-1",
                pendingInteraction = pending("i-2", kind = "permission"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, next.kind)

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-1",
                    pendingInteraction = pending("i-1", kind = "permission"),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun sameSessionNotificationsShareTagAndDuplicateUpsertsDoNotRepeat() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(
            listOf(
                session(sessionId = "s-1"),
                session(sessionId = "s-2"),
            ),
        )

        val approval = classifier.onUpserted(
            session(
                sessionId = "s-1",
                pendingInteraction = pending("i-1", kind = "permission"),
            ),
        ).single()
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-1",
                    title = "changed title",
                    lastActivityAt = 1_500L,
                    pendingInteraction = pending("i-1", kind = "permission"),
                ),
            ).isEmpty(),
        )

        val question = classifier.onUpserted(
            session(
                sessionId = "s-1",
                pendingInteraction = pending("i-2", kind = "userInput"),
            ),
        ).single()
        val completed = classifier.onUpserted(
            session(
                sessionId = "s-1",
                phase = "completedSuccess",
                lastActivityAt = 2_000L,
            ),
        ).single()
        val otherTask = classifier.onUpserted(
            session(
                sessionId = "s-2",
                pendingInteraction = pending("i-3", kind = "permission"),
            ),
        ).single()

        assertEquals("s-1", approval.tag)
        assertEquals(approval.tag, question.tag)
        assertEquals(approval.tag, completed.tag)
        assertEquals("s-2", otherTask.tag)
        assertNotEquals(approval.tag, otherTask.tag)
        assertNotEquals(question.eventKey, completed.eventKey)
    }

    @Test
    fun onRemovedClearsBaselineActiveAndDedupForSession() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(
            listOf(
                session(sessionId = "s-1"),
                session(sessionId = "s-2"),
            ),
        )
        classifier.onUpserted(
            session(sessionId = "s-1", pendingInteraction = pending("i-1")),
        )
        classifier.onUpserted(
            session(sessionId = "s-2", pendingInteraction = pending("i-1")),
        )

        classifier.onRemoved("s-1")

        assertTrue(
            classifier.onUpserted(
                session(sessionId = "s-2", pendingInteraction = pending("i-1")),
            ).isEmpty(),
        )
        assertTrue(classifier.onUpserted(session(sessionId = "s-1", phase = "completedSuccess")).isEmpty())
        assertTrue(classifier.onUpserted(session(sessionId = "s-1")).isEmpty())
        val readded = classifier.onUpserted(
            session(sessionId = "s-1", pendingInteraction = pending("i-1")),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, readded.kind)
    }

    @Test
    fun newSessionDeltaEmitsNewPendingAndWorkspaceKeysAreIsolated() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(listOf(session(sessionId = "s-existing", workspaceId = "ws-1")))

        val newSession = classifier.onUpserted(
            session(
                sessionId = "s-new",
                workspaceId = "ws-2",
                pendingInteraction = pending("i-1", kind = "permission"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, newSession.kind)
        assertEquals("ws-2", newSession.workspaceId)
        assertEquals("s-new", newSession.sessionId)
        assertEquals("s-new", newSession.tag)
        assertEquals("ws-2:s-new:i-1:open", newSession.eventKey)

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-new",
                    workspaceId = "ws-2",
                    pendingInteraction = pending("i-1", kind = "permission"),
                ),
            ).isEmpty(),
        )
        val workspaceOne = classifier.onUpserted(
            session(
                sessionId = "s-new",
                workspaceId = "ws-1",
                pendingInteraction = pending("i-1", kind = "permission"),
            ),
        ).single()
        assertEquals("ws-1", workspaceOne.workspaceId)
        assertEquals("ws-1:s-new:i-1:open", workspaceOne.eventKey)
    }

    @Test
    fun reconnectSnapshotDiffsAgainstSavedBaseline() {
        val classifier = chineseClassifier()
        classifier.onSnapshot(
            listOf(
                session(sessionId = "s-pending", phase = "running"),
                session(sessionId = "s-notified", phase = "running"),
                session(sessionId = "s-disappeared", phase = "running"),
                session(sessionId = "s-terminal", phase = "running"),
                session(sessionId = "s-pre-terminal", phase = "prewarming"),
                session(sessionId = "s-interrupted", phase = "running"),
                session(sessionId = "s-zbot", phase = "running", activeInputClientId = "zworker-dispatch-7"),
                session(sessionId = "s-auto", phase = "running"),
            ),
            reconnect = false,
        )
        classifier.onUpserted(
            session(
                sessionId = "s-notified",
                pendingInteraction = pending("i-notified", kind = "permission"),
            ),
        ).single()
        classifier.onUpserted(
            session(
                sessionId = "s-disappeared",
                pendingInteraction = pending("i-disappeared", kind = "permission"),
            ),
        ).single()

        val notifications = classifier.onSnapshot(
            listOf(
                session(
                    sessionId = "s-pending",
                    pendingInteraction = pending("i-new", kind = "permission"),
                    permissionCount = 2,
                    userInputCount = 1,
                ),
                session(
                    sessionId = "s-notified",
                    pendingInteraction = pending("i-notified", kind = "permission"),
                ),
                session(sessionId = "s-disappeared", phase = "running"),
                session(
                    sessionId = "s-terminal",
                    phase = "completedSuccess",
                    lastActivityAt = 3_000L,
                ),
                session(
                    sessionId = "s-pre-terminal",
                    phase = "error",
                    lastActivityAt = 3_001L,
                ),
                session(
                    sessionId = "s-interrupted",
                    phase = "completedInterrupted",
                    lastActivityAt = 3_002L,
                ),
                session(
                    sessionId = "s-zbot",
                    phase = "completedSuccess",
                    lastActivityAt = 3_003L,
                ),
                session(
                    sessionId = "s-auto",
                    pendingInteraction = pending(
                        "i-auto",
                        kind = "permission",
                        autoResolution = autoResolution("visibleCountdown"),
                    ),
                ),
                session(
                    sessionId = "s-new-session",
                    pendingInteraction = pending("i-new-session", kind = "userInput"),
                ),
            ),
            reconnect = true,
        )

        assertEquals(
            listOf(
                TaskNotificationKind.APPROVAL,
                TaskNotificationKind.TASK_COMPLETED,
                TaskNotificationKind.TASK_FAILED,
                TaskNotificationKind.QUESTION,
            ),
            notifications.map { it.kind },
        )
        assertEquals("s-pending", notifications[0].sessionId)
        assertTrue(notifications[0].body.contains("3 项待确认"))
        assertEquals("s-terminal", notifications[1].sessionId)
        assertEquals("s-pre-terminal", notifications[2].sessionId)
        assertEquals("s-new-session", notifications[3].sessionId)

        assertTrue(
            classifier.onSnapshot(
                listOf(
                    session(sessionId = "s-pending", pendingInteraction = pending("i-new", kind = "permission")),
                    session(sessionId = "s-notified", pendingInteraction = pending("i-notified", kind = "permission")),
                    session(sessionId = "s-terminal", phase = "completedSuccess", lastActivityAt = 3_000L),
                ),
                reconnect = true,
            ).isEmpty(),
        )

        val afterCleanup = classifier.onUpserted(
            session(
                sessionId = "s-disappeared",
                pendingInteraction = pending("i-disappeared", kind = "permission"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, afterCleanup.kind)
    }

    @Test
    fun reconnectSnapshotReportsPendingWithoutReportingUnobservedTerminalStates() {
        val classifier = chineseClassifier()
        val pendingSession = session(sessionId = "s-pending", pendingInteraction = pending("i-1"))
        val completedSession = session(sessionId = "s-terminal", phase = "completedSuccess")
        assertEquals(
            TaskNotificationKind.APPROVAL,
            classifier.onSnapshot(listOf(pendingSession, completedSession), reconnect = true).single().kind,
        )

        val warm = chineseClassifier()
        warm.resetBaseline(
            listOf(
                session(sessionId = "s-draft", phase = "draft"),
                session(sessionId = "s-done", phase = "completedSuccess"),
                session(sessionId = "s-int", phase = "completedInterrupted"),
            ),
        )
        assertTrue(
            warm.onSnapshot(
                listOf(
                    session(sessionId = "s-draft", phase = "completedSuccess", lastActivityAt = 4_000L),
                    session(sessionId = "s-done", phase = "error", lastActivityAt = 4_001L),
                    session(sessionId = "s-int", phase = "error", lastActivityAt = 4_002L),
                ),
                reconnect = true,
            ).isEmpty(),
        )
    }

    @Test
    fun boundedSeenEvictsOldestKeysWhileRetainingRecentOnes() {
        val total = MAX_SEEN_NOTIFICATION_KEYS + 1
        val classifier = chineseClassifier()
        classifier.resetBaseline((0 until total).map { session(sessionId = "s-$it") })

        for (index in 0 until MAX_SEEN_NOTIFICATION_KEYS) {
            val notifications = classifier.onUpserted(
                session(
                    sessionId = "s-$index",
                    pendingInteraction = pending("i-$index", kind = "permission"),
                ),
            )
            assertEquals(1, notifications.size)
        }
        val extra = classifier.onUpserted(
            session(
                sessionId = "s-${MAX_SEEN_NOTIFICATION_KEYS}",
                pendingInteraction = pending("i-${MAX_SEEN_NOTIFICATION_KEYS}", kind = "permission"),
            ),
        )
        assertEquals(1, extra.size)

        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-0",
                    pendingInteraction = pending(
                        "i-0",
                        kind = "permission",
                        autoResolution = autoResolution("hiddenGrace"),
                    ),
                ),
            ).isEmpty(),
        )
        assertEquals(
            1,
            classifier.onUpserted(
                session(
                    sessionId = "s-0",
                    pendingInteraction = pending("i-0-other", kind = "permission"),
                ),
            ).size,
        )
        val oldestReopened = classifier.onUpserted(
            session(
                sessionId = "s-0",
                pendingInteraction = pending("i-0", kind = "permission"),
            ),
        )
        assertEquals(1, oldestReopened.size)

        val recentIndex = MAX_SEEN_NOTIFICATION_KEYS - 1
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-$recentIndex",
                    pendingInteraction = pending(
                        "i-$recentIndex",
                        kind = "permission",
                        autoResolution = autoResolution("hiddenGrace"),
                    ),
                ),
            ).isEmpty(),
        )
        assertEquals(
            1,
            classifier.onUpserted(
                session(
                    sessionId = "s-$recentIndex",
                    pendingInteraction = pending("i-$recentIndex-other", kind = "permission"),
                ),
            ).size,
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-$recentIndex",
                    pendingInteraction = pending("i-$recentIndex", kind = "permission"),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun restartingObservationKeepsInteractionDeduplicationWithinAnInstance() {
        val credentials = TerminalCredentials("test-token", "https://example.com", "device-1", deviceMid = null)
        val pendingSession = session(pendingInteraction = pending("i-1"))
        val runningSession = session(sessionId = "s-running")
        val completedSession = runningSession.copy(phase = "completedSuccess")
        val newQuestion = session(sessionId = "s-new", pendingInteraction = pending("i-2", kind = "userInput"))
        try {
            val first = ProcessNotificationBaseline.prepare("instance-1", credentials)
            assertEquals(
                TaskNotificationKind.APPROVAL,
                first.classifier.onSnapshot(listOf(pendingSession, runningSession), reconnect = false).single().kind,
            )
            ProcessNotificationBaseline.markBaselineEstablished(first.signature)
            ProcessNotificationBaseline.clearObservationBaseline()

            val restarted = ProcessNotificationBaseline.prepare("instance-1", credentials)
            assertFalse(restarted.hasExistingBaseline)
            val notifications = restarted.classifier.onSnapshot(
                listOf(pendingSession, completedSession, newQuestion),
                reconnect = restarted.hasExistingBaseline,
            )
            assertEquals(listOf(TaskNotificationKind.QUESTION), notifications.map { it.kind })

            val other = ProcessNotificationBaseline.prepare("instance-2", credentials)
            assertFalse(other.hasExistingBaseline)
            assertEquals(
                TaskNotificationKind.APPROVAL,
                other.classifier.onSnapshot(listOf(pendingSession), reconnect = false).single().kind,
            )
        } finally {
            ProcessNotificationBaseline.reset()
        }
    }

    @Test
    fun resetBaselineAndColdSnapshotClearPreviousState() {
        val classifier = chineseClassifier()
        classifier.resetBaseline(
            listOf(session(sessionId = "s-1", activeInputClientId = "zworker-dispatch-1")),
        )
        assertTrue(
            classifier.onUpserted(
                session(
                    sessionId = "s-1",
                    pendingInteraction = pending("i-1", kind = "permission"),
                ),
            ).isEmpty(),
        )

        classifier.resetBaseline(
            listOf(session(sessionId = "s-1", activeInputClientId = "client-user")),
        )
        val afterReset = classifier.onUpserted(
            session(
                sessionId = "s-1",
                pendingInteraction = pending("i-1", kind = "permission"),
            ),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, afterReset.kind)

        classifier.resetBaseline(
            listOf(session(sessionId = "s-1", activeInputClientId = "client-user")),
        )
        val terminal = classifier.onUpserted(
            session(
                sessionId = "s-1",
                phase = "completedSuccess",
                lastActivityAt = 5_000L,
                activeInputClientId = "client-user",
            ),
        ).single()
        assertEquals(TaskNotificationKind.TASK_COMPLETED, terminal.kind)

        classifier.resetBaseline(listOf(session(sessionId = "s-2")))
        classifier.onUpserted(
            session(sessionId = "s-2", pendingInteraction = pending("i-2", kind = "permission")),
        ).single()
        assertTrue(
            classifier.onSnapshot(
                listOf(session(sessionId = "s-2")),
                reconnect = false,
            ).isEmpty(),
        )
        val afterColdSnapshot = classifier.onUpserted(
            session(sessionId = "s-2", pendingInteraction = pending("i-2", kind = "permission")),
        ).single()
        assertEquals(TaskNotificationKind.APPROVAL, afterColdSnapshot.kind)
    }
}
