package com.letoy.agent.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle

import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import com.letoy.agent.android.core.notify.ChatNotify
import com.letoy.agent.android.core.prefs.OnboardPrefs
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.runtime.RuntimeState
import com.letoy.agent.android.chat.ChatPage
import com.letoy.agent.android.chat.*
import com.letoy.agent.android.ui.theme.LetoyTheme
import com.letoy.agent.android.setup.SetupActivity

class MainActivity : LetoyActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!ProotRuntime.isReady(this) || RuntimeState.status == "error") {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        // 运行时就绪但还没连过 AI（pref 空）→ 快进到向导 CONNECT 步。
        // 有 pref（含 skipped/auto）不再打扰；后面靠聊天空态/发送拦截再引导
        if (OnboardPrefs.get(this) == null) {
            startActivity(Intent(this, SetupActivity::class.java)
                .putExtra(SetupActivity.EXTRA_STEP, SetupActivity.STEP_CONNECT))
            finish()
            return
        }
        // 放在向导重定向之后请求，避免首启立即 finish() 把 Android 13+ 通知权限框销毁且误记 notif_asked=true
        com.letoy.agent.android.core.notify.NotifPermission.ensure(this)
        // runtime OTA 会整包换 rootfs，worker 的 bin 软链跟着没了：开机按 roothome 里的 pack 重建
        if (ProotRuntime.isReady(this)) Thread {
            runCatching { com.letoy.agent.android.runtime.install.WorkerPacks.relink(this) }
        }.start()
        if (!RuntimeService.isRunning() && ProotRuntime.isReady(this)) RuntimeService.start(this)
        enableEdgeToEdge()
        setContent {
            LetoyTheme {
                ChatPage(onOpen = { cls ->
                    if (!RuntimeService.isRunning()) RuntimeService.start(this)
                    // SINGLE_TOP：连点两下不叠出两个同样的页
                    startActivity(Intent(this, cls).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
                })
            }
        }
        openFromNotification(intent)
    }

    /** 聊天页是 singleTop，且外部入口一律走 AppNav.main（CLEAR_TOP|SINGLE_TOP）：主任务里只有这一个实例，
     *  点「回复完成」通知、悬浮框「在 App 里看」、分享回来都走这里，不再叠第二个聊天页 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFromNotification(intent)
    }

    /** 通知带了会话 id：直达那个会话（不同 Worker 先切过去）。处理完摘掉 extra，
     *  换语言 recreate 时不再重复跳。 */
    private fun openFromNotification(intent: Intent?) {
        intent ?: return
        val prefill = intent.getStringExtra(EXTRA_PREFILL)?.takeIf { it.isNotBlank() }
        if (prefill != null) {
            intent.removeExtra(EXTRA_PREFILL)
            ChatState.get(this).applyPrefill(prefill)
        }
        val sid = intent.getStringExtra(ChatNotify.EXTRA_SESSION)?.takeIf { it.isNotBlank() } ?: return
        val who = intent.getStringExtra(ChatNotify.EXTRA_WORKER)
        intent.removeExtra(ChatNotify.EXTRA_SESSION)
        ChatState.get(this).openSession(who, sid)
    }

    companion object {
        private const val REQ_NOTIF = 1001
        const val EXTRA_PREFILL = "prefill"
    }
}
