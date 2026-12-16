package com.letoy.agent.android.chat

/**
 * 补偿 reverseLayout LazyColumn 在非贴底状态下底部消息（index 0）高度变化导致的视口跳动。
 *
 * reverseLayout=true 时 LazyListState 锚在 index 0 的底缘（firstVisibleItemScrollOffset 从底缘算起）：
 * 模型流式输出（或思考块展开/折叠）改变 index 0 的高度 ΔH 时，其顶缘和上方所有历史消息会被整体顶上/拉下 ΔH，
 * 表现为往上翻历史时界面一直往下跳。
 *
 * 在 !followBottom 且当前锚在 index 0（或刚因 index 0 剧烈收缩滑出到 index > 0）时，
 * 返回需传给 `LazyListState.dispatchRawDelta` 的像素补偿量（正值增大 scrollOffset，保持 index 0 顶缘与上方历史静止）。
 * 纯 Kotlin 无 Compose/Android 依赖，供单测直接驱动。
 */
internal class ReverseBottomAnchor {
    private var lastKey: Any? = null
    private var lastSize: Int = -1
    private var wasAtZero: Boolean = false
    private var wasAnchoredAtZero: Boolean = false
    private var lastAboveKey: Any? = null
    private var lastAboveOffset: Int = 0

    fun onLayout(
        followBottom: Boolean,
        firstIndex: Int,
        firstOffset: Int,
        isScrolling: Boolean,
        item0Key: Any?,
        item0Size: Int,
        item1Key: Any?,
        item1Offset: Int,
    ): Int {
        val atZeroNow = firstIndex == 0 && item0Key != null
        val anchoredAtZeroNow = !followBottom && atZeroNow && firstOffset > 0
        var compensation = 0

        if (!followBottom) {
            if (item0Key != null && item0Key == lastKey && lastSize >= 0) {
                val delta = item0Size - lastSize
                if (delta != 0 && ((anchoredAtZeroNow && wasAtZero) || (wasAnchoredAtZero && !isScrolling && delta < 0))) {
                    compensation = delta
                }
            } else if (item0Key == null && wasAnchoredAtZero && !isScrolling &&
                item1Key != null && item1Key == lastAboveKey
            ) {
                // index 0 单帧剧烈收缩（如长思考块自动折叠）导致直接滑出可见区、index 1 往下掉：
                // 按 index 1 的负位移向 index 0 方向回滚，触底自动截停。
                val shift = item1Offset - lastAboveOffset
                if (shift < 0) compensation = shift
            }
        }

        // 先更新基线再返回，防止后续同步重排重入时重复补偿；item0 不可见时立即清空旧高度基线，
        // 避免 SubcomposeLayout 复用池未触发 onDispose 时，滚回 index 0 拿过期高度误补偿。
        if (item0Key != null) {
            lastKey = item0Key
            lastSize = item0Size
        } else {
            lastKey = null
            lastSize = -1
        }
        wasAtZero = atZeroNow
        wasAnchoredAtZero = anchoredAtZeroNow
        lastAboveKey = item1Key
        lastAboveOffset = item1Offset - compensation
        return compensation
    }

    fun syncAfterCompensate(
        followBottom: Boolean,
        firstIndex: Int,
        firstOffset: Int,
        item0Key: Any?,
        item0Size: Int,
        item1Key: Any?,
        item1Offset: Int,
    ) {
        if (item0Key != null) {
            lastKey = item0Key
            lastSize = item0Size
        } else {
            lastKey = null
            lastSize = -1
        }
        wasAtZero = firstIndex == 0 && item0Key != null
        wasAnchoredAtZero = !followBottom && wasAtZero && firstOffset > 0
        lastAboveKey = item1Key
        lastAboveOffset = item1Offset
    }

    /** index 0 离开组合（滚离视口）时清掉旧高度基线，避免以后快甩回来拿过期高度误补偿。 */
    fun onItem0Disposed(key: Any) {
        if (lastKey == key) {
            lastKey = null
            lastSize = -1
        }
    }
}
