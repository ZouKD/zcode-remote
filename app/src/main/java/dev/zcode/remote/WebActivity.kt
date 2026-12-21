package dev.zcode.remote

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.zcode.remote.databinding.ActivityWebBinding
import dev.zcode.remote.terminal.BrowserSessionParser
import dev.zcode.remote.terminal.CredentialStore
import dev.zcode.remote.terminal.HandoffResumeAction
import dev.zcode.remote.terminal.NativeTerminalService
import dev.zcode.remote.terminal.TerminalOwner
import dev.zcode.remote.terminal.WebTerminalHost
import dev.zcode.remote.terminal.WebViewTerminalScripts
import dev.zcode.remote.terminal.decideHandoffResumeAction
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class WebActivity : Activity() {

    private lateinit var binding: ActivityWebBinding
    /** 实际承载页面的 WebView（可能带实例隔离 Profile，顶替了 XML 里的占位）。 */
    private lateinit var web: WebView
    private var instance: Instance? = null
    private var resumed = false
    /** 网页文件选择器的回调：结果经 onActivityResult 回填，取消也要回填 null 否则页面一直等待。 */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pageLoading = false
    private var pauseConfirmedForHandoff = false

    private val terminalHost = object : WebTerminalHost {
        override fun isRemotePageValid(): Boolean {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                return false
            }
            if (!::web.isInitialized) {
                return false
            }
            if (pageLoading || binding.error.visibility == View.VISIBLE) {
                return false
            }
            val currentUrl = runCatching { web.url }.getOrNull()
            return isCurrentRemotePageUrl(currentUrl)
        }

        override suspend fun isRemotePageReadyForHandoff(): Boolean {
            if (!isRemotePageValid()) {
                return false
            }
            return evaluateOnMain(WebViewTerminalScripts.READY_FUNCTION) == "true"
        }

        override suspend fun pauseRemoteSockets(timeoutMs: Long): Boolean {
            pauseConfirmedForHandoff = false
            val timeout = timeoutMs.coerceAtLeast(1L)
            if (!isRemotePageValid()) {
                return false
            }
            val result = withTimeoutOrNull(timeout) {
                val pauseResult = evaluateOnMain(WebViewTerminalScripts.PAUSE_FUNCTION)
                if (pauseResult != "true") {
                    return@withTimeoutOrNull false
                }
                while (isRemotePageValid()) {
                    when (evaluateOnMain(WebViewTerminalScripts.SOCKETS_CLOSED_FUNCTION)) {
                        "true" -> return@withTimeoutOrNull true
                        "false" -> delay(SOCKET_CLOSE_POLL_INTERVAL_MS)
                        else -> return@withTimeoutOrNull false
                    }
                }
                false
            }
            val confirmed = result == true
            if (confirmed) {
                pauseConfirmedForHandoff = true
            }
            return confirmed
        }

        override fun resumeRemoteSockets() {
            runOnMain {
                if (!::web.isInitialized) {
                    pauseConfirmedForHandoff = false
                    return@runOnMain
                }
                val pauseConfirmed = pauseConfirmedForHandoff
                pauseConfirmedForHandoff = false
                val currentUrl = runCatching { web.url }.getOrNull()
                val action = decideHandoffResumeAction(
                    pauseConfirmed = pauseConfirmed,
                    hasValidRemoteUrl = isCurrentRemotePageUrl(currentUrl),
                )
                val reloaded = action == HandoffResumeAction.RELOAD_PAGE &&
                    runCatching {
                        hideError()
                        web.reload()
                        true
                    }.getOrDefault(false)
                if (!reloaded) {
                    runCatching {
                        web.evaluateJavascript(WebViewTerminalScripts.RESUME_FUNCTION, null)
                    }
                }
            }
        }

        override fun reloadRemotePage(url: String?): Boolean {
            val target = url?.trim()?.takeIf { it.isNotEmpty() }
            val action = Runnable {
                if (!::web.isInitialized) {
                    return@Runnable
                }
                pauseConfirmedForHandoff = false
                hideError()
                runCatching {
                    val current = web.url
                    if (target == null || target == current) {
                        web.reload()
                    } else {
                        web.loadUrl(target)
                    }
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run()
            } else {
                Handler(Looper.getMainLooper()).post(action)
            }
            return true
        }
    }

    private suspend fun evaluateOnMain(script: String): String? =
        suspendCancellableCoroutine { continuation ->
            val action = Runnable {
                if (!continuation.isActive) {
                    return@Runnable
                }
                if (!::web.isInitialized) {
                    continuation.resume(null)
                    return@Runnable
                }
                val evaluated = runCatching {
                    web.evaluateJavascript(script) { value ->
                        if (continuation.isActive) {
                            continuation.resume(value)
                        }
                    }
                }
                if (evaluated.isFailure && continuation.isActive) {
                    continuation.resume(null)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run()
            } else {
                Handler(Looper.getMainLooper()).post(action)
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val id = intent.getStringExtra(EXTRA_ID)
        instance = id?.let { target -> InstanceStore.load(this).firstOrNull { it.id == target } }
        if (instance == null) {
            finish(); return
        }
        instance?.let {
            it.lastOpenedAt = System.currentTimeMillis()
            InstanceStore.upsert(this, it)
        }

        web = createIsolatedWebView(instance!!.id)

        binding.btnRetry.setHapticClickListener {
            hideError()
            instance?.let { web.loadUrl(it.url) }
        }
        // 下拉刷新：页面卡死时的就地恢复手段
        binding.pull.setup(web, binding.refreshSpinner) {
            hideError()
            web.reload()
        }

        configureWebView()
        applyInstanceState()
        WebTerminalHostRegistry.register(terminalHost, instance!!.id, instance!!.name)
        installDocumentStartScript(instance!!)
        web.loadUrl(instance!!.url)
        NativeTerminalService.prepare(applicationContext, instance!!.id, instance!!.name)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // 用户正在看这台电脑，红点与提醒就地消化
        instance?.let {
            InstanceStore.clearDone(this, it.id)
            Notifier.cancel(this, it.id)
        }
        // 编辑页可能改了名称/常亮开关/网址，回来时同步
        val id = instance?.id ?: return
        val fresh = InstanceStore.load(this).firstOrNull { it.id == id } ?: run {
            finish(); return
        }
        val old = instance
        instance = fresh
        applyInstanceState()
        LastPage.markPage(this, fresh.id)
        WebTerminalHostRegistry.updateInstance(fresh.id, fresh.name)
        if (old != null && old.url != fresh.url && binding.error.visibility != View.VISIBLE) {
            pauseConfirmedForHandoff = false
            installDocumentStartScript(fresh)
            web.loadUrl(fresh.url)
        }
        TerminalHandoff.processCoordinator(this).onAppForeground()
        NativeTerminalService.prepare(applicationContext, fresh.id, fresh.name)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val id = intent.getStringExtra(EXTRA_ID) ?: return
        val fresh = InstanceStore.load(this).firstOrNull { it.id == id } ?: return
        val switched = fresh.id != instance?.id
        instance = fresh
        applyInstanceState()
        LastPage.markPage(this, fresh.id)
        if (switched) {
            TerminalHandoff.processCoordinator(this).onWebPageClosed()
            pauseConfirmedForHandoff = false
            CredentialStore(applicationContext).clear()
            WebTerminalHostRegistry.updateInstance(fresh.id, fresh.name)
            installDocumentStartScript(fresh)
            hideError()
            web.loadUrl(fresh.url)
            NativeTerminalService.prepare(applicationContext, fresh.id, fresh.name)
        } else {
            WebTerminalHostRegistry.updateInstance(fresh.id, fresh.name)
        }
    }

    override fun onBackPressed() {
        when {
            binding.error.visibility == View.VISIBLE -> finish()
            web.canGoBack() -> web.goBack()
            else -> super.onBackPressed()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE_CHOOSER) return
        val callback = fileChooserCallback ?: return
        fileChooserCallback = null
        if (resultCode != RESULT_OK || data == null) {
            callback.onReceiveValue(null)
            return
        }
        // 系统的 parseResult 只读 Intent.getData()，多选结果放在 ClipData 里，需要自行取
        val clip = data.clipData
        val uris: Array<Uri>? = if (clip != null && clip.itemCount > 0) {
            Array(clip.itemCount) { clip.getItemAt(it).uri }
        } else {
            data.data?.let { arrayOf(it) }
        }
        callback.onReceiveValue(uris)
    }

    private fun applyInstanceState() {
        val instance = this.instance ?: return
        if (instance.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /**
     * 创建绑定到该实例隔离 Profile 的 WebView，顶替 XML 里的占位（同位置、同布局参数）。
     * 每实例一个 Profile：cookie/登录态按电脑隔离，不同电脑可各登各的智谱账号。
     * 老内核不支持 MULTI_PROFILE 时留在默认 Profile（全局共享，只能同时登一个账号）。
     */
    private fun createIsolatedWebView(instanceId: String): WebView {
        val created = WebView(this)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance().getOrCreateProfile(webViewProfileName(instanceId))
            WebViewCompat.setProfile(created, webViewProfileName(instanceId))
        }
        val parent = binding.web.parent as ViewGroup
        parent.addView(created, parent.indexOfChild(binding.web), binding.web.layoutParams)
        parent.removeView(binding.web)
        return created
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        web.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        web.addJavascriptInterface(TaskBridge(), DetectorJs.BRIDGE_NAME)

        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                pageLoading = true
                // 页面脚本执行前注入检测器（包一层 WebSocket 统计流量）
                view.evaluateJavascript(DetectorJs.source, null)
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageLoading = false
                binding.pull.finishRefresh()
                // 兜底：脚本内幂等，重复注入无害
                view.evaluateJavascript(DetectorJs.source, null)
                if (binding.error.visibility != View.VISIBLE &&
                    isCurrentRemotePageUrl(view.url ?: url)
                ) {
                    TerminalHandoff.processCoordinator(this@WebActivity).onWebPageAvailable()
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                return when (scheme) {
                    "https" -> false // 站内继续用 WebView 加载（保持会话）
                    "http" -> {
                        Toast.makeText(this@WebActivity, R.string.toast_not_supported, Toast.LENGTH_SHORT).show()
                        true
                    }
                    "mailto", "tel", "sms", "geo", "intent" -> {
                        openExternally(request.url.toString())
                        true
                    }
                    else -> true
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // 安全策略：一律不放行证书错误
                handler.cancel()
                pageLoading = false
                binding.pull.finishRefresh()
                showError(getString(R.string.error_ssl))
            }

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: WebResourceError
            ) {
                if (request.isForMainFrame) {
                    pageLoading = false
                    binding.pull.finishRefresh()
                    showError(getString(R.string.error_network))
                }
            }

            override fun onReceivedHttpError(
                view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse
            ) {
                if (request.isForMainFrame) {
                    pageLoading = false
                    binding.pull.finishRefresh()
                    showError(getString(R.string.error_http, errorResponse.statusCode))
                }
            }
        }
        web.setDownloadListener { url, _, _, _, _ ->
            if (url.isNotBlank()) openExternally(url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.progress.visibility =
                    if (newProgress < 100 && binding.error.visibility != View.VISIBLE) View.VISIBLE
                    else View.GONE
            }

            /** 接住页面的 input[type=file]：交给系统文件选择器，结果在 onActivityResult 回填 */
            override fun onShowFileChooser(
                view: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: WebChromeClient.FileChooserParams,
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                return try {
                    startActivityForResult(fileChooserParams.createIntent(), REQ_FILE_CHOOSER)
                    true
                } catch (e: ActivityNotFoundException) {
                    fileChooserCallback = null
                    Toast.makeText(this@WebActivity, R.string.toast_not_supported, Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }
    }

    private fun installDocumentStartScript(inst: Instance) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return
        }
        val origin = originOf(inst.url) ?: return
        val uri = runCatching { Uri.parse(inst.url) }.getOrNull()
        val sid = uri?.getQueryParameter("sid")
        val mid = uri?.getQueryParameter("mid")
        runCatching {
            WebViewCompat.addDocumentStartJavaScript(
                web,
                WebViewTerminalScripts.documentStart(sid, mid),
                setOf(origin),
            )
        }.onFailure { error ->
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "document-start script install failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun originOf(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = uri.port
        val hostPart = if (host.contains(':')) "[$host]" else host
        return if (port == -1 || port == defaultPort) {
            "$scheme://$hostPart"
        } else {
            "$scheme://$hostPart:$port"
        }
    }

    private fun isCurrentRemotePageUrl(url: String?): Boolean {
        val inst = instance ?: return false
        val target = originOf(url) ?: return false
        val expected = originOf(inst.url) ?: return false
        return target == expected
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            Handler(Looper.getMainLooper()).post(action)
        }
    }

    /** 供注入脚本回调：任务结束提醒、登录态同步 + 下拉刷新防误触探测。 */
    private inner class TaskBridge {
        @JavascriptInterface
        fun onTaskFinished(payload: String) {
            val target = instance ?: return
            if (resumed) return // 双保险：页面认为不可见但本页其实在前台
            if (pauseConfirmedForHandoff) return
            if (TerminalHandoff.processCoordinator(this@WebActivity).owner() == TerminalOwner.NATIVE) {
                return
            }
            // payload: {outcome:"completed"|"failed"|"interrupted"|"needsPermission"|"needsInput", title?:"会话标题"}
            // 为协议判定结果；旧版流量通道为 {"watchedMs":N} / {"interrupted":true}
            val obj = runCatching { JSONObject(payload) }.getOrNull()
            val interrupted = obj?.optBoolean("interrupted") ?: false
            val outcome = obj?.optString("outcome")?.takeIf { it.isNotBlank() }
            val sessionTitle = (obj?.opt("title") as? String)?.takeIf { it.isNotBlank() }
            runOnUiThread {
                InstanceStore.markDone(this@WebActivity, target.id)
                Notifier.post(
                    this@WebActivity, target.id, target.name,
                    interrupted = interrupted, outcome = outcome, sessionTitle = sessionTitle
                )
            }
        }

        @JavascriptInterface
        fun syncTerminalSession(
            sessionJson: String?,
            endpointOrigin: String?,
            deviceSid: String?,
            deviceMid: String?,
        ) {
            runOnUiThread {
                val target = instance ?: return@runOnUiThread
                if (!::web.isInitialized) return@runOnUiThread
                val currentOrigin = originOf(web.url) ?: return@runOnUiThread
                val targetOrigin = originOf(target.url) ?: return@runOnUiThread
                val syncedOrigin = originOf(endpointOrigin) ?: return@runOnUiThread
                if (currentOrigin != targetOrigin || syncedOrigin != targetOrigin) {
                    return@runOnUiThread
                }
                val store = CredentialStore(applicationContext)
                val raw = sessionJson?.trim().orEmpty()
                if (raw.isEmpty()) {
                    store.clear()
                    return@runOnUiThread
                }
                val session = runCatching { JSONObject(raw) }.getOrNull()
                val jwt = session?.opt("zcodeJwtToken")
                if (jwt !is String || jwt.trim().isEmpty()) {
                    store.clear()
                    return@runOnUiThread
                }
                val parsed = BrowserSessionParser.parse(
                    rawSessionJson = raw,
                    endpointOrigin = syncedOrigin,
                    deviceSid = deviceSid.orEmpty(),
                    deviceMid = deviceMid,
                ) ?: return@runOnUiThread
                if (!store.save(parsed) && BuildConfig.DEBUG) {
                    Log.w(TAG, "terminal credential save failed")
                }
            }
        }

        /** touchstart 探测：触点是否落在可上滚的内层滚动容器（见 DetectorJs / PullRefreshLayout）。 */
        @JavascriptInterface
        fun onPullGate(blocked: Boolean) {
            runOnUiThread { binding.pull.onInnerScrollProbe(blocked) }
        }
    }

    private fun showError(message: String) {
        binding.errorMsg.text = message
        binding.error.visibility = View.VISIBLE
        binding.progress.visibility = View.GONE
    }

    private fun hideError() {
        binding.error.visibility = View.GONE
    }

    private fun openExternally(url: String) {
        if (url.isBlank()) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.toast_not_supported, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPause() {
        resumed = false
        instance?.let {
            InstanceStore.upsert(this, it)
            LastPage.markPage(this, it.id)
        }
        super.onPause()
    }

    override fun onStop() {
        TerminalHandoff.processCoordinator(this).onAppBackground()
        super.onStop()
    }

    override fun onDestroy() {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        if (instance != null) {
            TerminalHandoff.processCoordinator(this).onWebPageClosed()
            WebTerminalHostRegistry.unregister(terminalHost)
        }
        if (!isChangingConfigurations) {
            NativeTerminalService.stop(applicationContext)
        }
        web.apply {
            loadUrl("about:blank")
            onPause()
            destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ZcodeRemoteWeb"
        private const val EXTRA_ID = "id"
        private const val REQ_FILE_CHOOSER = 1
        private const val SOCKET_CLOSE_POLL_INTERVAL_MS = 20L

        fun intent(context: Context, instanceId: String): Intent =
            Intent(context, WebActivity::class.java).putExtra(EXTRA_ID, instanceId)
    }
}
