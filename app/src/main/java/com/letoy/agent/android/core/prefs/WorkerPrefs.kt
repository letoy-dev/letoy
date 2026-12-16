package com.letoy.agent.android.core.prefs

import android.content.Context

/** 当前聊天 Worker（claude/codex）的持久化——ChatState 内存态之外的唯一事实源，
 *  Worker 详情页「设为当前 Worker」写这里，聊天页回前台时 syncFromPrefs 生效。 */
object WorkerPrefs {
    private const val FILE = "letoy"
    private const val KEY = "worker"
    private const val OLD_KEY = "engine" // 概念统一（0.26.63）前叫 engine，回落一次不丢用户选择

    fun get(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)
            ?: ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(OLD_KEY, "claude")
            ?: "claude"

    fun set(ctx: Context, worker: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, worker).apply()
    }
}
