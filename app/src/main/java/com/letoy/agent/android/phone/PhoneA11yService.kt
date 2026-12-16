package com.letoy.agent.android.phone

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import com.letoy.agent.android.edge.EdgePanel
import com.letoy.agent.android.edge.EdgePanelController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * letoy 的无障碍宿主，两件事共用这一个服务，用户只授权一次：
 * - 操作手机（docs/phone-ctrl.md）：只有手机任务持有控制权时，[PhoneControl] 才经它读界面树、注入手势、截图。
 * - 边缘面板（docs/edge-float.md）：屏幕边缘的把手和滑出面板；开关打开且没锁屏才显示，锁屏时收起
 *   （无障碍悬浮层能盖在锁屏上）。手机任务进行中把手藏起来、不接触摸。
 */
class PhoneA11yService : AccessibilityService() {
    private var edge: EdgePanelController? = null
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = syncEdgePanel()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        host.value = this
        runCatching {
            registerReceiver(screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            })
        }
        syncEdgePanel()
        // 手机任务持有控制权期间（ACTIVE/PAUSED 等，登记了但还没 begin 的不算）把手让开
        scope.launch {
            PhoneControl.status.collect { s -> edge?.setSuppressed(phoneTaskActive(s)) }
        }
    }

    private fun phoneTaskActive(s: PhoneControl.Status) = s.taskId != null && s.phase != "REGISTERED" && s.phase != "IDLE"

    /** 按「开关打开 && 没锁屏」显示或收起边缘面板（开关、亮灭屏、解锁时调）。 */
    internal fun syncEdgePanel() {
        val show = EdgePanel.isEnabled(this) && !keyguard.isKeyguardLocked
        if (show && edge == null) {
            // attach 半路失败（把手已加、面板没加上）也要摘干净，否则下次 sync 会再叠一个把手
            val c = runCatching { EdgePanelController(this) }.getOrNull()
            edge = if (c != null && runCatching { c.attach() }.isSuccess) c else { c?.detach(); null }
            edge?.setSuppressed(phoneTaskActive(PhoneControl.status.value))
        } else if (!show && edge != null) {
            edge?.detach()
            edge = null
        }
        EdgePanel.runningState.value = edge != null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        edge?.onConfigurationChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        scope.cancel()
        runCatching { unregisterReceiver(screenReceiver) }
        edge?.detach()
        edge = null
        EdgePanel.runningState.value = false
        if (host.value === this) host.value = null
        super.onDestroy()
    }

    /** 截主屏：系统限制两次至少隔 1/3 秒（[PhoneControl] 自己排队控速）。边缘把手先藏起来，不截进去。 */
    @RequiresApi(Build.VERSION_CODES.R)
    internal fun capture(callback: (Bitmap?, String?) -> Unit) {
        edge?.setHandleHidden(true)
        // 等一帧：状态条/把手刚被藏起来，要让合成器先把它拿掉再截；任何异常都必须恢复把手并回调
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                if (host.value !== this) {
                    edge?.setHandleHidden(false)
                    callback(null, "无障碍服务已断开")
                    return@postDelayed
                }
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        edge?.setHandleHidden(false)
                        val bmp = runCatching {
                            Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                        }.getOrNull()
                        runCatching { result.hardwareBuffer.close() }
                        callback(bmp, if (bmp == null) "截图解码失败" else null)
                    }
                    override fun onFailure(errorCode: Int) {
                        edge?.setHandleHidden(false)
                        callback(null, if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) "截得太快了，稍等再试" else "截屏失败（$errorCode）")
                    }
                })
            } catch (e: Exception) {
                edge?.setHandleHidden(false)
                callback(null, e.message ?: "截屏异常")
            }
        }, 60)
    }

    companion object {
        /** 已连上的服务实例；系统拿掉服务（用户关开关、App 被强杀）时变 null。 */
        val host = MutableStateFlow<PhoneA11yService?>(null)
        val connected = host.asStateFlow()

        /** 系统设置里有没有启用本服务（已启用但进程刚起、还没连上时 [host] 仍是 null）。 */
        fun enabledInSettings(ctx: Context): Boolean {
            val me = ComponentName(ctx, PhoneA11yService::class.java)
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
