package com.letoy.agent.android

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import com.letoy.agent.android.core.prefs.AppLocale
import com.letoy.agent.android.terminal.TerminalActivity

/** 所有页面的基类：套上设置里选的语言（[AppLocale]）。
 *  语言在设置页改了之后，[applyLanguageEverywhere] 把存活的页面（含后台栈里的、
 *  流式中的聊天页）全部立即重建换上新语言；onResume 的比对作兜底（漏网的页面）。
 *  聊天页流式中重建也安全：ChatState 已是进程级单例，在跑的轮与视图状态不丢。 */
abstract class LetoyActivity : ComponentActivity() {
    private var appliedLanguage: String? = null

    /** 页面是否强制常黑（如 TerminalActivity）：为 true 时深浅色切换不改为浅色状态栏图标。 */
    protected open fun isAlwaysDarkBars(): Boolean = false

    override fun attachBaseContext(newBase: Context) {
        appliedLanguage = AppLocale.get(newBase)
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        live += this
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 所有 Activity 均声明了 configChanges="...|uiMode|..." 不重建，
        // 系统动态切换深浅色时必须同步刷新状态栏/导航栏图标亮暗，防止图标反色隐身
        val dark = isAlwaysDarkBars() ||
            (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val ctrl = WindowCompat.getInsetsController(window, window.decorView)
        ctrl.isAppearanceLightStatusBars = !dark
        ctrl.isAppearanceLightNavigationBars = !dark
    }

    override fun onDestroy() {
        live.remove(this)
        super.onDestroy()
    }

    /** 换语言要不要立即重建本页：终端页否——重建断 PTY，bash 里跑着的东西全丢，
     *  下次打开终端再生效。 */
    protected open fun canRecreateNow(): Boolean = true

    override fun onResume() {
        super.onResume()
        if (appliedLanguage != null && appliedLanguage != AppLocale.get(this) && canRecreateNow()) recreate()
    }

    companion object {
        private val live = mutableListOf<LetoyActivity>()

        /** 切语言后全 App 立即重建：正在显示的、后台栈里的、流式中的聊天页一并换掉，
         *  不用等各页面回前台才变（原来流式中的聊天页要等答完再回前台才换语言）。 */
        fun applyLanguageEverywhere() {
            live.toList().forEach { if (it.canRecreateNow()) it.recreate() }
        }
    }
}
