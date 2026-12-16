package com.letoy.agent.android.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 与系统键盘动画逐帧同步的底部 inset。
 *
 * 部分设备只在键盘动画结束时回调一次 IME inset，使用独立弹簧动画
 * 去追会与键盘动画脱节、一顿一顿。这里挂 WindowInsetsAnimationCompat.Callback，
 * 用 onProgress 每帧插值出的 inset 直接驱动布局——零自跑动画，天然与键盘同频
 * （DISPATCH_MODE_STOP 顺带冻结动画期间的静态分发，避免两路值打架）。
 * API<30 没有动画回调，退化为静态值直接跳变，行为等同无动画版。
 *
 * 贴底列表不要用这个值去补偿滚动（0.22.40/41 两轮教训：补偿执行时视口
 * 还没缩，贴底状态没有可滚空间，增量全被丢弃）——列表用 reverseLayout
 * 锚在底部，视口怎么缩都自动贴底。
 *
 * 聊天页不使用 [onFrameDelta] 反向滚动：翻历史时
 * IME inset 不缩列表视口（只抬输入卡），正文天然钉原地；贴底时 inset 计入
 * 列表 contentPadding 由 reverseLayout 吸收。onFrameDelta 参数保留给还
 * 需要「视口跟随缩放 + 反向滚」的调用方。
 */
@Composable
internal fun rememberSyncedImeBottom(onFrameDelta: ((Float) -> Unit)? = null): State<Dp> {
    val view = LocalView.current
    val density = LocalDensity.current
    val progress = remember { mutableIntStateOf(-1) } // 动画中=当前帧 px；-1=无动画
    val settled = WindowInsets.ime.union(WindowInsets.navigationBars)
        .asPaddingValues().calculateBottomPadding()
    DisposableEffect(view) {
        val types = WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.navigationBars()
        // 增量基线：上次回报值。挂接时取当前静态 inset，首帧增量才不会虚大
        var last = ViewCompat.getRootWindowInsets(view)?.getInsets(types)?.bottom ?: 0
        val callback = object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
            override fun onProgress(insets: WindowInsetsCompat,
                running: MutableList<WindowInsetsAnimationCompat>) = insets.also {
                val cur = it.getInsets(types).bottom
                if (cur != last) {
                    onFrameDelta?.invoke((cur - last).toFloat())
                    last = cur
                }
                progress.intValue = cur
            }

            override fun onEnd(animation: WindowInsetsAnimationCompat) {
                // 延后一拍到静态分发之后：settled 就绪再切换，两值相等无跳变
                view.post { progress.intValue = -1 }
            }
        }
        ViewCompat.setWindowInsetsAnimationCallback(view, callback)
        onDispose { ViewCompat.setWindowInsetsAnimationCallback(view, null) }
    }
    val latestSettled = rememberUpdatedState(settled)
    return remember(density) {
        derivedStateOf {
            if (progress.intValue >= 0) with(density) { progress.intValue.toDp() } else latestSettled.value
        }
    }
}
