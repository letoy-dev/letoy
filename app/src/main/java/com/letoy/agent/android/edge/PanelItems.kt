package com.letoy.agent.android.edge

import android.content.Context
import android.content.Intent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.letoy.agent.android.R
import com.letoy.agent.android.terminal.TerminalActivity

/** 面板里的一个入口。[slideOut]：打开的是 letoy 自己的悬浮框，带上面板一侧、从面板里滑出。 */
internal data class PanelItem(val label: String, val icon: PanelIcon, val intent: Intent, val slideOut: Boolean = false)

/** 面板底部的胶囊按钮：点了发 [intent]，带上面板所在一侧（[EdgePanel.EXTRA_SIDE]）。 */
internal data class PanelAction(val label: String, val intent: Intent)

internal sealed interface PanelIcon {
    data class Image(val bitmap: ImageBitmap) : PanelIcon
    data class Letter(val letter: String, val color: Long) : PanelIcon
}

/**
 * 第一版的固定入口：letoy 主界面、内置终端。
 */
internal fun defaultPanelItems(context: Context): List<PanelItem> {
    val pm = context.packageManager
    val iconPx = (ItemIconSize.value * context.resources.displayMetrics.density).toInt()
    val app = pm.getLaunchIntentForPackage(context.packageName)?.let { launch ->
        val info = runCatching { pm.getApplicationInfo(context.packageName, 0) }.getOrNull() ?: return@let null
        val icon = runCatching { pm.getApplicationIcon(info).toBitmap(iconPx, iconPx).asImageBitmap() }.getOrNull()
        PanelItem(info.loadLabel(pm).toString(), icon?.let(PanelIcon::Image) ?: PanelIcon.Letter("L", 0xFF202124), launch)
    }
    val terminal = PanelItem(context.getString(R.string.edge_item_terminal), PanelIcon.Letter(">_", 0xFF2F6B55),
        Intent(context, TerminalActivity::class.java))
    return listOfNotNull(app, terminal)
}

/** 「letoy ●」：打开悬浮对话框（FloatChatActivity 认 [EdgePanel.ACTION_FLOAT_CHAT]）。 */
internal fun chatPanelAction(context: Context) =
    PanelAction(context.getString(R.string.edge_btn_chat), Intent(EdgePanel.ACTION_FLOAT_CHAT).setPackage(context.packageName))

/** 「操作手机」：同一个悬浮框，进来就是操作手机模式，说完要做什么就开始操作屏幕。 */
internal fun phonePanelAction(context: Context) =
    PanelAction(context.getString(R.string.phone_mode_menu), Intent(EdgePanel.ACTION_FLOAT_CHAT).setPackage(context.packageName)
        .putExtra(EdgePanel.EXTRA_PHONE_MODE, true))
