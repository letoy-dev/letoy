package com.letoy.agent.android.runtime.adb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.letoy.agent.android.R
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.settings.SettingsActivity

/**
 * ADB 通知：只在状态变成「需要人动手」时发一条（同 id 覆盖不堆叠），
 * 恢复成功自动撤、不发「已恢复」（不打扰）。WAIT_WIFI/RECOVERING 过程态不发。
 */
object AdbNotify {
    private const val CHANNEL = "adb"
    // 避开 RemoteProvider.ADB_NOTIFY_ID(12)，避免清除恢复提示时误撤「电脑已接入」安全审计通知
    private const val ID = 13

    fun need(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, ctx.getString(R.string.adb_channel), NotificationManager.IMPORTANCE_LOW)
        )
        // 设置页压在聊天页上开（AppNav）：不叠第二个设置页，返回落到聊天
        val pi = AppNav.pendingOver(ctx, 0, Intent(ctx, SettingsActivity::class.java))
        nm.notify(
            ID,
            android.app.Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_letoy)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(android.app.Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build(),
        )
    }

    fun clear(ctx: Context) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ID)
    }
}
