package dev.zcode.remote

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 版本号比较 */
object AppVersion {
    /** 把 1.10.0 拆成数字段，含非数字段视为无效 */
    fun parse(raw: String): List<Int>? {
        val parts = raw.trim().split(".")
        return parts.map { it.toIntOrNull() ?: return null }
    }

    /** 判断 candidate 是否比 current 新，缺段按 0 */
    fun isNewer(candidate: List<Int>, current: List<Int>): Boolean {
        for (i in 0 until maxOf(candidate.size, current.size)) {
            val a = candidate.getOrElse(i) { 0 }
            val b = current.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }
}

/** 最新版指针文件指向的安卓更新包 */
data class ApkRelease(val version: String, val apkUrl: String)

object ReleaseFeed {
    /** 解析仓库里的安卓最新版指针文件，仅接受 https 下载地址 */
    fun parse(json: String): ApkRelease? {
        val feed = JSONObject(json)
        val url = feed.optString("url")
        if (!url.startsWith("https://")) return null
        return ApkRelease(feed.optString("version"), url)
    }
}

object AppUpdater {

    // 更新源必须与本包签名同源：系统拒绝安装签名不同的覆盖包
    private const val REPO = "ZouKD/zcode-remote"
    // 读仓库里的指针文件而非 Release 接口：接口的匿名配额按出口 IP 共享，走代理时常被别人用光
    private const val FEED_URL = "https://raw.githubusercontent.com/$REPO/main/app/latest.json"

    /** 比本机新的版本，null = 没有可用更新 */
    @Volatile
    var latest: ApkRelease? = null
        private set

    /** 手动检查更新的结果 */
    sealed interface UpdateCheck {
        data class Found(val release: ApkRelease) : UpdateCheck
        data object UpToDate : UpdateCheck
        data object Failed : UpdateCheck
    }

    /** 手动检查更新，结束后在主线程回调 */
    fun check(context: Context, onResult: (UpdateCheck) -> Unit) {
        val appContext = context.applicationContext
        Thread {
            val remote = runCatching { fetchLatest() }.getOrNull()
            val remoteVersion = remote?.let { AppVersion.parse(it.version) }
            val localVersion = runCatching { localVersion(appContext) }.getOrNull()
            val result = if (remote == null || localVersion == null) {
                UpdateCheck.Failed
            } else if (remoteVersion != null && AppVersion.isNewer(remoteVersion, localVersion)) {
                latest = remote
                UpdateCheck.Found(remote)
            } else {
                latest = null
                UpdateCheck.UpToDate
            }
            Handler(Looper.getMainLooper()).post { onResult(result) }
        }.start()
    }

    private fun fetchLatest(): ApkRelease? {
        val conn = URL(FEED_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "ZCodeRemote")
            if (conn.responseCode != 200) return null
            return ReleaseFeed.parse(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    private fun localVersion(context: Context): List<Int>? =
        AppVersion.parse(context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "")

    /** 下载更新包并交给系统安装器，其后由系统弹确认框 */
    fun install(
        context: Context,
        release: ApkRelease,
        onProgress: (Int) -> Unit,
        onDone: () -> Unit,
    ) {
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        Thread {
            // 下载或提交任一步失败都只提示，不让后台线程的异常冒到主线程
            val committed = runCatching { stage(appContext, release, onProgress, mainHandler) }
            mainHandler.post {
                if (committed.isFailure) toast(appContext, R.string.update_failed)
                onDone()
            }
        }.start()
    }

    /** 下载更新包写入新的安装会话并提交，系统随后回调 InstallResultReceiver */
    private fun stage(
        context: Context,
        release: ApkRelease,
        onProgress: (Int) -> Unit,
        mainHandler: Handler,
    ) {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        val installer = context.packageManager.packageInstaller
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            val conn = URL(release.apkUrl).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 30_000
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    session.openWrite("base.apk", 0, -1).use { output ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            if (total > 0) mainHandler.post { onProgress((done * 100 / total).toInt()) }
                        }
                        session.fsync(output)
                    }
                }
            } finally {
                conn.disconnect()
            }
            session.commit(statusIntent(context, sessionId).intentSender)
        } catch (e: Exception) {
            session.abandon()
            throw e
        }
    }

    // 系统发送回调时要往里填状态码与确认框 Intent，必须是可变的
    private fun statusIntent(context: Context, sessionId: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            sessionId,
            Intent(context, InstallResultReceiver::class.java),
            PendingIntent.FLAG_MUTABLE
        )
}

/** 安装会话的结果回调 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        @Suppress("DEPRECATION")
        val confirm = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
        // 旧系统上「待用户确认」与「用户取消」同用 STATUS_FAILURE_ABORTED，以是否附带确认框为准
        if (confirm != null) {
            context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        // 成功后应用即被系统重启；用户在确认框点取消属正常操作
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            else -> toast(context, R.string.install_failed)
        }
    }
}

private fun toast(context: Context, resId: Int) {
    Toast.makeText(context.applicationContext, resId, Toast.LENGTH_LONG).show()
}
