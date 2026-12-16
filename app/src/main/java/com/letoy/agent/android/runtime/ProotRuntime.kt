package com.letoy.agent.android.runtime

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import com.letoy.agent.android.runtime.daemon.SshDaemon
import com.letoy.agent.android.runtime.daemon.WorkerDaemon

/**
 * proot 引导：从 nativeLibraryDir 取 proot，对 files/rootfs 起容器跑命令。
 * 参数对齐 Termux proot-distro 的实践（--link2symlink / -0 / bind 三件套）。
 * 后续 workerd 进 rootfs 后，这里换成持久进程的启停管理。
 */
object ProotRuntime {

    fun prootBinary(ctx: Context): File = File(ctx.applicationInfo.nativeLibraryDir, "libproot.so")
    fun rootfsDir(ctx: Context): File = File(ctx.filesDir, "rootfs")

    /** /root 用户数据（CLI 登录态/项目/自装环境）独立于 rootfs 存放，
     *  换 rootfs（OTA/重装）不再动它。所有起 proot 的入口统一 bind 到 /root。 */
    fun rootHomeDir(ctx: Context): File = File(ctx.filesDir, "roothome")

    /** 确保 roothome 就绪；首次启用时把旧 rootfs/root 里的数据搬过来（幂等）。 */
    fun ensureRootHome(ctx: Context): File {
        val home = rootHomeDir(ctx).apply { mkdirs() }
        val legacy = File(rootfsDir(ctx), "root")
        if (home.listFiles().isNullOrEmpty() && legacy.isDirectory) {
            legacy.listFiles()?.forEach { copyTree(it, File(home, it.name)) }
        }
        return home
    }

    private fun copyTree(src: File, dst: File) {
        if (src.isDirectory) {
            dst.mkdirs()
            src.listFiles()?.forEach { copyTree(it, File(dst, it.name)) }
        } else runCatching { src.copyTo(dst, overwrite = false) }
    }

    /**
     * proot 的动态依赖库（libtalloc 等）走 assets：jniLibs 只收 .so 结尾的文件，
     * 而 libtalloc.so.2 这类带版本号的库不需要 exec 权限，释放到 filesDir/lib
     * 用 LD_LIBRARY_PATH 指过去即可。升级换包时按大小不同重释放。
     */
    private fun ensureRuntimeLibs(ctx: Context): File {
        val dir = File(ctx.filesDir, "lib")
        dir.mkdirs()
        ctx.assets.list("runtime")?.forEach { name ->
            val out = File(dir, name)
            val src = ctx.assets.open("runtime/$name")
            src.use { input ->
                if (!out.exists() || out.length() != input.available().toLong()) {
                    out.outputStream().use { input.copyTo(it) }
                }
            }
        }
        return dir
    }

    /** proot 与 rootfs 是否都就位（rootfs 以 /bin 存在为准） */
    fun isReady(ctx: Context): Boolean =
        prootBinary(ctx).exists() && File(rootfsDir(ctx), "bin").exists()

    /** proot 基础参数（rootfs + 系统三件套 bind），常驻进程按需追加自己的 bind 与命令 */
    fun baseArgs(ctx: Context): List<String> = listOf(
        prootBinary(ctx).absolutePath,
        "--link2symlink", "-0",
        "-r", rootfsDir(ctx).absolutePath,
        "-b", "/dev", "-b", "/proc", "-b", "/sys",
    )

    /**
     * 宿主目录 → 容器路径的统一 bind：
     * /workerd 代码、/sockets UDS、/state 数据、/media 图片、/root 用户家目录。
     * WorkerDaemon / SshDaemon（及 AdbServerDaemon）共用，
     * 保证 ssh 进来与内嵌终端看到的是同一个 letoy（否则 ssh 里 letoy CLI 是坏的）。
     */
    fun guestBinds(ctx: Context): List<String> {
        val files = ctx.filesDir
        File(files, "sockets").mkdirs()
        File(files, "state").mkdirs()
        File(files, "media").mkdirs()
        // 自举工具链（selfhost-design §2.2）：可选包住 files/selfhost，runtime OTA 整包
        // 换 rootfs 时碰不到它；未开启时 bind 一个空目录无害
        File(files, "selfhost").mkdirs()
        return listOf(
            "-b", File(files, "workerd").absolutePath + ":/workerd",
            "-b", File(files, "sockets").absolutePath + ":/sockets",
            "-b", File(files, "state").absolutePath + ":/state",
            "-b", File(files, "media").absolutePath + ":/media",
            "-b", File(files, "selfhost").absolutePath + ":/opt/letoy-selfhost",
            "-b", ensureRootHome(ctx).absolutePath + ":/root",
        )
    }


    /**
     * proot 进程公共环境：loader 位置（打进 APK 后不在编译期默认路径）、临时目录、
     * libtalloc 等 assets 释放库。runOnce 与常驻 workerd 共用。
     */
    fun applyEnv(ctx: Context, pb: ProcessBuilder) {
        pb.environment()["PROOT_LOADER"] =
            File(ctx.applicationInfo.nativeLibraryDir, "libproot_loader.so").absolutePath
        pb.environment()["PROOT_TMP_DIR"] = ctx.cacheDir.absolutePath
        pb.environment()["LD_LIBRARY_PATH"] = ensureRuntimeLibs(ctx).absolutePath
    }

    fun missingHint(ctx: Context): String = when {
        !prootBinary(ctx).exists() -> "libproot.so missing in nativeLibraryDir"
        else -> "rootfs not imported: files/rootfs"
    }

    /**
     * 在 Ubuntu 里跑长命令（worker npm 安装用），逐行回调输出、可取消。
     * 返回进程退出码；-1=超时，-2=用户取消。调用方负责在后台线程调用。
     */
    fun runStream(ctx: Context, cmd: String, timeoutSec: Long,
                  cancelled: () -> Boolean = { false },
                  onLine: (String) -> Unit = {}): Int {
        val rootfs = rootfsDir(ctx)
        val pb = ProcessBuilder(
            listOf(
                prootBinary(ctx).absolutePath,
                "--link2symlink", "-0",
                "-r", rootfs.absolutePath,
                "-b", "/dev", "-b", "/proc", "-b", "/sys",
                "-b", ensureRootHome(ctx).absolutePath + ":/root",
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "TMPDIR=/tmp",
                "TERM=dumb",
                "LANG=C.UTF-8",
                "/bin/sh", "-c", cmd,
            )
        )
        applyEnv(ctx, pb)
        pb.redirectErrorStream(true)
        val p = pb.start()
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { line ->
                    onLine(line)
                }
            }
        }.apply { isDaemon = true; start() }
        val deadline = System.currentTimeMillis() + timeoutSec * 1000
        try {
            while (true) {
                if (p.waitFor(200, TimeUnit.MILLISECONDS)) return p.exitValue()
                if (cancelled()) {
                    p.destroyForcibly()
                    return -2
                }
                if (System.currentTimeMillis() >= deadline) {
                    p.destroyForcibly()
                    return -1
                }
            }
        } finally {
            reader.join(1000)
        }
    }

    /**
     * 在 Ubuntu 里跑一条命令，返回合并输出（stdout + stderr）。
     * 超时 [timeoutSec] 秒强杀。
     */
    fun runOnce(ctx: Context, cmd: String, timeoutSec: Long = 15): String {
        val rootfs = rootfsDir(ctx)
        val pb = ProcessBuilder(
            listOf(
                prootBinary(ctx).absolutePath,
                "--link2symlink", "-0",
                "-r", rootfs.absolutePath,
                "-b", "/dev", "-b", "/proc", "-b", "/sys",
                "-b", ensureRootHome(ctx).absolutePath + ":/root",
                "-w", "/root",
                // env -i：清掉 Android 外层环境（BOOTCLASSPATH 等），容器内保持干净
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
                "/bin/sh", "-c", cmd,
            )
        )
        // proot 自身的变量：loader 位置（打进 APK 后不在编译期默认路径）、临时目录、
        // 以及 libtalloc 等 assets 释放库
        applyEnv(ctx, pb)

        val p = pb.start()
        val out = StringBuilder()
        // 两个流都放独立线程读：命令能挂起不关 stdout（如 adb 客户端等 authorizing
        // 的 transport），主线程裸读会阻塞在 EOF 前，下面的超时强杀永远走不到
        val readers = listOf(p.inputStream, p.errorStream).map { stream ->
            Thread {
                runCatching {
                    stream.bufferedReader().forEachLine { line ->
                        synchronized(out) { out.append(line).append('\n') }
                    }
                }
            }.apply { isDaemon = true }.also { it.start() }
        }
        val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!done) {
            // 超时先强杀进程关管道，再 join 读线程，避免对活进程白等 4 秒
            p.destroyForcibly()
            synchronized(out) { out.append("(timeout after ${timeoutSec}s)") }
        }
        readers.forEach { it.join(2000) }
        synchronized(out) { return out.toString().trim() }
    }
}
