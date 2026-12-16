package com.letoy.agent.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.inputmethod.InputMethodManager
import com.letoy.agent.android.phone.PhoneA11yService
import com.letoy.agent.android.phone.PhoneControl
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * 进程级前后台判定：ActivityLifecycleCallbacks 数 started 的 Activity，
 * >0 即 App 可见。ChatState 轮终态时不可见才发「回复完成」通知，前台不吵人。
 * 操作手机（docs/phone-ctrl.md）也在这里接线：退到后台要知道哪些界面还开着。
 */
class LetoyApp : Application() {
    private var foreground = WeakReference<Activity>(null)
    private val shown = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Activity, Boolean>())

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { visible = ++started > 0; shown += activity }
            override fun onActivityStopped(activity: Activity) { visible = --started > 0; shown -= activity }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) { foreground = WeakReference(activity) }
            override fun onActivityPaused(activity: Activity) { if (foreground.get() === activity) foreground.clear() }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) { shown -= activity }
        })
        PhoneControl.initialize(this, object : PhoneControl.Bridge {
            override suspend fun captureScreen(): android.graphics.Bitmap = suspendCancellableCoroutine { c ->
                val service = PhoneA11yService.host.value
                if (service == null || android.os.Build.VERSION.SDK_INT < 30) {
                    c.resumeWith(Result.failure(IllegalStateException("无障碍服务未连接")))
                    return@suspendCancellableCoroutine
                }
                service.capture { bitmap, error ->
                    if (c.isActive) {
                        if (bitmap != null) c.resumeWith(Result.success(bitmap))
                        else c.resumeWith(Result.failure(IllegalStateException(error ?: "截图失败")))
                    } else bitmap?.recycle()
                }
            }

            /** 收键盘、把 letoy 的每个可见界面挪到后台，直到前台不再是 letoy */
            override suspend fun retreat() {
                val handled = mutableSetOf<Activity>()
                fun leave(activity: Activity) {
                    if (!handled.add(activity) || activity.isFinishing) return
                    getSystemService(InputMethodManager::class.java)
                        .hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
                    activity.moveTaskToBack(true)
                }
                shown.filter { it !== foreground.get() }.forEach(::leave)
                foreground.get()?.let(::leave)
                repeat(30) {
                    val front = foreground.get() ?: return
                    leave(front)
                    delay(100)
                }
                if (foreground.get() != null) throw IllegalStateException("letoy 未能退到后台")
            }

            override suspend fun stopRun(session: String) = withContext(Dispatchers.IO) {
                UdsClient.post(WorkerDaemon.socketFile(this@LetoyApp), "/stop", JSONObject().put("session", session).toString())
                Unit
            }
        })
    }

    companion object {
        private var started = 0
        @Volatile var visible = true
            private set
    }
}
