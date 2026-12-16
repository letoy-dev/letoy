package com.letoy.agent.android.core.notify

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * 通知权限：只在首次问一次。
 * 放在首启向导里问（装完 runtime、进「连接 AI」那步），别等进了聊天页才弹——
 * 那个弹窗正好盖住输入区，第一次用的人会以为界面坏了。
 */
object NotifPermission {
    private const val FILE = "letoy"
    private const val KEY = "notif_asked"

    fun ensure(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return
        val prefs = activity.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY, false)) return
        prefs.edit().putBoolean(KEY, true).apply()
        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
    }
}
