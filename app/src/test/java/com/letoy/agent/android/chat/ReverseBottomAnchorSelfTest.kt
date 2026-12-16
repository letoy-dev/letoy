package com.letoy.agent.android.chat


/**
 * 聊天列表（reverseLayout = true）非贴底流式锚定补偿自测（零依赖）：
 * 覆盖贴底跟随、上滑查看历史期间底部流式消息持续增高、长回复单屏内滚动、
 * 思考块折叠收缩（仍可见 / 剧烈收缩滑出视口）、已滑过 index 0（锚在 index >= 1）、
 * 离屏后快甩返回不误补、新消息插入换 key 等场景。
 */
object ReverseBottomAnchorSelfTest {
    private var passed = 0

    private fun eq(name: String, expect: Any?, actual: Any?) {
        if (expect != actual) throw IllegalStateException("$name: expect=<$expect> actual=<$actual>")
        passed++
    }

    private fun followBottomNeverCompensates() {
        val a = ReverseBottomAnchor()
        eq("init-bottom", 0, a.onLayout(true, 0, 0, false, 1L, 200, 0L, 218))
        // 贴底流式持续增高：不补偿，由 reverseLayout 原生贴底
        eq("stream-bottom-1", 0, a.onLayout(true, 0, 0, false, 1L, 320, 0L, 338))
        eq("stream-bottom-2", 0, a.onLayout(true, 0, 0, false, 1L, 900, 0L, 918))
    }

    private fun scrolledUpStreamingGrowthCompensatesExactly() {
        val a = ReverseBottomAnchor()
        // 初始贴底，index 0 高 1000
        eq("base", 0, a.onLayout(true, 0, 0, false, 10L, 1000, 9L, 1018))
        // 用户往上滑 300px：followBottom 断开，index 0 顶缘在 700，item 1 在 718
        eq("scroll-up", 0, a.onLayout(false, 0, 300, true, 10L, 1000, 9L, 718))
        // 模型流式输出 +80px（高度 1000 → 1080）：必须补偿 +80，保持 item 1 仍在 718
        eq("grow-while-drag", 80, a.onLayout(false, 0, 300, true, 10L, 1080, 9L, 798))
        a.syncAfterCompensate(false, 0, 380, 10L, 1080, 9L, 718)
        // 同帧二次回调幂等（delta=0）
        eq("idempotent-after-sync", 0, a.onLayout(false, 0, 380, false, 10L, 1080, 9L, 718))
        // 停手阅读时继续流式输出 +120px（高度 1080 → 1200），即使 item 1 已出屏（null）也要补偿
        eq("grow-long-reply", 120, a.onLayout(false, 0, 380, false, 10L, 1200, null, 0))
        a.syncAfterCompensate(false, 0, 500, 10L, 1200, null, 0)
    }

    private fun scrolledPastIndexZeroDoesNotCompensate() {
        val a = ReverseBottomAnchor()
        eq("base", 0, a.onLayout(false, 0, 300, false, 10L, 500, 9L, 218))
        // 用户继续往上滑过整个 index 0，现在锚在 index 1（offset 50），index 0 仍在 padding 区可见
        eq("past-0", 0, a.onLayout(false, 1, 50, false, 10L, 500, 9L, -50))
        // index 0 在输入栏后面继续增高：LazyColumn 锚在 index 1，绝不能误补偿把 index 1 顶走
        eq("past-0-grow", 0, a.onLayout(false, 1, 50, false, 10L, 720, 9L, -50))
        eq("past-0-shrink", 0, a.onLayout(false, 1, 50, false, 10L, 300, 9L, -50))
    }

    private fun thinkingCollapseShrinkCompensates() {
        // 场景 A：思考块折叠，index 0 从 1500 缩到 900，仍可见（firstIndex 仍为 0）
        val a = ReverseBottomAnchor()
        eq("a-base", 0, a.onLayout(false, 0, 1000, false, 20L, 1500, 19L, 518))
        eq("a-shrink", -600, a.onLayout(false, 0, 1000, false, 20L, 900, 19L, -82))
        a.syncAfterCompensate(false, 0, 400, 20L, 900, 19L, 518)

        // 场景 B：思考块剧烈折叠（1500 → 150），index 0 仍在 padding 区但 firstIndex 被挤到 1
        val b = ReverseBottomAnchor()
        eq("b-base", 0, b.onLayout(false, 0, 1000, false, 20L, 1500, 19L, 518))
        eq("b-shrink-pushed", -1350, b.onLayout(false, 1, 832, false, 20L, 150, 19L, -832))

        // 场景 C：思考块剧烈折叠（1500 → 150），index 0 直接滑出可见区（item0Key=null），按 index 1 下掉位移拉回
        val c = ReverseBottomAnchor()
        eq("c-base", 0, c.onLayout(false, 0, 1000, false, 20L, 1500, 19L, 518))
        c.onItem0Disposed(20L)
        eq("c-vanished", -1350, c.onLayout(false, 1, 832, false, null, -1, 19L, -832))
    }

    private fun disposeAndFastFlingBackDoesNotMiscompensate() {
        val a = ReverseBottomAnchor()
        eq("base", 0, a.onLayout(false, 0, 300, false, 30L, 500, 29L, 218))
        // 滚到高位，index 0 离开组合
        eq("to-index-1", 0, a.onLayout(false, 1, 100, true, 30L, 500, 29L, -100))
        a.onItem0Disposed(30L)
        // 离屏期间 index 0 涨到了 1800，用户一把快甩直接回到 index 0 offset 400：不应误补 +1300
        eq("fling-back", 0, a.onLayout(false, 0, 400, true, 30L, 1800, null, 0))
        // 落地后再次流式增长 +60：正常按新基线 1800 补偿 +60
        eq("after-fling-grow", 60, a.onLayout(false, 0, 400, false, 30L, 1860, null, 0))
    }

    private fun newMessageKeyChangeDoesNotMiscompensate() {
        val a = ReverseBottomAnchor()
        eq("base", 0, a.onLayout(false, 0, 200, false, 40L, 800, 39L, 618))
        // 新消息插入 index 0（key 40L → 41L，高度 120）：换 key 不当作同一消息缩高
        eq("new-key", 0, a.onLayout(false, 0, 200, false, 41L, 120, 40L, -80))
    }

    private fun returnFromHigherIndexWithoutDisposeDoesNotMiscompensate() {
        val a = ReverseBottomAnchor()
        eq("base", 0, a.onLayout(false, 0, 300, false, 35L, 500, 34L, 218))
        // 滚到高位，item 0 滑出可见区（即使 SubcomposeLayout 复用池未触发 onItem0Disposed）
        eq("offscreen", 0, a.onLayout(false, 2, 120, true, null, -1, null, 0))
        // 离屏期间 item 0 涨到 2000，用户滚回 index 0 offset 400：绝不能误补 +1500
        eq("return-no-miscomp", 0, a.onLayout(false, 0, 400, true, 35L, 2000, null, 0))
        // 落地后再次流式增长 +50：正常按新基线 2000 补偿 +50
        eq("after-return-grow", 50, a.onLayout(false, 0, 400, false, 35L, 2050, null, 0))
    }

    fun runAll(): String {
        followBottomNeverCompensates()
        scrolledUpStreamingGrowthCompensatesExactly()
        scrolledPastIndexZeroDoesNotCompensate()
        thinkingCollapseShrinkCompensates()
        disposeAndFastFlingBackDoesNotMiscompensate()
        newMessageKeyChangeDoesNotMiscompensate()
        returnFromHigherIndexWithoutDisposeDoesNotMiscompensate()
        return "ReverseBottomAnchorSelfTest: $passed checks passed"
    }

    @JvmStatic
    fun main(args: Array<String>) = println(runAll())
}
