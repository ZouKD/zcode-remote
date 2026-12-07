package dev.zcode.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * 任务结束提醒：一条通知 = 桌面图标红点（系统按通知渲染角标）+ 通知中心条目。
 * 每个实例一条，用实例 id 的 hash 作通知 id，用户打开该实例时撤下。
 * ntfy 通道带推送文案（端·项目 + 任务摘要）时透传；注入检测通道没有内容，用本地默认文案。
 * outcome 区分协议判定的结果：completed/failed/interrupted/needsPermission/needsInput，
 * 空值表示旧版流量通道（只有 interrupted 语义）。
 */
object Notifier {
    private const val CHANNEL_ID = "task_done"

    fun post(
        context: Context,
        instanceId: String,
        instanceName: String,
        pushTitle: String? = null,
        pushText: String? = null,
        interrupted: Boolean = false,
        outcome: String? = null
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = context.getString(R.string.notif_channel_desc) }
        )
        // 点击通知回到该实例的远程页面
        val pi = PendingIntent.getActivity(
            context,
            instanceId.hashCode(),
            WebActivity.intent(context, instanceId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = pushTitle?.takeIf { it.isNotBlank() } ?: context.getString(titleOf(outcome, interrupted))
        val text = pushText?.takeIf { it.isNotBlank() }
            ?: context.getString(textOf(outcome, interrupted), instanceName)
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_computer)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setNumber(InstanceStore.unreadDoneCount(context))
            .build()
        manager.notify(instanceId.hashCode(), notification)
    }

    private fun titleOf(outcome: String?, interrupted: Boolean): Int = when {
        outcome == "failed" -> R.string.notif_title_failed
        outcome == "needsPermission" -> R.string.notif_title_needs_permission
        outcome == "needsInput" -> R.string.notif_title_needs_input
        outcome == "interrupted" || interrupted -> R.string.notif_title_interrupted
        else -> R.string.notif_title
    }

    private fun textOf(outcome: String?, interrupted: Boolean): Int = when {
        outcome == "failed" -> R.string.notif_text_failed
        outcome == "needsPermission" -> R.string.notif_text_needs_permission
        outcome == "needsInput" -> R.string.notif_text_needs_input
        outcome == "interrupted" || interrupted -> R.string.notif_text_interrupted
        else -> R.string.notif_text
    }

    fun cancel(context: Context, instanceId: String) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .cancel(instanceId.hashCode())
    }
}
