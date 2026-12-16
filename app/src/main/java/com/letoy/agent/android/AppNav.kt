package com.letoy.agent.android

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.letoy.agent.android.floatchat.FloatChatActivity
import com.letoy.agent.android.settings.SettingsActivity

/**
 * letoy 主任务的统一入口：从 App 外面（通知、分享、边缘面板、悬浮框）进来都走这里，
 * 保证主任务里永远只有一个聊天页，返回不会回到「同一个会话」。
 *
 * 踩过的坑：外部入口原来用 `Intent(ctx, MainActivity::class.java)`，和桌面图标的
 * MAIN+LAUNCHER intent 不 filterEquals。系统复用已有任务时把它当成「用另一个 intent 启动
 * 任务根」，直接在任务顶上再叠一个 MainActivity；ChatState 是进程单例，两层显示同一个
 * 会话，按返回就回到同一个会话。反过来，任务由通知创建（根 intent 不是 LAUNCHER）后，
 * 再点桌面图标也会叠一层。设置页同理：通知直开 SettingsActivity 会叠在任何页面上，
 * 已经开着设置时就叠出第二个设置页。
 *
 * 规矩：
 * 1. 进聊天页一律用 [main]：和桌面图标同一个 intent，任务的根 intent 始终一致，
 *    桌面图标 / 通知 / 面板之间来回都复用同一个任务、同一个 MainActivity 实例；
 * 2. 要直达某一页（通知开设置、面板开终端、悬浮框开登录）用 [openOver] / [pendingOver]：
 *    先回到聊天页（清掉它上面的页面），再把目标页压在上面——返回永远是
 *    「目标页 → 聊天 → 回到原来的 App / 桌面」，不叠重复页；
 * 3. 主任务里的页面互相跳转照常 startActivity，不用这里。
 * Manifest 里 MainActivity 另设 singleTop 兜底：它在栈顶时任何来路都只走 onNewIntent。
 */
object AppNav {
    /**
     * 聊天页入口（等同桌面图标）。
     * @param toChat true：清掉聊天页之上的页面回到聊天（已在则 onNewIntent，可带会话 extras）；
     *   false：只把 letoy 带到前台、原样恢复（同点桌面图标，终端/设置开着就还是它们）。
     */
    fun main(ctx: Context, toChat: Boolean = true): Intent {
        val mode = if (toChat) Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            else Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        return Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or mode)
    }

    /** 目标页压在聊天页上面打开（目标也带 NEW_TASK：同 affinity，落进主任务而不是调用方的任务）。 */
    private fun over(ctx: Context, target: Intent): Array<Intent> =
        arrayOf(main(ctx, toChat = true), Intent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /** 从 App 外面（无障碍服务、悬浮框、分享页）打开主任务里的某一页。 */
    fun openOver(ctx: Context, target: Intent) = ctx.startActivities(over(ctx, target))

    /** 通知点开主任务里的某一页（返回落到聊天页）。 */
    fun pendingOver(ctx: Context, requestCode: Int, target: Intent): PendingIntent =
        PendingIntent.getActivities(ctx, requestCode, over(ctx, target),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** 页面内跳转的通用口：在主任务里就直接压栈；在悬浮框（独立任务）或非 Activity 里就走 [openOver]，
     *  不把设置/登录/终端开进悬浮框那个不进最近任务的任务里。 */
    fun open(ctx: Context, target: Intent) {
        if (ctx is Activity && ctx !is FloatChatActivity) ctx.startActivity(target) else openOver(ctx, target)
    }
}
