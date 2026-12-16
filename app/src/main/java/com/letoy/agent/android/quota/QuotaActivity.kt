package com.letoy.agent.android.quota

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.letoy.agent.android.chat.ChatState
import com.letoy.agent.android.ui.theme.LetoyTheme
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.worker.WorkerInfo

/** 设置 → Provider 余量（也是余量通知、顶栏浮窗「预警线」的落点）。extra key = 展开哪一家 */
class QuotaActivity : LetoyActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val focus = intent.getStringExtra("key")
        enableEdgeToEdge()
        val chat = ChatState.get(this)
        setContent {
            LetoyTheme {
                QuotaPage(chat.workers.ifEmpty { WorkerInfo.fallback }, focus, onBack = ::finish)
            }
        }
        // 从通知点进来：撤掉这条，免得通知栏留着已读的提醒
        focus?.let { (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(it, 4) }
    }

    override fun onResume() {
        super.onResume()
        QuotaHub.refresh(this)
    }
}
