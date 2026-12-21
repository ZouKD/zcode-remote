package dev.zcode.remote

import android.app.Notification
import android.app.NotificationChannel
import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * 任务结束提醒：一条通知 = 桌面图标红点（系统按通知渲染角标）+ 通知中心条目。
 * 每个实例一条，用实例 id 的 hash 作通知 id，用户打开该实例时撤下。
 * ntfy 通道带推送文案（端·项目 + 任务摘要）时透传；注入检测通道没有内容，用本地默认文案。
 * outcome 区分协议判定的结果：completed/failed/interrupted/needsPermission/needsInput，
 * 空值表示旧版流量通道（只有 interrupted 语义）。
 * sessionTitle 来自中继协议的会话标题，有则正文改为「实例名」· 标题，便于区分多个并行任务。
 */
object Notifier {
    private const val CHANNEL_ID = "task_done"

    /** 会话标题在通知正文里的最大字符数，超出截断加省略号 */
    internal const val SESSION_TITLE_MAX = 24

    fun post(
        context: Context,
        instanceId: String,
        instanceName: String,
        pushTitle: String? = null,
        pushText: String? = null,
        interrupted: Boolean = false,
        outcome: String? = null,
        sessionTitle: String? = null
    ) {
        if (!canPost(context)) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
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
            ?: sessionTitle?.trim()?.takeIf { it.isNotEmpty() }?.let {
                context.getString(R.string.notif_text_session, instanceName, truncateTitle(it))
            }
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
        outcome == "plan" -> R.string.notif_title_plan
        outcome == "interrupted" || interrupted -> R.string.notif_title_interrupted
        else -> R.string.notif_title
    }

    /** 会话标题超出上限时按字素簇截断加省略号，保证 emoji 组合（ZWJ/国旗/肤色）不被劈开，也与苹果端语义一致 */
    internal fun truncateTitle(title: String, max: Int = SESSION_TITLE_MAX): String {
        if (max <= 0) return if (title.isEmpty()) title else "…"
        val bi = java.text.BreakIterator.getCharacterInstance()
        bi.setText(title)
        val cuts = ArrayList<Int>()
        var i = bi.first()
        while (i != java.text.BreakIterator.DONE) {
            cuts.add(i)
            i = bi.next()
        }
        // cuts 首元素是 0、末元素是串尾；字素簇数 = cuts.size - 1
        if (cuts.size - 1 <= max) return title
        var cut = cuts[max]
        // JVM 的 BreakIterator 不把 ZWJ 序列、变体选择符、肤色修饰符、区域指示符对当一个字形，
        // 切点落在这些序列中间时往后推到序列结束
        while (cut < title.length) {
            val prev = title.codePointBefore(cut)
            val next = title.codePointAt(cut)
            if (!joinsWithNext(prev, next)) break
            cut = cuts.firstOrNull { it > cut } ?: break
        }
        return title.substring(0, cut) + "…"
    }

    /** 判断切点两侧的码点是否属于同一个字形（只需处理 JVM BreakIterator 不合并的几类） */
    private fun joinsWithNext(prev: Int, next: Int): Boolean =
        prev == 0x200D || next == 0x200D ||
            next in 0xFE00..0xFE0F || next in 0x1F3FB..0x1F3FF ||
            (prev in 0x1F1E6..0x1F1FF && next in 0x1F1E6..0x1F1FF)

    private fun textOf(outcome: String?, interrupted: Boolean): Int = when {
        outcome == "failed" -> R.string.notif_text_failed
        outcome == "needsPermission" -> R.string.notif_text_needs_permission
        outcome == "needsInput" -> R.string.notif_text_needs_input
        outcome == "plan" -> R.string.notif_text_plan
        outcome == "interrupted" || interrupted -> R.string.notif_text_interrupted
        else -> R.string.notif_text
    }

    /** 通知权限与系统总开关都就绪时才允许发提醒 */
    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return manager.areNotificationsEnabled()
    }

    fun cancel(context: Context, instanceId: String) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .cancel(instanceId.hashCode())
    }
}
