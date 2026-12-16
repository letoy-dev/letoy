package com.letoy.agent.android.edge

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import androidx.core.content.edit
import com.letoy.agent.android.R
import com.letoy.agent.android.phone.PhoneA11yService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 边缘面板的对外入口（docs/edge-float.md）。
 * 面板挂在「手机控制」同一个无障碍服务（[PhoneA11yService]）上：用户只授权一次，
 * 无障碍悬浮层不触发「在其他应用上层显示」通知、也不需要那项权限。
 * 显示条件 = 无障碍服务已连上 && 这里的开关打开 && 没锁屏；手机任务进行中把手藏起来（免得挡住注入的点按）。
 */
object EdgePanel {
    /** 面板底部「letoy ●」与「操作手机」发出的 action：FloatChatActivity 认它，面板代码不依赖聊天代码 */
    const val ACTION_FLOAT_CHAT = "com.letoy.agent.android.action.FLOAT_CHAT"
    /** 面板所在一侧（"LEFT" / "RIGHT"）：悬浮框从这一侧滑出 */
    const val EXTRA_SIDE = "com.letoy.agent.android.extra.PANEL_SIDE"
    /** 面板「操作手机」：同一个悬浮框，开新对话并进入操作手机模式 */
    const val EXTRA_PHONE_MODE = "com.letoy.agent.android.extra.PHONE_MODE"

    private const val PREFS = "edge_panel"
    private const val KEY_ENABLED = "enabled"

    internal val runningState = MutableStateFlow(false)
    /** 面板（把手）此刻是否挂在屏幕上 */
    val running: StateFlow<Boolean> = runningState.asStateFlow()

    private val enabledState = MutableStateFlow<Boolean?>(null)
    /** 开关状态（设置页读）；第一次读时从偏好取 */
    fun enabledFlow(context: Context): StateFlow<Boolean?> {
        if (enabledState.value == null) enabledState.value = isEnabled(context)
        return enabledState.asStateFlow()
    }

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    /** 开关：无障碍服务没连上的话由调用方引导去系统设置（连上后服务按开关自动显示）。 */
    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit { putBoolean(KEY_ENABLED, on) }
        enabledState.value = on
        PhoneA11yService.host.value?.syncEdgePanel()
    }

    /**
     * 截一张当前屏幕（截图前先藏起把手，不会截进去）。主线程回调：成功给 bitmap，失败给原因。
     * 靠无障碍服务的截屏能力（Android 11+），不需要录屏授权；只在用户点「看屏幕提问」时截。
     */
    fun captureScreen(context: Context, callback: (Bitmap?, String?) -> Unit) {
        val s = PhoneA11yService.host.value
        when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> callback(null, context.getString(R.string.float_capture_need_r))
            s == null -> callback(null, context.getString(R.string.float_capture_no_a11y))
            else -> s.capture(callback)
        }
    }

    internal fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
