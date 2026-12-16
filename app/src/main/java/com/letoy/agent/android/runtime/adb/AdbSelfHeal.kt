package com.letoy.agent.android.runtime.adb

import android.content.Context

/**
 * adb 连上之后顺手做的自愈（全部幂等，每次成功连接都跑一遍）：
 * ① 给自己补授 WRITE_SECURE_SETTINGS（开关无线调试要用；正常路径 grant 过就一直在，
 *   这里防系统升级/清数据后丢）② 补三星 MARs 后台限制 + doze 白名单——
 *   adb 一通，后台被杀的老病一起治好（两个需求最大的协同点）。
 */
object AdbSelfHeal {
    fun run(ctx: Context) {
        val pkg = ctx.packageName
        fun sh(vararg cmd: String) {
            AdbCli.run(ctx, 15, "-s", AdbCli.LOOP, "shell", *cmd)
        }
        sh("pm", "grant", pkg, "android.permission.WRITE_SECURE_SETTINGS")
        sh("cmd", "appops", "set", pkg, "RUN_IN_BACKGROUND", "allow")
        sh("cmd", "appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow")
        sh("dumpsys", "deviceidle", "whitelist", "+$pkg")
    }
}
