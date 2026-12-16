package com.letoy.agent.android.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.layout.onGloballyPositioned

/**
 * 聊天消息列表（reverseLayout = true）的视口锚定控制器：
 * 1. 用户手指向下滑（往上翻历史，available.y > 0）时在输入阶段同步断开 followBottom，
 *    无跨帧延迟、不漏快甩，触底再往下拽时也不误翻 false；
 * 2. 非贴底状态下，当底部流式消息（index 0）增高或收缩时，在同一帧 draw 前通过
 *    dispatchRawDelta + forceRemeasure 同步补偿滚动偏移，防止历史内容被顶跑/界面往下跳。
 */
internal class ChatScrollPinning(
    private val listState: LazyListState,
    private val state: ChatState,
) {
    private val anchor = ReverseBottomAnchor()
    private var remeasurement: Remeasurement? = null
    private var compensating = false
    private var relayedOutDuringDispatch = false

    val listModifier: Modifier = Modifier
        .nestedScroll(object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) {
                    state.followBottom = false
                }
                return Offset.Zero
            }
        })
        .then(object : RemeasurementModifier {
            override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
                this@ChatScrollPinning.remeasurement = remeasurement
            }
        })
        .onGloballyPositioned { onItemPositioned() }

    fun onItemPositioned() {
        if (compensating) {
            relayedOutDuringDispatch = true
            return
        }
        val info = listState.layoutInfo
        val item0 = info.visibleItemsInfo.firstOrNull { it.index == 0 }
        val item1 = info.visibleItemsInfo.firstOrNull { it.index == 1 }
        val delta = anchor.onLayout(
            followBottom = state.followBottom,
            firstIndex = listState.firstVisibleItemIndex,
            firstOffset = listState.firstVisibleItemScrollOffset,
            isScrolling = listState.isScrollInProgress,
            item0Key = item0?.key,
            item0Size = item0?.size ?: -1,
            item1Key = item1?.key,
            item1Offset = item1?.offset ?: 0,
        )
        if (delta == 0) return
        compensating = true
        relayedOutDuringDispatch = false
        try {
            val consumed = listState.dispatchRawDelta(delta.toFloat())
            if (consumed != 0f && !relayedOutDuringDispatch) {
                remeasurement?.forceRemeasure()
            }
            val after = listState.layoutInfo
            val after0 = after.visibleItemsInfo.firstOrNull { it.index == 0 }
            val after1 = after.visibleItemsInfo.firstOrNull { it.index == 1 }
            anchor.syncAfterCompensate(
                followBottom = state.followBottom,
                firstIndex = listState.firstVisibleItemIndex,
                firstOffset = listState.firstVisibleItemScrollOffset,
                item0Key = after0?.key,
                item0Size = after0?.size ?: -1,
                item1Key = after1?.key,
                item1Offset = after1?.offset ?: 0,
            )
        } finally {
            compensating = false
        }
    }

    fun onItem0Disposed(key: Any) {
        anchor.onItem0Disposed(key)
    }
}

@Composable
internal fun rememberChatScrollPinning(listState: LazyListState, state: ChatState): ChatScrollPinning =
    remember(listState, state) { ChatScrollPinning(listState, state) }

@Composable
internal fun ChatScrollPinning.itemModifier(reversedIndex: Int, key: Any): Modifier {
    if (reversedIndex > 1) return Modifier
    if (reversedIndex == 0) {
        DisposableEffect(key) {
            onDispose { onItem0Disposed(key) }
        }
    }
    return Modifier.onGloballyPositioned { onItemPositioned() }
}
