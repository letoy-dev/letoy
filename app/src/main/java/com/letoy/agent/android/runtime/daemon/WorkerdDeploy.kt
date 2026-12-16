package com.letoy.agent.android.runtime.daemon

import android.content.Context
import java.io.File
import com.letoy.agent.android.runtime.ProotRuntime

/**
 * assets/workerd → files/workerd 增量释放。assets 里带 VERSION（构建期从
 * server.cjs 解析），版本没变就不动盘——升级换包即更新 workerd 代码。
 * 顺手在 rootfs 里放 /usr/local/bin/letoy wrapper（letoy-cli 第三客户端，
 * ssh/proot shell 里可用；真身在 bind 进来的 /workerd，随 workerd 热升级）。
 */
object WorkerdDeploy {

    fun ensure(ctx: Context): File {
        val dst = File(ctx.filesDir, "workerd")
        val ver = ctx.assets.open("workerd/VERSION").use { it.readBytes().toString(Charsets.UTF_8).trim() }
        val marker = File(dst, "VERSION")
        if (marker.exists() && marker.readText().trim() == ver) {
            installCli(ctx) // 版本没变也刷一遍 wrapper（幂等，rootfs 可能被重装过）
            ensureGroups(ctx)
            releaseSeed(ctx)
            return dst
        }
        dst.deleteRecursively()
        dst.mkdirs()
        copyAll(ctx, dst, "workerd")
        installCli(ctx)
        ensureGroups(ctx)
        releaseSeed(ctx) // deleteRecursively 连带删过 selfhost-src，重释放放最后
        return dst
    }

    /**
     * 种子源码快照（selfhost-design §3.4）：assets/selfhost → files/workerd/
     * selfhost-src，guest 里即 /workerd/selfhost-src，`tc.cjs source`/build.sh
     * 从这解出源码树。App 升级而 workerd VERSION 没变时种子也要换，所以不能
     * 挂在 workerd 版本闸里，按 SOURCE_COMMIT 内容自幂等
     */
    private fun releaseSeed(ctx: Context) {
        val names = ctx.assets.list("selfhost").orEmpty()
        if (names.isEmpty()) return
        val commit = ctx.assets.open("selfhost/SOURCE_COMMIT").use {
            it.readBytes().toString(Charsets.UTF_8).trim()
        }
        val dst = File(File(ctx.filesDir, "workerd"), "selfhost-src")
        val marker = File(dst, "SOURCE_COMMIT")
        if (marker.exists() && marker.readText().trim() == commit) return
        dst.deleteRecursively()
        dst.mkdirs()
        names.forEach { name ->
            ctx.assets.open("selfhost/$name").use { input ->
                File(dst, name).outputStream().use { input.copyTo(it) }
            }
        }
    }

    /**
     * rootfs /etc/group 补 Android 补充组名。proot 透传 App 进程的补充 gid
     * （inet/everybody/u0_aXXX 缓存组等），bash 启动查不到名会打
     * "groups: cannot find name for group ID …" 每会话 4 行噪音。组名无实义，
     * 统一 letoy_g<gid>，已存在的 gid 不动（幂等）。
     */
    private fun ensureGroups(ctx: Context) {
        val g = File(ProotRuntime.rootfsDir(ctx), "etc/group")
        if (!g.exists()) return
        val known = g.readLines().mapNotNull { it.split(':').getOrNull(2)?.toLongOrNull() }.toHashSet()
        val mine = File("/proc/self/status").readLines()
            .firstOrNull { it.startsWith("Groups:") }?.removePrefix("Groups:")?.trim()
            ?.split(Regex("\\s+"))?.mapNotNull { it.toLongOrNull() } ?: return
        val add = mine.filter { it > 0 && it !in known }
        if (add.isEmpty()) return
        val text = g.readText()
        val prefix = if (text.isEmpty() || text.endsWith("\n")) "" else "\n"
        g.appendText(prefix + add.joinToString("\n") { "letoy_g$it:x:$it:" } + "\n")
    }

    /** rootfs 未装好（首启解压前）时不放，避免在半成品 rootfs 里留目录 */
    private fun installCli(ctx: Context) {
        val rootfs = ProotRuntime.rootfsDir(ctx)
        if (!File(rootfs, "usr/bin").exists()) return
        val bin = File(rootfs, "usr/local/bin/letoy")
        bin.parentFile?.mkdirs()
        bin.writeText("#!/bin/sh\nexec /opt/node/bin/node /workerd/cli/letoy.cjs \"$@\"\n")
        bin.setExecutable(true, false)
        // 终端/ssh 里 adb 走 keeper 的 UDS（不开 TCP 5037——安卓回环全网共享）。
        // 每次部署都刷（幂等）：老 bundle 里的 adb 装上后首次进 shell 就能用
        val adbEnv = File(rootfs, "etc/profile.d/letoy-adb.sh")
        adbEnv.parentFile?.mkdirs()
        adbEnv.writeText(
            "export ADB_SERVER_SOCKET=localfilesystem:/sockets/adb.sock\n" +
                // 不设 ANDROID_SERIAL：自动探测注册名是 emulator-5554，设了反让裸 adb 报 not found
                "export ADB_LIBUSB=0\n",
        )
        // 自举工具链环境（selfhost-design §4.2）：没装工具链时 tc/current 不存在，
        // 静默跳过；装好后不用重启 workerd/终端即可用。每次部署都刷（幂等）
        File(rootfs, "etc/profile.d/letoy-selfhost.sh").writeText(
            "[ -f /opt/letoy-selfhost/tc/current/env.sh ] && . /opt/letoy-selfhost/tc/current/env.sh\n",
        )
    }

    private fun copyAll(ctx: Context, dst: File, path: String) {
        val children = ctx.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            val out = File(dst, path.removePrefix("workerd/"))
            out.parentFile?.mkdirs()
            ctx.assets.open(path).use { input -> out.outputStream().use { input.copyTo(it) } }
            return
        }
        children.forEach { copyAll(ctx, dst, "$path/$it") }
    }
}
