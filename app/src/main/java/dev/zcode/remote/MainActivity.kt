package dev.zcode.remote

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.PopupMenu
import android.widget.Toast
import dev.zcode.remote.databinding.ActivityMainBinding
import dev.zcode.remote.databinding.ItemInstanceBinding
import java.lang.ref.WeakReference

class MainActivity : Activity() {

    private lateinit var binding: ActivityMainBinding
    private val instances = mutableListOf<Instance>()
    private lateinit var adapter: InstanceAdapter
    private var downloading = false
    /** 手动检查更新进行中 */
    private var checkingUpdate = false
    /** 本实例是同任务内的重复唤起（启动器再次点图标），无界面，只把意图转交已有实例 */
    private var redundant = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val twin = LiveActivities.twinOf(this)
        if (twin != null) {
            // 启动器再次点图标：系统在同一任务里新建了第二个列表页实例。
            // 本实例多余，退出即可——下方正在显示的网页实例没有被销毁，页面原样保留。
            redundant = true
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (intent.action != null && intent.action != Intent.ACTION_MAIN) {
                twin.handleIncoming(intent)
            }
            finish()
            return
        }
        LiveActivities.register(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = InstanceAdapter()
        binding.list.adapter = adapter

        binding.btnAdd.setHapticClickListener { startActivity(Intent(this, ScanActivity::class.java)) }
        binding.btnAddEmpty.setHapticClickListener { startActivity(Intent(this, ScanActivity::class.java)) }
        binding.btnQuota.setHapticClickListener { startActivity(QuotaActivity.intent(this)) }
        binding.btnCheckUpdate.setHapticClickListener { checkUpdates() }
        binding.updateBtn.setHapticClickListener { startUpdate() }

        reload()
        if (savedInstanceState == null) {
            // 全新任务/冷启动：先消化外部入口（深链接/分享），没有则恢复上次打开的实例。
            // savedInstanceState != null 说明系统在重建返回栈（页面会自行恢复），
            // 此时也不重复消化深链接（否则进程被杀重建后会再弹一次编辑页）。
            val fromOutside = handleIncoming(intent)
            if (!fromOutside) restoreLastPage()
        }
        ensureNotificationPermission()
    }

    /** 任务结束提醒要发通知（桌面图标红点的来源），API 33+ 需运行时授权，问一次即可。 */
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("notif_asked", false)) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED
        ) return
        prefs.edit().putBoolean("notif_asked", true).apply()
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 启动器再次唤起（HOME 后点图标）：部分 ROM 会以启动 Intent 直达 singleTask
        // 根并清掉上方页面——按退出前所在页面恢复，落回列表则是用户主动停在列表。
        // 无 action 的 Intent 只会来自 am start，语义等同于启动器唤起。
        if (intent.action == null || intent.action == Intent.ACTION_MAIN) {
            reload()
            val lastPageId = LastPage.pageInstance(this)
            if (lastPageId != null) {
                instances.firstOrNull { it.id == lastPageId }?.let { openInstance(it) }
            }
            return
        }
        handleIncoming(intent)
    }

    override fun onResume() {
        super.onResume()
        if (redundant) return
        reload()
        refreshUpdateBar()
        // 实例/topic 可能在别处被改（编辑页、删除、通知点击），回来时对齐监听
        TaskListenService.ensure(this)
    }

    override fun onPause() {
        if (!redundant) {
            // 退后台/跳转页面时记录停留位置：onNewIntent 热恢复的依据
            LastPage.markList(this)
        }
        super.onPause()
    }

    override fun onDestroy() {
        LiveActivities.unregister(this)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == RC_INSTALL_SOURCE && packageManager.canRequestPackageInstalls()) startUpdate()
    }

    /** 手动检查更新：有更新显示更新栏，已最新或失败给出提示 */
    private fun checkUpdates() {
        if (checkingUpdate) return
        checkingUpdate = true
        binding.btnCheckUpdate.isEnabled = false
        binding.btnCheckUpdate.alpha = 0.4f
        AppUpdater.check(this) { result ->
            if (isFinishing || isDestroyed) return@check
            checkingUpdate = false
            binding.btnCheckUpdate.isEnabled = true
            binding.btnCheckUpdate.alpha = 1f
            refreshUpdateBar()
            when (result) {
                is AppUpdater.UpdateCheck.Found -> Unit
                AppUpdater.UpdateCheck.UpToDate ->
                    Toast.makeText(this, R.string.update_latest, Toast.LENGTH_SHORT).show()
                AppUpdater.UpdateCheck.Failed ->
                    Toast.makeText(this, R.string.update_check_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshUpdateBar() {
        val release = AppUpdater.latest
        binding.updateBar.visibility = if (release == null) View.GONE else View.VISIBLE
        if (release == null) return
        binding.updateText.text = getString(R.string.update_available, release.version)
        binding.updateBtn.isEnabled = !downloading
        // 下载中把按钮文字右移，给左侧环形进度让位
        val density = resources.displayMetrics.density
        val padStart = ((if (downloading) 40 else 20) * density).toInt()
        binding.updateBtn.setPaddingRelative(
            padStart, binding.updateBtn.paddingTop, (20 * density).toInt(), binding.updateBtn.paddingBottom
        )
        if (downloading) {
            binding.updateRing.visibility = View.VISIBLE
            binding.updateBtn.text = getString(R.string.update_downloading, binding.updateRing.progress)
        } else {
            binding.updateRing.visibility = View.GONE
            binding.updateRing.progress = 0
            binding.updateBtn.setText(R.string.update_action)
        }
    }

    /** 有新版本时下载并安装；首次需先到系统设置允许本应用安装未知来源应用 */
    private fun startUpdate() {
        val release = AppUpdater.latest ?: return
        if (downloading) return
        if (!packageManager.canRequestPackageInstalls()) {
            startActivityForResult(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
                RC_INSTALL_SOURCE
            )
            return
        }
        downloading = true
        refreshUpdateBar()
        AppUpdater.install(
            this, release,
            onProgress = { percent ->
                binding.updateRing.progress = percent
                binding.updateBtn.text = getString(R.string.update_downloading, percent)
            },
            onDone = {
                downloading = false
                refreshUpdateBar()
            }
        )
    }

    private fun reload() {
        instances.clear()
        instances.addAll(InstanceStore.load(this).sortedByDescending { it.lastOpenedAt })
        adapter.notifyDataSetChanged()
        binding.empty.visibility = if (instances.isEmpty()) View.VISIBLE else View.GONE
    }

    /** 接收 deep link（扫码 URL）与系统分享（含链接的文本）。返回是否消化了外部入口。 */
    private fun handleIncoming(intent: Intent?): Boolean {
        intent ?: return false
        val candidate = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return false
        val raw = candidate ?: return false
        val url = Urls.sanitize(raw) ?: SharedText.extractUrl(raw)?.let { Urls.sanitize(it) }
        // 处理完立即清空 intent，避免旋转/重建后重复弹出
        setIntent(Intent(this, MainActivity::class.java))
        if (url == null) {
            Toast.makeText(this, getString(R.string.invalid_url), Toast.LENGTH_LONG).show()
            return true
        }
        openEdit(url, Urls.suggestName(url))
        return true
    }

    private fun openEdit(url: String?, name: String?) {
        startActivity(InstanceEditActivity.createIntent(this, instanceId = null, url = url, name = name))
    }

    /**
     * 冷启动直达：打开最近一次使用的实例，省去再选一次主机。
     * App 在后台被系统回收后再点图标实际是冷启动，页面栈已丢——在这里按
     * lastOpenedAt（每次打开都会更新并持久化）恢复；进程未死的前台切换
     * 由系统保留原页面，不会走到这里。全部实例都从未打开过时，
     * 仅一台则沿用旧的单实例直达行为。
     */
    private fun restoreLastPage() {
        if (autoOpened) return
        val target = instances.filter { it.lastOpenedAt > 0L }.maxByOrNull { it.lastOpenedAt }
            ?: instances.singleOrNull()
            ?: return
        autoOpened = true
        openInstance(target)
    }

    private fun openInstance(instance: Instance) {
        instance.lastOpenedAt = System.currentTimeMillis()
        InstanceStore.upsert(this, instance)
        // 打开即消化该实例的红点与提醒
        InstanceStore.clearDone(this, instance.id)
        Notifier.cancel(this, instance.id)
        startActivity(WebActivity.intent(this, instance.id))
    }

    private fun copyUrl(instance: Instance) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("url", instance.url))
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDelete(instance: Instance) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_confirm_title)
            .setMessage(getString(R.string.delete_confirm_msg, instance.name))
            .setPositiveButton(R.string.menu_delete) { _, _ ->
                binding.root.performClickHaptic()
                InstanceStore.remove(this, instance.id)
                // 删掉最后一个 topic 时要停掉监听服务，否则要等下次 onResume 才收
                TaskListenService.ensure(this)
                reload()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> binding.root.performClickHaptic() }
            .show()
    }

    private fun showItemMenu(anchor: View, instance: Instance) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_instance_item, popup.menu)
        popup.setHapticMenuItemClickListener(anchor) { menuItem ->
            when (menuItem.itemId) {
                R.id.action_edit -> openEditFor(instance)
                R.id.action_copy -> copyUrl(instance)
                R.id.action_delete -> confirmDelete(instance)
            }
            true
        }
        popup.show()
    }

    private fun openEditFor(instance: Instance) {
        startActivity(
            InstanceEditActivity.createIntent(this, instanceId = instance.id, url = null, name = null)
        )
    }

    private inner class InstanceAdapter : BaseAdapter() {        override fun getCount(): Int = instances.size
        override fun getItem(position: Int): Instance = instances[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = convertView as? ItemInstanceBinding
                ?: ItemInstanceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val instance = getItem(position)
            val uri = runCatching { Uri.parse(instance.url) }.getOrNull()
            item.name.text = instance.name
            item.subtitle.text = buildString {
                append(uri?.host ?: instance.url)
                append(" · ")
                append(relativeTime(this@MainActivity, instance.lastOpenedAt))
            }
            item.dot.visibility = if (instance.unreadDone) View.VISIBLE else View.GONE
            item.root.setHapticClickListener { openInstance(instance) }
            item.more.setHapticClickListener { showItemMenu(it, instance) }
            return item.root
        }
    }

    companion object {
        /** 进程级标记：一次存活期内只自动打开一次，避免从页面返回列表后被反复拉回。 */
        private var autoOpened = false

        private const val RC_INSTALL_SOURCE = 2
    }
}

private object SharedText {
    fun extractUrl(text: String): String? =
        Regex("https://\\S+").find(text)?.value
}

/**
 * 存活的列表页实例登记：启动器再次点图标时，系统会在同一任务里新建第二个列表页实例，
 * 靠它认出这个多余实例并把意图转交已有实例，保住下方正在显示的网页实例不被销毁。
 */
private object LiveActivities {
    private val live = mutableListOf<WeakReference<MainActivity>>()

    fun register(activity: MainActivity) {
        live.removeAll { it.get() == null }
        live.add(WeakReference(activity))
    }

    fun unregister(activity: MainActivity) {
        live.removeAll { it.get() == null || it.get() === activity }
    }

    /** 同一任务内的另一个列表页实例。 */
    fun twinOf(activity: MainActivity): MainActivity? {
        live.removeAll { it.get() == null }
        return live.firstNotNullOfOrNull { ref ->
            ref.get()?.takeIf { other -> other !== activity && other.taskId == activity.taskId }
        }
    }
}
