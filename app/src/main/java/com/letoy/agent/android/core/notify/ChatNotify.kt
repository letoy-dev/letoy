package com.letoy.agent.android.core.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.R

/**
 * 后台跑完一轮的提醒。App 不可见（切走/锁屏）时由 ChatState
 * 在轮终态调用；前台不吵人。渠道独立于 runtime（那条是 LOW 常驻），这条例外有声音震动。
 *
 * 按会话分条（tag = 会话 id）：点通知直达那个会话；用户在 App 里看过这个会话
 * （切进去、或回到前台时正停在它上面）就由 ChatState 撤掉对应那条——通知栏里不留
 * 已读消息。
 */
object ChatNotify {
    private const val CHANNEL = "chat"
    private const val ID = 3
    const val EXTRA_SESSION = "letoy.chat.session"
    const val EXTRA_WORKER = "letoy.chat.worker"

    fun roundDone(ctx: Context, ok: Boolean, preview: String, session: String?, worker: String?) {
        val c = ctx.applicationContext
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, c.getString(R.string.chat_notify_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        // 和桌面图标同一个 intent（AppNav.main）：复用主任务里那唯一的聊天页，返回不再回到同一个会话
        val open = AppNav.main(c, toChat = true)
        if (session != null) open.putExtra(EXTRA_SESSION, session).putExtra(EXTRA_WORKER, worker)
        // requestCode 按会话区分：同 requestCode 的 PendingIntent 会被 UPDATE_CURRENT 改写 extras，
        // 两条通知就都跳到最后那个会话
        val pi = PendingIntent.getActivity(c, session?.hashCode() ?: 0, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(session, ID, Notification.Builder(c, CHANNEL)
            .setContentTitle(c.getString(if (ok) R.string.chat_notify_done else R.string.chat_notify_err))
            .setContentText(preview.replace('\n', ' ').take(60))
            .setSmallIcon(R.drawable.ic_stat_letoy)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build())
    }

    /** 这个会话已在 App 里看过：撤掉它的「回复完成」通知（没有就什么都不做）。
     *  顺手撤老版本不带 tag 的那条（升级前留下的）。 */
    fun cancel(ctx: Context, session: String) {
        val nm = ctx.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(session, ID)
        nm.cancel(ID)
    }
}
