package com.letoy.agent.android.core.util

/**
 * SpeedMeter 自测（零依赖）：覆盖断点续传、慢速轮询不虚高、停滞归零、重下重置与单位格式化。
 */
object SpeedMeterSelfTest {
    private var passed = 0

    private fun eq(name: String, expect: Any?, actual: Any?) {
        if (expect != actual) throw IllegalStateException("$name: expect=<$expect> actual=<$actual>")
        passed++
    }

    private fun testResumeDoesNotSpike() {
        val m = SpeedMeter()
        // 断点续传从 22MB 开始：首点作为基线，不把 22MB 算作网速
        eq("resume-first", 0L, m.sample(1_000L, 22_000_000L))
        // 500ms 后涨了 500KB → 真实网速 1 MB/s（而不是 22.5MB / 0.5s = 45 MB/s）
        eq("resume-real", 1_000_000L, m.sample(1_500L, 22_500_000L))
    }

    private fun testSlowPollNoInflation() {
        val m = SpeedMeter()
        // 模拟每 400ms 轮询一次，但真实网速只有 100 KB/s，每 2 秒才上报一次 200KB 增量
        eq("slow-0", 0L, m.sample(0L, 0L))
        eq("slow-400", 0L, m.sample(400L, 0L))
        eq("slow-800", 0L, m.sample(800L, 0L))
        eq("slow-1200", 0L, m.sample(1_200L, 0L))
        eq("slow-1600", 0L, m.sample(1_600L, 0L))
        // 第 2000ms 时涨了 200KB：正确应为 100 KB/s，不能因为上次轮询在 1600ms 而虚高成 500 KB/s
        eq("slow-2000", 100_000L, m.sample(2_000L, 200_000L))
    }

    private fun testStallDecaysToZero() {
        val m = SpeedMeter(windowMs = 4_000L)
        m.sample(0L, 0L)
        eq("stall-active", 1_000_000L, m.sample(1_000L, 1_000_000L))
        // 接下来 5 秒停滞不动，滑出 4 秒窗口后归零
        m.sample(2_000L, 1_000_000L)
        m.sample(3_000L, 1_000_000L)
        m.sample(4_000L, 1_000_000L)
        m.sample(5_000L, 1_000_000L)
        eq("stall-zero", 0L, m.sample(6_000L, 1_000_000L))
    }

    private fun testRestartResetsWindow() {
        val m = SpeedMeter()
        m.sample(0L, 10_000_000L)
        eq("before-restart", 2_000_000L, m.sample(1_000L, 12_000_000L))
        // 416 / 换源从 0 重下
        eq("after-restart-0", 0L, m.sample(1_500L, 0L))
        eq("after-restart-real", 500_000L, m.sample(2_500L, 500_000L))
    }

    private fun testFormat() {
        eq("fmt-0", "0 B/s", SpeedMeter.format(0L))
        eq("fmt-b", "512 B/s", SpeedMeter.format(512L))
        eq("fmt-kb-edge", "1 KB/s", SpeedMeter.format(1_000L))
        eq("fmt-kb", "850 KB/s", SpeedMeter.format(850_400L))
        eq("fmt-mb-edge", "1.0 MB/s", SpeedMeter.format(1_000_000L))
        eq("fmt-mb", "12.5 MB/s", SpeedMeter.format(12_500_000L))
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testResumeDoesNotSpike()
        testSlowPollNoInflation()
        testStallDecaysToZero()
        testRestartResetsWindow()
        testFormat()
        println("SpeedMeterSelfTest OK ($passed assertions)")
    }
}
