package com.letoy.agent.android.runtime

import com.letoy.agent.android.runtime.install.RuntimeBootstrap

/** 运行时状态骨架。idle → installing/running → error；状态来源将是 workerd /health。 */
object RuntimeState {
    @Volatile var status: String = "idle"
    @Volatile var detail: String = ""

    /** 首启下载/安装的单行进度（如 "45% (67/149MB)"），空串表示无进度可显示 */
    @Volatile var progress: String = ""

    /** 结构化安装进度（向导驱动用；null=当前无进度阶段，如解压中/未在装） */
    @Volatile var install: RuntimeBootstrap.InstallProgress? = null

    /** workerd /hello 最近一次成功应答（null=尚未通过）；向导的完成判据 */
    @Volatile var hello: String? = null

    /** /hello 的能力清单（协议 12）：客户端按 feature 判断入口显隐（cwd/steps/…），
     *  不比协议号——某一项回滚时不用把协议号倒回去。空 = 老 workerd / 尚未握手。 */
    @Volatile var features: Set<String> = emptySet()

    /** 聊天页有轮次正在流式（ChatState.send 维护）。设置页 OTA 前查：
     *  更新第一步就是杀 workerd，会把正在答的轮硬断、partial 也不落库。 */
    @Volatile var chatBusy: Boolean = false

    /** 本机 ADB 状态一行（AdbSetup 维护，设置页/dump 用），如 "CONNECTED · 127.0.0.1:5555" */
    @Volatile var adb: String = ""
}
