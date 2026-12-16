package com.letoy.agent.android.core.util

import java.util.Locale

/**
 * 统一的下载网速滑动窗口计算与格式化工具。
 *
 * 解决三个常见失真：
 * 1) 断点续传：首个有效样本的字节数作为基线，不把续传前已下载的体积算进网速；
 * 2) 轮询空转：done 未增长时不重置基准时间，避免下一次进度跳变时除以极小 dt 导致网速虚高；
 * 3) 停滞或重下：超过窗口无增长时速度归零，done 倒退（416/换源重下）时自动清空重算。
 */
class SpeedMeter(
    private val windowMs: Long = 4_000L,
    private val minWindowMs: Long = 400L,
) {
    private val samples = ArrayDeque<LongArray>()
    private var lastBytes = -1L

    fun reset() {
        samples.clear()
        lastBytes = -1L
    }

    /**
     * 喂入单调时间戳 [nowMs] 与累计已下载字节 [doneBytes]，返回平滑网速（bytes/sec）。
     * 采样窗口不足 [minWindowMs] 时返回 0。
     */
    fun sample(nowMs: Long, doneBytes: Long): Long {
        if (doneBytes < 0L) return 0L
        if (lastBytes >= 0L && doneBytes < lastBytes) {
            samples.clear()
        }
        lastBytes = doneBytes

        val tail = samples.lastOrNull()
        if (tail == null) {
            samples.addLast(longArrayOf(nowMs, doneBytes))
            return 0L
        }
        if (nowMs < tail[0]) return 0L

        if (nowMs == tail[0]) {
            tail[1] = doneBytes
        } else if (doneBytes != tail[1] || nowMs - tail[0] >= 250L) {
            samples.addLast(longArrayOf(nowMs, doneBytes))
        }

        while (samples.size > 2 && nowMs - samples.first()[0] > windowMs) {
            samples.removeFirst()
        }

        val head = samples.first()
        val dt = nowMs - head[0]
        if (dt < minWindowMs) return 0L
        val delta = (doneBytes - head[1]).coerceAtLeast(0L)
        return delta * 1000L / dt
    }

    companion object {
        /** 统一网速格式化（SI 十进制，带空格，固定小数点）。 */
        fun format(bps: Long): String = when {
            bps <= 0L -> "0 B/s"
            bps < 1_000L -> "$bps B/s"
            bps < 1_000_000L -> "${bps / 1_000L} KB/s"
            else -> "%.1f MB/s".format(Locale.US, bps / 1_000_000.0)
        }
    }
}
