package com.letoy.agent.android.runtime.install

import android.content.Context
import android.os.StatFs
import com.letoy.agent.android.BuildConfig
import com.letoy.agent.android.R
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.RuntimeState

/**
 * rootfs 首启安装：下载 runtime bundle → sha256 校验 → toybox tar 解压 →
 * 原子换上 files/rootfs。bundle 由 runtime/make-runtime-bundle.sh 产出（ubuntu-base
 * + node + openssh + 基础工具），发布到 letoy-dev/letoy-runtime Releases。
 *
 * 支持按序试源与断点续传，sha256 与主源一致才放行；files/runtime-url.txt 可完全覆盖下载源
 * （单源自定义，用于调试或自建镜像）。
 *
 * 失败原因分类进 [lastErrKind]（安装页按类给提示与建议），文案走双语 strings 资源。
 */
object RuntimeBootstrap {

    /** .dev 测试包首启直连本机 8889 的调试源；正式包直连 GitHub Releases */
    private val IS_DEV = BuildConfig.APPLICATION_ID.endsWith(".dev")
    private val DEFAULT_URL =
        if (IS_DEV) "http://127.0.0.1:8889/letoy-runtime.tar.gz"
        else "https://github.com/letoy-dev/letoy-runtime/releases/latest/download/letoy-runtime.tar.gz"
    /** 暂仅支持 GitHub 直连；后续如需默认镜像前缀可在此追加 */
    private val MIRROR_PREFIXES = emptyList<String>()
    private const val PART_NAME = "runtime.tar.gz.part"

    /** 安装失败分类（SetupPage 据此给人话原因与建议） */
    enum class ErrKind { NO_SPACE, NETWORK, CHECKSUM, EXTRACT, BUNDLE, UNKNOWN }

    /** 最近一次 install 失败的分类；成功不清空（错误页重进仍可读） */
    @Volatile var lastErrKind: ErrKind = ErrKind.UNKNOWN

    /** 安装进度（向导）：pct -1 = 不确定（解压阶段无总量可算） */
    data class InstallProgress(val phase: Phase, val pct: Int, val done: Long, val total: Long) {
        enum class Phase { DOWNLOAD, EXTRACT }

        /** 旧式单行进度（state.txt / 主页状态沿用），无内容时空串 */
        fun line(): String = when (phase) {
            Phase.DOWNLOAD ->
                if (total > 0) "$pct% (${done shr 20}/${total shr 20}MB)" else "${done shr 20}MB"
            Phase.EXTRACT -> ""
        }
    }

    fun urlOverrideFile(ctx: Context): File = File(ctx.filesDir, "runtime-url.txt")

    /** files/runtime-url.txt 首行可完全覆盖下载源（调试/自建镜像，单源不回退） */
    private fun urlOverride(ctx: Context): String? =
        urlOverrideFile(ctx).takeIf { it.exists() }
            ?.readLines()?.firstOrNull { it.isNotBlank() }?.trim()

    /** 候选源全表：镜像在前、GitHub 直连殿后；override 时只含 override 一项 */
    fun bundleUrls(ctx: Context): List<String> {
        urlOverride(ctx)?.let { return listOf(it) }
        if (IS_DEV) return listOf(DEFAULT_URL) // 本机测试源不走 ghproxy
        return MIRROR_PREFIXES.map { it + DEFAULT_URL } + DEFAULT_URL
    }

    /** 远端包体大小（HEAD，失败返回 -1）；欢迎页用来显示「下载约 XX MB」 */
    fun remoteSize(ctx: Context): Long = runCatching {
        val c = URL(bundleUrl(ctx)).openConnection() as HttpURLConnection
        c.requestMethod = "HEAD"
        c.connectTimeout = 3000
        c.readTimeout = 3000
        if (c.responseCode in 200..299) c.contentLengthLong else -1L
    }.getOrDefault(-1L)

    /** 兼容旧调用（RuntimeUpdate.checkLatest 等）：候选源里取第一个 */
    fun bundleUrl(ctx: Context): String = bundleUrls(ctx).first()

    /** 进度回调（null=进入无进度阶段），失败原因写进返回值（null=成功） */
    fun install(ctx: Context, onProgress: (InstallProgress?) -> Unit): String? =
        install(ctx, onProgress, beforeSwap = null)

    /** 带换盘前回调的重载（OTA 用于下载解压全完成后再停服，避免下载期间整套服务离线），返回非空串则中止换盘。 */
    fun install(
        ctx: Context,
        onProgress: (InstallProgress?) -> Unit,
        beforeSwap: (() -> String?)?,
    ): String? {
        val part = File(ctx.filesDir, PART_NAME)
        try {
            // 0) 余量先查：先清理上次解压失败可能残留的 rootfs.new，避免把 3~4GB 剩余空间的设备永久卡死在 NO_SPACE
            File(ctx.filesDir, "rootfs.new").deleteRecursively()
            val freeGb = StatFs(ctx.filesDir.absolutePath).availableBytes / (1024.0 * 1024 * 1024)
            if (freeGb < 3.0) {
                lastErrKind = ErrKind.NO_SPACE
                return ctx.getString(R.string.runtime_err_no_space_fmt, "%.1f".format(freeGb))
            }

            // 1) 下载（按序试源；断点续传跨源共用；sha 不符=该源污染，删 part 换源）
            onProgress(InstallProgress(InstallProgress.Phase.DOWNLOAD, 0, 0, 0))
            val urls = bundleUrls(ctx)
            var gotSha: String? = null
            var lastNetErr = ctx.getString(R.string.runtime_err_sha_fmt, urls.first())
            for (url in urls) {
                try {
                    val expectSha = fetchSha(url)
                    if (expectSha == null) {
                        lastErrKind = ErrKind.NETWORK
                        lastNetErr = ctx.getString(R.string.runtime_err_sha_fmt, url)
                    } else {
                        // 解压/骨架/换名失败会留下完整 .part；重试先复算 sha，
                        // 匹配就直接复用，别再发 Range=全长 把自己顶成 416。
                        if (part.length() > 0 && fileSha(part) == expectSha) {
                            gotSha = expectSha
                            break
                        }
                        gotSha = download(url, part, onProgress = { pct, done, total ->
                            onProgress(InstallProgress(InstallProgress.Phase.DOWNLOAD, pct, done, total))
                        })
                        if (gotSha != expectSha) {
                            val actualSha = gotSha.orEmpty()
                            gotSha = null
                            part.delete() // 内容不符：续传缓存作废，换源整包重下
                            lastErrKind = ErrKind.CHECKSUM
                            lastNetErr = ctx.getString(R.string.runtime_err_sha_mismatch_fmt,
                                expectSha.take(12), actualSha.take(12))
                        } else break // 校验通过，此源内容可信
                    }
                } catch (e: IOException) {
                    gotSha = null
                    lastErrKind = ErrKind.NETWORK
                    lastNetErr = ctx.getString(R.string.runtime_err_network_fmt,
                        "${e.javaClass.simpleName}: ${e.message ?: ""}")
                } catch (e: IllegalStateException) {
                    gotSha = null
                    lastErrKind = ErrKind.NETWORK
                    lastNetErr = ctx.getString(R.string.runtime_err_network_fmt, e.message ?: "HTTP error")
                }
                // 还有下一个源：给用户一句可见的「换源」反馈（下载行 detail 带出）
                if (urls.indexOf(url) < urls.lastIndex) {
                    val next = urls[urls.indexOf(url) + 1]
                    RuntimeState.detail = ctx.getString(R.string.runtime_mirror_switch_fmt, hostOf(next))
                }
            }
            if (gotSha == null) return lastNetErr

            // 2) 解压到 rootfs.new，校验骨架后原子换名（tar 无总量：不确定进度）
            onProgress(InstallProgress(InstallProgress.Phase.EXTRACT, -1, 0, 0))
            RuntimeState.detail = ctx.getString(R.string.runtime_extracting)
            val dest = File(ctx.filesDir, "rootfs.new")
            dest.deleteRecursively()
            dest.mkdirs()
            val tar = ProcessBuilder("/system/bin/tar", "-xzf", part.absolutePath, "-C", dest.absolutePath)
                .redirectErrorStream(true).start()
            val out = tar.inputStream.bufferedReader().readText()
            if (tar.waitFor() != 0) {
                dest.deleteRecursively()
                lastErrKind = ErrKind.EXTRACT
                return ctx.getString(R.string.runtime_err_extract_fmt, out.take(300))
            }

            // 3) bundle 骨架自检：这几个文件缺了说明包坏了
            listOf("bin/sh", "usr/bin/dpkg", "usr/sbin/sshd", "opt/node/bin/node").forEach {
                if (!File(dest, it).exists()) {
                    dest.deleteRecursively()
                    lastErrKind = ErrKind.BUNDLE
                    return ctx.getString(R.string.runtime_err_bundle_missing_fmt, it)
                }
            }

            // 4) 换上 rootfs：旧版先换名保留成 rootfs.old（不再直接删），
            //    新版验证通过后由更新流程删；换名失败旧版还原，无米下锅时如实说明
            beforeSwap?.invoke()?.let { abortReason ->
                dest.deleteRecursively()
                return abortReason
            }
            val rootfs = ProotRuntime.rootfsDir(ctx)
            if (rootfs.exists()) {
                val backup = File(ctx.filesDir, "rootfs.old")
                backup.deleteRecursively()
                if (!rootfs.renameTo(backup)) {
                    lastErrKind = ErrKind.UNKNOWN
                    return ctx.getString(R.string.runtime_err_rename_fmt, "rootfs→rootfs.old")
                }
                if (!dest.renameTo(rootfs)) {
                    lastErrKind = ErrKind.UNKNOWN
                    return ctx.getString(
                        if (backup.renameTo(rootfs)) R.string.runtime_err_rename_fmt_plain_restored
                        else R.string.runtime_err_rename_fmt_keep_old,
                    )
                }
            } else if (!dest.renameTo(rootfs)) {
                lastErrKind = ErrKind.UNKNOWN
                return ctx.getString(R.string.runtime_err_rename_fmt, "rootfs.new→rootfs")
            }
            part.delete()

            val release = File(ProotRuntime.rootfsDir(ctx), "etc/letoy-release")
            val ver = if (release.exists()) release.readText().trim() else "?"
            File(ctx.filesDir, "runtime-version.txt").writeText("$ver\n$urls\n")
            return null
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            lastErrKind = ErrKind.UNKNOWN
            return ctx.getString(R.string.runtime_err_exception_fmt,
                e.javaClass.simpleName, e.message ?: "")
        }
    }

    private fun hostOf(url: String): String =
        runCatching { URL(url).host }.getOrNull() ?: url.take(30)

    /** 下载 .sha256 边车文件，取第一行前 64 位十六进制 */
    private fun fetchSha(url: String): String? = runCatching {
        val c = URL("$url.sha256").openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        if (c.responseCode != 200) return null
        Regex("[0-9a-f]{64}").find(c.inputStream.bufferedReader().readText())?.value
    }.getOrNull()

    private fun fileSha(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val b = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(b)
                if (n < 0) break
                digest.update(b, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /** 返回实际 sha256；[onProgress] 收 (pct, done, total)（total<0=未知） */
    private fun download(url: String, part: File, retry416: Boolean = true,
        onProgress: (Int, Long, Long) -> Unit): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 20000
            c.readTimeout = 60000
            val resumeFrom = if (part.exists()) part.length() else 0L
            if (resumeFrom > 0) c.setRequestProperty("Range", "bytes=$resumeFrom-")
            val total: Long
            val appending: Boolean
            when (c.responseCode) {
                206 -> {
                    appending = true
                    // 206 走 chunked（contentLengthLong < 0）时总长未知，避免算出 resumeFrom - 1 必报断流
                    val cl = c.contentLengthLong
                    total = if (cl >= 0L) resumeFrom + cl else -1L
                }
                200 -> { appending = false; total = c.contentLengthLong }
                416 -> {
                    // 残包比远端文件还长/换了源：删掉从 0 重下一次；再 416 就认输
                    c.disconnect()
                    part.delete()
                    if (resumeFrom > 0 && retry416) {
                        return download(url, part, retry416 = false, onProgress = onProgress)
                    }
                    throw IllegalStateException("HTTP 416")
                }
                else -> throw IllegalStateException("HTTP ${c.responseCode}")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            if (appending) { // 已下部分先喂摘要
                FileInputStream(part).use { buf ->
                    ByteArray(1 shl 16).let { b ->
                        while (true) { val n = buf.read(b); if (n < 0) break; digest.update(b, 0, n) }
                    }
                }
            }
            c.inputStream.use { input ->
                FileOutputStream(part, appending).use { out ->
                    val b = ByteArray(1 shl 16)
                    var done = if (appending) resumeFrom else 0L
                    var lastPct = if (total > 0) (done * 100 / total).toInt().coerceAtMost(100) else 0
                    var lastReportMs = android.os.SystemClock.elapsedRealtime()
                    // 刚连上即上报一次基线（含断点续传起点），避免上层把已下体积算进瞬时网速
                    onProgress(lastPct, done, total)
                    while (true) {
                        val n = input.read(b)
                        if (n < 0) break
                        out.write(b, 0, n)
                        digest.update(b, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt().coerceAtMost(100) else 0
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (pct != lastPct || now - lastReportMs >= 250L) {
                            lastPct = pct
                            lastReportMs = now
                            onProgress(pct, done, total)
                        }
                    }
                    if (total > 0 && done != total) throw IllegalStateException("truncated stream: $done/$total")
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            c.disconnect()
        }
    }
}
