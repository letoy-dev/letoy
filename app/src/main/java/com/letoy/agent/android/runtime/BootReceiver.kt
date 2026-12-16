package com.letoy.agent.android.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.letoy.agent.android.runtime.adb.AdbPrefs

/**
 * 开机自启：BOOT_COMPLETED / MY_PACKAGE_REPLACED 后按「开机自启」开关
 * 拉起 RuntimeService（rootfs 就绪才有意义——没装完 runtime 的首启交给向导）。
 * RuntimeService 起来后 workerd/sshd/adb 恢复链各自按自己的开关走。
 * 不收 LOCKED_BOOT_COMPLETED：rootfs 在凭据加密区，解锁前读不到。
 * 三星 MARs 深度睡眠名单会吃掉 BOOT_COMPLETED——adb 自愈每次连上会补 appops+doze。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        if (!AdbPrefs.bootEnabled(app)) return
        if (!ProotRuntime.isReady(app)) return
        runCatching { RuntimeService.start(app) }
    }
}
