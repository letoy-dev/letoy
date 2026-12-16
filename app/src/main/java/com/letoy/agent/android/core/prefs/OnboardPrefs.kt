package com.letoy.agent.android.core.prefs

import android.content.Context

/** 首启「连接 AI」引导只出现一次——本 pref 有值即不再出现。
 *  取值：login（账号登录）/ provider（API Key）/ skipped（稍后再说）/ auto（探测到已有连接方式）。 */
object OnboardPrefs {
    private const val FILE = "letoy"
    private const val KEY = "onboard.connect"

    fun get(ctx: Context): String? =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)

    fun set(ctx: Context, v: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, v).apply()
    }
}
