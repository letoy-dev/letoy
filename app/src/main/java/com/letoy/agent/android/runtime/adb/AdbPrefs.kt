package com.letoy.agent.android.runtime.adb

import android.content.Context

/**
 * 本机 ADB 的持久化开关。两项拆开是拍板项 6：终端用 adb 是用户便利，
 * 允许 agent 使用 adb 会扩大其权限范围，因此默认关闭。
 */
object AdbPrefs {
    private const val FILE = "letoy"

    /** 本机 ADB 自连总开关（终端/ssh 里 adb 可用 + keeper 常驻） */
    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("adbEnabled", false)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("adbEnabled", on).apply()
    }

    /** 允许 agent（workerd 子进程）使用 adb——独立于终端开关，默认关 */
    fun agentEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("adbAgent", false)

    fun setAgentEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("adbAgent", on).apply()
    }

    /** 运行时开机自启（BootReceiver 用；rootfs 就绪才有意义，首启向导后才有开关面） */
    fun bootEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("bootEnabled", true)

    fun setBootEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("bootEnabled", on).apply()
    }
}
