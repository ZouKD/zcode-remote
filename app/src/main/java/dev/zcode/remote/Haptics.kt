package dev.zcode.remote

import android.view.HapticFeedbackConstants
import android.view.MenuItem
import android.view.View
import android.widget.PopupMenu

/** 给一下点击触感 */
fun View.performClickHaptic() {
    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
}

/** 设置点击监听，点击时带触感反馈 */
fun View.setHapticClickListener(action: (View) -> Unit) {
    setOnClickListener {
        it.performClickHaptic()
        action(it)
    }
}

/** 设置弹出菜单的菜单项监听，点中时带触感反馈 */
fun PopupMenu.setHapticMenuItemClickListener(anchor: View, action: (MenuItem) -> Boolean) {
    setOnMenuItemClickListener { menuItem ->
        anchor.performClickHaptic()
        action(menuItem)
    }
}
