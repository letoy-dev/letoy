package com.letoy.agent.android.core.prefs

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** App 内语言（设置 → 通用 → 语言）：跟随系统 / 中文 / English。
 *  不依赖 appcompat：各 Activity 在 attachBaseContext 里用 [wrap] 换资源配置，
 *  切换后 [LetoyActivity] 回前台时比对 [applied] 自行重建。 */
object AppLocale {
    private const val FILE = "letoy"
    private const val KEY = "language"
    /** 仅支持中文与英文；"" = 跟随系统 */
    val supported = listOf("", "zh", "en")

    fun get(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, "")
            ?.takeIf { it in supported } ?: ""

    fun set(ctx: Context, tag: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY, tag.takeIf { it in supported } ?: "").apply()
    }

    /** 按偏好换 Locale 的 Context；跟随系统时原样返回（系统怎么配就怎么显示）。 */
    fun wrap(base: Context): Context {
        val tag = get(base)
        if (tag.isEmpty()) {
            // 从强制语言切回「跟随系统」：把进程默认 Locale 还原成系统的，
            // 否则日期时间等按 Locale.getDefault() 格式化的地方还停在上次的语言
            Locale.setDefault(android.content.res.Resources.getSystem().configuration.locales[0])
            return base
        }
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(locale)
        return base.createConfigurationContext(cfg)
    }
}
