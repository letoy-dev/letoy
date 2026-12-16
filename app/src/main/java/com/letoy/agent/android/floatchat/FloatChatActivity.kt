package com.letoy.agent.android.floatchat

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.letoy.agent.android.edge.EdgePanel
import com.letoy.agent.android.core.notify.ChatNotify
import com.letoy.agent.android.core.prefs.OnboardPrefs
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.chat.*
import com.letoy.agent.android.ui.theme.LetoyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R

/**
 * 悬浮对话框（docs/edge-float.md）：边缘面板「letoy ●」/「操作手机」、
 * 系统分享菜单「问 letoy」打开。透明 Activity、独立任务、不进最近任务，关掉回到原来的 App。
 * 用 Activity 不用无障碍悬浮窗：悬浮窗层级在输入法之上会盖住键盘；Activity 有标准的键盘避让、返回手势、
 * 相册/拍照，无障碍面板永远在它上面，卡片天然是从面板后面出来的。
 * 聊天状态用 [ChatState.floating]：自己的当前会话，和主聊天页互不抢；关掉不打断正在生成的回复。
 */
class FloatChatActivity : LetoyActivity() {
    private val state by lazy { ChatState.floating(this) }
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private var enterState by mutableStateOf(FloatEnter.BOTTOM)
    private var chatResetSeq by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 运行时没装好 / 运行时错误 / 还没走完首启引导：悬浮框没法聊，交给主界面的向导
        if (!ProotRuntime.isReady(this) || com.letoy.agent.android.runtime.RuntimeState.status == "error" || OnboardPrefs.get(this) == null) {
            startActivity(AppNav.main(this, toChat = false))
            finish()
            return
        }
        if (!RuntimeService.isRunning()) RuntimeService.start(this)
        enableEdgeToEdge()
        noTransition(open = true)
        // 进程里第一次自动选会话时回到上次悬浮框里看的那个（之后进程一直在，状态本来就在 ChatState 里）
        if (state.initialPick == null) state.initialPick = prefs.getString(KEY_SESSION, null)
        updateEnter(intent)
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            LetoyTheme {
                // 透明悬浮 Activity 根节点未包整屏 Surface，必须显式提供 LocalContentColor，
                // 否则深色模式下未显式写 color/tint 的文字与图标会退化为纯黑看不见。
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                    var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
                    DisposableEffect(lifecycle) {
                        val observer = LifecycleEventObserver { _, _ -> resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
                        lifecycle.addObserver(observer)
                        onDispose { lifecycle.removeObserver(observer) }
                    }
                    FloatHealthPoll(state, resumed)
                    LaunchedEffect(state.currentSessionId) {
                        state.currentSessionId?.let { prefs.edit().putString(KEY_SESSION, it).apply() }
                    }
                    FloatChatScreen(
                        state = state,
                        enter = enterState,
                        resetToChatSeq = chatResetSeq,
                        capture = { captureScreen() },
                        onOpenInApp = ::openInApp,
                        onClosed = ::finishQuietly,
                    )
                }
            }
        }
    }

    private fun updateEnter(intent: Intent) {
        enterState = when (intent.getStringExtra(EdgePanel.EXTRA_SIDE)) {
            "LEFT" -> FloatEnter.LEFT
            "RIGHT" -> FloatEnter.RIGHT
            else -> FloatEnter.BOTTOM
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateEnter(intent)
        chatResetSeq++
        handleIntent(intent)
    }

    /** 面板「操作手机」、面板「letoy」、系统分享进来的文字/图片。 */
    private fun handleIntent(intent: Intent) {
        if (intent.getBooleanExtra(EdgePanel.EXTRA_PHONE_MODE, false)) {
            intent.removeExtra(EdgePanel.EXTRA_PHONE_MODE)
            state.startDraft("", emptyList(), phone = true)
            return
        }
        // 面板「letoy」：普通对话框，不能接着停在上次「操作手机」的模式里
        if (intent.action == EdgePanel.ACTION_FLOAT_CHAT) {
            state.phoneMode = false
            return
        }
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val text = listOfNotNull(
            intent.getStringExtra(Intent.EXTRA_SUBJECT),
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
        ).map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
        val streams = if (intent.action == Intent.ACTION_SEND) {
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        } else {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        }
        val images = streams.filter {
            contentResolver.getType(it)?.startsWith("image/") ?: (intent.type?.startsWith("image/") == true)
        }
        // 一条消息最多带 MAX_IMAGES 张图（超出的由 attachImages 提示上限）；
        // 非图片文件请用「保存到 letoy」进 /root/inbox
        if (streams.size > images.size) Toast.makeText(this, R.string.float_share_files_ignored, Toast.LENGTH_LONG).show()
        state.startDraft(text, images, phone = false)
        // 处理完换掉 action，重建时不会再分享一遍
        intent.action = Intent.ACTION_MAIN
    }

    // visible 跟 onStart/onStop 走而不是 onResume/onPause：相册、相机、权限框盖在上面时悬浮框仍算「在看」
    override fun onStart() {
        super.onStart()
        state.visible = true
        state.seenCurrent()
    }

    override fun onResume() {
        super.onResume()
        state.syncFromPrefs() // 悬浮框这份只拉配置，不跟主页面的 Worker 偏好
    }

    override fun onStop() {
        super.onStop()
        state.visible = false
    }

    /** 看屏幕提问：经无障碍服务截一张（把手先藏起来），存进 cache/screen，交给发图流程（压缩、预览都复用）。 */
    private suspend fun captureScreen(): Pair<Uri?, String?> {
        val res = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine<Pair<Bitmap?, String?>> { c ->
                EdgePanel.captureScreen(this@FloatChatActivity) { b, e -> if (c.isActive) c.resume(b to e) else b?.recycle() }
            }
        } ?: return null to getString(R.string.float_capture_timeout)
        val (bmp, error) = res
        if (bmp == null) return null to error
        return withContext(Dispatchers.IO) {
            try {
                val dir = File(cacheDir, "screen").apply { mkdirs() }
                val now = System.currentTimeMillis()
                dir.listFiles()?.filter { now - it.lastModified() > KEEP_SHOTS_MS }?.forEach { it.delete() }
                val file = File(dir, "SCR_$now.jpg")
                file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                Pair<Uri?, String?>(Uri.fromFile(file), null)
            } catch (e: Exception) {
                Pair<Uri?, String?>(null, e.message ?: e.javaClass.simpleName)
            } finally {
                bmp.recycle()
            }
        }
    }

    /** 在 letoy 主界面里接着看这个会话：无条件交接当前 Worker、草稿文字、待发截图与操作手机模式 */
    private fun openInApp() {
        val mainState = ChatState.get(this)
        val draftText = state.input
        val draftImgs = state.pendingImages
        val draftPhone = state.phoneMode
        val sid = state.currentSessionId
        mainState.adoptFloatingDraft(state.worker, draftText, draftImgs, draftPhone, sid)
        state.input = ""
        if (draftImgs.isNotEmpty()) state.detachAllPendingImagesWithoutDelete()
        val open = AppNav.main(this, toChat = true)
        sid?.let { open.putExtra(ChatNotify.EXTRA_SESSION, it).putExtra(ChatNotify.EXTRA_WORKER, state.worker) }
        startActivity(open)
        finishQuietly()
    }

    private fun finishQuietly() {
        finish()
        noTransition(open = false)
    }

    private fun noTransition(open: Boolean) {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(if (open) Activity.OVERRIDE_TRANSITION_OPEN else Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private companion object {
        const val PREFS = "float_chat"
        const val KEY_SESSION = "session"
        const val KEEP_SHOTS_MS = 60 * 60 * 1000L
    }
}
