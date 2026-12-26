package com.letoy.agent.android.runtime.install

import android.content.Context
import com.letoy.agent.android.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.letoy.agent.android.runtime.ProotRuntime

/**
 * Worker 包管理：runtime 只留 Linux 底座，AI CLI 变成按需下载的 pack。
 *
 * 清单 workers.json 与 runtime 同目录；优先拉远端，失败先读已验证缓存，再回落 runtime 包内的
 * /etc/letoy/workers.json（老 runtime 没有就只剩远端）。
 * pack 解到 files/roothome/.local/share/letoy-workers/<id>/<version>/，再在
 * files/rootfs/opt/node/bin/<bin> 建软链（指向容器内 /root/... 的路径）。
 */
object WorkerPacks {

    /** 装/卸后 +1：UI 用它当 key 重新探测（Activity 回来时不会自动重跑 LaunchedEffect） */
    var revision by androidx.compose.runtime.mutableStateOf(0)
        private set

    data class Pack(
        val id: String,
        val label: String,
        val version: String,
        val url: String,
        val sha256: String,
        val bytes: Long,
        val bin: String,
        val requiresRuntime: String? = null,
        /** v2 清单：从 npm 官方源现装（主包+平台包），不再托管 tar.gz */
        val npm: NpmInstall? = null,
        /** 官方 tar 包校验（与 sha256 二选一，优先 sha512） */
        val sha512: String = "",
        /** tar 包内二进制的相对路径（agy 的官方包是根目录 antigravity） */
        val binPath: String? = null,
        /** 发布清单里的许可证/条款；agy 等第三方 CLI 安装前展示 */
        val license: String = "",
        val terms: String = "",
    )

    data class NpmInstall(val packageName: String, val version: String, val registry: String,
                          val fallbackRegistry: String? = null)

    /** builtin = 老 runtime 里自带的 CLI（不走 pack，也不能卸载） */
    data class Installed(
        val id: String,
        val version: String,
        val dir: File?,
        val builtin: Boolean,
        val pack: Pack? = null,
    )

    private const val PART_SUFFIX = ".part"
    /** 安装被用户取消时 install() 的返回值（UI 据此显示“已取消”而不是下载失败） */
    internal const val CANCELLED = "cancelled"
    private class CancelledException : Exception()
    /** 旧版本目录只在本次进程第一次 relink 时清：Activity 重建时聊天轮可能还在用旧版 */
    private var prunedThisProcess = false
    private val installInFlight = AtomicBoolean(false)

    /** 版本目录按数字段比较：2.0.10 > 2.0.9（字符串比较会反） */
    private fun compareVersion(a: String, b: String): Int {
        val pa = a.split(Regex("[^0-9]+")).mapNotNull { it.toLongOrNull() }
        val pb = b.split(Regex("[^0-9]+")).mapNotNull { it.toLongOrNull() }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0L }; val y = pb.getOrElse(i) { 0L }
            if (x != y) return x.compareTo(y)
        }
        return a.compareTo(b)
    }

    internal fun isValidVersionDir(dir: File): Boolean = isValidWorkerVersionDir(dir)

    internal fun newestValidVersionDir(dirs: Array<File>?): File? = newestValidWorkerVersionDir(dirs)

    /** 只保留最新版本目录。启动时（relink）清，不在安装后立刻删——安装时可能还有
     *  旧版 CLI 在跑，删它的磁盘文件会让正在进行的轮次读不到模块。 */
    private fun pruneOldVersions(idDir: File, current: File) {
        idDir.listFiles()?.filter { it.isDirectory && it.name != current.name }
            ?.forEach { runCatching { it.deleteRecursively() } }
    }

    fun root(ctx: Context): File =
        File(ProotRuntime.rootHomeDir(ctx), ".local/share/letoy-workers")

    /** 独立临时/staging 目录（与 letoy-workers 同文件系统支持原子 rename，但不被 installed()/relink() 扫到）。 */
    fun tmpRoot(ctx: Context): File =
        File(ProotRuntime.rootHomeDir(ctx), ".local/share/letoy-workers-tmp")

    fun cacheFile(ctx: Context): File = File(ctx.filesDir, "workers-cache.json")

    /** 清单地址：跟 runtime 下载源同目录（127.0.0.1:8889 换源时自动跟着走） */
    fun manifestUrl(ctx: Context): String {
        val base = RuntimeBootstrap.bundleUrl(ctx)
        return base.substringBeforeLast('/') + "/workers.json"
    }

    /** Only a complete, validated manifest can replace the last known good cache. */
    fun loadManifest(ctx: Context): List<Pack> {
        val cache = cacheFile(ctx)
        val bundled = File(ProotRuntime.rootfsDir(ctx), "etc/letoy/workers.json")
        return selectManifest(
            remote = fetchRemote(ctx),
            cache = cache,
            bundle = { bundled.readText() },
            assets = { ctx.assets.open("workers.json").bufferedReader().use { it.readText() } }
        )
    }

    internal fun selectManifest(remote: String?, cache: File, bundle: () -> String, assets: () -> String): List<Pack> {
        if (remote != null) {
            val valid = parse(remote)
            if (valid.isNotEmpty()) {
                runCatching {
                    val tmp = File.createTempFile("workers-", ".tmp", cache.parentFile)
                    try {
                        tmp.writeText(remote)
                        Files.move(tmp.toPath(), cache.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    } finally { tmp.delete() }
                }
                return valid
            }
        }
        for (load in listOf({ cache.readText() }, bundle, assets)) {
            val valid = runCatching { parse(load()) }.getOrNull()
            if (!valid.isNullOrEmpty()) return valid
        }
        return emptyList()
    }

    private fun fetchRemote(ctx: Context): String? = runCatching {
        val c = URL(manifestUrl(ctx)).openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 6000
        if (c.responseCode != 200) return null
        c.inputStream.bufferedReader().readText().takeIf { it.contains("\"workers\"") }
    }.getOrNull()

    /** 已知 Worker 的官方 npm 包：清单不能把 claude 指到任意包，避免清单被篡改后装任意代码 */
    private val NPM_PACKAGES = mapOf(
        "claude" to "@anthropic-ai/claude-code",
        "codex" to "@openai/codex",
        "dsh" to "@deepseek-ai/dsh",
    )
    private val NPM_REGISTRIES = setOf(
        "https://registry.npmjs.org",
        "https://registry.npmmirror.com",
    )

    private fun validPackage(s: String) = Regex("^@?[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9][A-Za-z0-9._-]*$|^[A-Za-z0-9][A-Za-z0-9._-]*$").matches(s)
    private fun validVersion(s: String) = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,80}$").matches(s)
    private fun validRegistry(s: String) = s in NPM_REGISTRIES
    private fun validSha512(s: String) = Regex("^[0-9a-f]{128}$").matches(s)
    private fun validBinPath(s: String) = Regex("^[A-Za-z0-9._/-]+$").matches(s) &&
        !s.startsWith("/") && !s.contains("..") && !s.endsWith("/")
    /** 非 npm 的官方 tar 只允许 agy 的 Google 官方存储；其他 legacy 源仍要求 https */
    private fun validTarUrl(id: String, url: String): Boolean = when (id) {
        "agy" -> url.startsWith("https://storage.googleapis.com/antigravity-public/antigravity-cli/") &&
            url.endsWith(".tar.gz")
        else -> url.startsWith("https://")
    }

    private fun parse(text: String): List<Pack> = runCatching {
        val root = JSONObject(text)
        if (root.optInt("schema", 1) !in 1..2) return emptyList()
        val arr = root.optJSONArray("workers") ?: return emptyList()
        val seen = mutableSetOf<String>()
        val out = ArrayList<Pack>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.optString("id")
            val instObj = o.optJSONObject("install")
            if (!seen.add(id) || !validVersion(id) || o.optString("bin", id) != id ||
                !validVersion(o.optString("version")) || id.contains("..") ||
                o.optString("version").contains("..")) return emptyList()
            if (instObj != null && instObj.optString("type") !in setOf("npm", "tar")) return emptyList()
            var npm: NpmInstall? = null
            var url = o.optString("url", "")
            var sha256 = o.optString("sha256", "").lowercase()
            var sha512 = o.optString("sha512", "").lowercase()
            var binPath = o.optString("binPath", "").takeIf { it.isNotBlank() }
            var bytes = o.optLong("bytes", 0L)
            if (instObj != null && instObj.optString("type") == "npm") {
                val pkg = instObj.optString("package")
                val ver = instObj.optString("version", o.optString("version", ""))
                val reg = instObj.optString("registry", "https://registry.npmjs.org").trimEnd('/')
                val fallback = instObj.optString("fallbackRegistry", "").trimEnd('/').takeIf { it.isNotBlank() }
                // 只允许已知 Worker 的官方包 + 白名单 registry；未知条目整条跳过
                if (ver != o.optString("version") || NPM_PACKAGES[id] != pkg || !validPackage(pkg) || !validVersion(ver) ||
                    !validRegistry(reg) || (fallback != null && !validRegistry(fallback))) continue
                npm = NpmInstall(pkg, ver, reg, fallback)
            } else if (instObj != null && instObj.optString("type") == "tar") {
                url = instObj.optString("url")
                sha256 = instObj.optString("sha256", sha256).lowercase()
                sha512 = instObj.optString("sha512", sha512).lowercase()
                binPath = instObj.optString("binPath", binPath ?: "").takeIf { it.isNotBlank() }
                bytes = instObj.optLong("bytes", bytes)
            }
            if (npm == null && url.isBlank()) continue // 既没有 npm 配方也没有 tar 包地址
            if (npm == null) {
                if (!validTarUrl(id, url)) continue
                if (id == "agy" && o.optString("bin", id) != "agy") continue
                if ("REPLACE_VERSION" in url || bytes < 0) continue
                if (sha256.isBlank() && sha512.isBlank()) continue
                if (sha256.isNotBlank() && (!Regex("[0-9a-f]{64}").matches(sha256) || sha256.all { it == '0' })) continue
                if (sha512.isNotBlank() && sha512.all { it == '0' }) continue
                if (sha512.isNotBlank() && !validSha512(sha512)) continue
                if (binPath != null && !validBinPath(binPath)) continue
            }
            out += Pack(
                id = id,
                label = o.optString("label", id),
                version = o.optString("version", npm?.version ?: ""),
                url = url,
                sha256 = sha256,
                bytes = bytes,
                bin = o.optString("bin", id),
                requiresRuntime = o.optString("requiresRuntime").takeIf { it.isNotBlank() },
                npm = npm,
                sha512 = sha512,
                binPath = binPath,
                license = o.optString("license", ""),
                terms = o.optString("terms", ""),
            )
        }
        if (out.size == arr.length()) out else emptyList()
    }.getOrDefault(emptyList())

    /** 已安装/内置的 worker，按 id 索引 */
    fun installed(ctx: Context): Map<String, Installed> {
        val out = LinkedHashMap<String, Installed>()
        val binDir = File(ProotRuntime.rootfsDir(ctx), "opt/node/bin")
        val rootDir = root(ctx)
        // 忽略以 '.' 开头的临时/隐藏目录，且必须存在非空的 bin/<exec> 才算完整安装
        val dirs = rootDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: emptyList()
        for (d in dirs) {
            val ver = newestValidWorkerVersionDir(d.listFiles(), d.name) ?: continue
            out[d.name] = Installed(d.name, ver.name, ver, builtin = false)
        }
        // 老 runtime 内置：bin 存在且不是指向 worker 目录的软链
        // 老式独立安装的 dsh（真目录）也算已安装
        val legacyDsh = File(ProotRuntime.rootHomeDir(ctx), ".local/share/letoy-dsh/bin/dsh")
        if (!out.containsKey("dsh") && legacyDsh.exists() &&
            !Files.isSymbolicLink(Paths.get(legacyDsh.absolutePath))) {
            out["dsh"] = Installed("dsh", "builtin", null, builtin = true)
        }
        // 手动或官方脚本装入容器的 agy（~/.local/bin/agy 或 /usr/local/bin/agy）
        val agyBins = listOf(
            File(ProotRuntime.rootHomeDir(ctx), ".local/bin/agy"),
            File(ProotRuntime.rootfsDir(ctx), "usr/local/bin/agy"),
        )
        if (!out.containsKey("agy") && agyBins.any { it.isFile && it.canExecute() }) {
            out["agy"] = Installed("agy", "builtin", null, builtin = true)
        }
        runCatching {
            binDir.listFiles()?.forEach { f ->
                val name = f.name
                if (out.containsKey(name)) return@forEach
                if (f.isDirectory) return@forEach
                val target = runCatching { Files.readSymbolicLink(Paths.get(f.absolutePath)).toString() }
                    .getOrNull()
                val fromPack = target?.contains("letoy-workers") == true
                if (!fromPack && (name == "claude" || name == "codex" || name == "dsh" || name == "agy")) {
                    out[name] = Installed(name, "builtin", null, builtin = true)
                }
            }
        }
        return out
    }

    /** 当前 runtime 版本串（用于 requiresRuntime 判断） */
    fun runtimeVersion(ctx: Context): String =
        runCatching {
            File(ProotRuntime.rootfsDir(ctx), "etc/letoy-release").readText().trim()
        }.getOrDefault("")

    fun install(ctx: Context, pack: Pack, onProgress: (done: Long, total: Long) -> Unit,
                cancelled: () -> Boolean = { false }, onLog: (String) -> Unit = {}): String? {
        // 进程内防重入（不用 @Synchronized 阻塞并发调用方）+ 文件锁
        if (!installInFlight.compareAndSet(false, true)) return ctx.getString(R.string.worker_err_busy)
        val dir = root(ctx).apply { mkdirs() }
        val lockFile = File(dir, ".install.lock")
        var raf: RandomAccessFile? = null
        var lock: java.nio.channels.FileLock? = null
        return try {
            raf = RandomAccessFile(lockFile, "rw")
            lock = raf.channel.lock()
            installLocked(ctx, pack, onProgress, cancelled, onLog)
        } catch (e: java.nio.channels.OverlappingFileLockException) {
            ctx.getString(R.string.worker_err_busy)
        } catch (e: Exception) {
            ctx.getString(R.string.worker_err_lock_fmt, "${e.javaClass.simpleName}: ${e.message ?: ""}")
        } finally {
            runCatching { lock?.release() }
            runCatching { raf?.close() }
            installInFlight.set(false)
        }
    }

    private fun installLocked(ctx: Context, pack: Pack, onProgress: (done: Long, total: Long) -> Unit,
                              cancelled: () -> Boolean, onLog: (String) -> Unit): String? {
        if (pack.id.isBlank() || pack.version.isBlank() || pack.bin.isBlank()
            || pack.id.any { it == '/' || it == '\\' } || pack.version.any { it == '/' || it == '\\' }
            || pack.bin.any { it == '/' || it == '\\' } || pack.id.contains("..")
            || pack.version.contains("..") || pack.bin.contains("..")) {
            return ctx.getString(R.string.worker_err_invalid_meta)
        }
        if (pack.npm != null) return installFromNpm(ctx, pack, onProgress, cancelled, onLog)
        if (pack.url.isNotBlank()) onLog(ctx.getString(R.string.worker_log_download_tar_fmt, pack.url.take(180)))
        val safeId = pack.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val safeVer = pack.version.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "unknown" }
        val dest = File(root(ctx), "${pack.id}/${pack.version}")
        // .part 带版本号：v1 的残包不会再被当成 v2 的前半段
        val part = File(ctx.filesDir, "worker-$safeId-$safeVer$PART_SUFFIX")
        val tmp = File(ctx.cacheDir, "worker-$safeId-$safeVer-unpack")
        // 取消/网络失败保留 .part 供续传；校验失败/成功才删（之后仍要能断点重试）
        var keepPart = true
        // 同 id 其它版本的残包没有复用价值，先清掉
        ctx.filesDir.listFiles()?.filter {
            it.isFile && it.name.startsWith("worker-$safeId-") && it.name.endsWith(PART_SUFFIX) && it.name != part.name
        }?.forEach { it.delete() }
        return try {
            dest.parentFile?.mkdirs()
            val url = URL(pack.url)
            val useSha512 = pack.sha512.isNotBlank()
            var code = 0
            var total = 0L
            var digest = MessageDigest.getInstance(if (useSha512) "SHA-512" else "SHA-256")
            var attempt = 0
            while (true) {
                if (cancelled()) {
                    keepPart = true
                    return CANCELLED
                }
                val c = url.openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 30000
                val resume = if (part.exists()) part.length() else 0L
                if (resume > 0) c.setRequestProperty("Range", "bytes=$resume-")
                code = c.responseCode
                // 残包比远端文件还长/版本换了：Range 越界变 416，删掉整包重下
                if (code == 416 && attempt == 0) {
                    attempt++
                    part.delete()
                    continue
                }
                if (code != 200 && code != 206) return "HTTP $code"
                total = if (code == 206) resume + c.contentLengthLong else c.contentLengthLong
                digest = MessageDigest.getInstance(if (useSha512) "SHA-512" else "SHA-256")
                if (code == 206 && part.exists()) {
                    FileInputStream(part).use { fi ->
                        val b = ByteArray(1 shl 16)
                        while (true) { val n = fi.read(b); if (n < 0) break; digest.update(b, 0, n) }
                    }
                }
                FileOutputStream(part, code == 206).use { out ->
                    c.inputStream.use { input ->
                        val b = ByteArray(1 shl 16)
                        var done = if (code == 206) resume else 0L
                        while (true) {
                            if (cancelled()) throw CancelledException()
                            val n = input.read(b)
                            if (n < 0) break
                            out.write(b, 0, n)
                            digest.update(b, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
                break
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            val expected = if (useSha512) pack.sha512 else pack.sha256
            if (expected.isBlank()) return ctx.getString(R.string.worker_err_no_checksum)
            if (!sha.equals(expected, ignoreCase = true)) {
                part.delete()
                keepPart = false
                return ctx.getString(if (useSha512) R.string.worker_err_sha512 else R.string.worker_err_sha256)
            }
            if (pack.bytes > 0 && part.length() != pack.bytes) {
                part.delete()
                keepPart = false
                return ctx.getString(R.string.worker_err_size_mismatch)
            }
            if (cancelled()) {
                keepPart = true
                return CANCELLED
            }
            tmp.deleteRecursively()
            tmp.mkdirs()
            val p = ProcessBuilder("/system/bin/tar", "-xzf", part.absolutePath, "-C", tmp.absolutePath)
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            if (p.waitFor() != 0) return ctx.getString(R.string.worker_err_extract_fmt, out.take(200))
            val entry = pack.binPath ?: "bin/${pack.bin}"
            val packedBin = File(tmp, entry)
            if (!packedBin.isFile) return ctx.getString(R.string.worker_err_missing_entry_fmt, entry)
            // 先在同文件系统 staging 目录完整组装并设权限，最后原子 rename 到 dest，避免中途被杀留半成品
            val staging = File(tmpRoot(ctx), ".stage-${pack.id}-${pack.version}")
            staging.deleteRecursively()
            staging.mkdirs()
            try {
                if (pack.binPath != null) {
                    val target = File(staging, "bin/${pack.bin}").apply { parentFile?.mkdirs() }
                    if (!packedBin.renameTo(target)) packedBin.copyTo(target, overwrite = true)
                    target.setExecutable(true)
                } else {
                    staging.deleteRecursively()
                    if (!tmp.renameTo(staging)) {
                        tmp.copyRecursively(staging, overwrite = true)
                        tmp.deleteRecursively()
                    }
                    File(staging, "bin/${pack.bin}").takeIf { it.isFile }?.setExecutable(true)
                }
                dest.parentFile?.mkdirs()
                dest.deleteRecursively()
                if (!staging.renameTo(dest)) {
                    staging.copyRecursively(dest, overwrite = true)
                    File(dest, "bin/${pack.bin}").takeIf { it.isFile }?.setExecutable(true)
                }
            } finally {
                staging.deleteRecursively()
            }
            link(ctx, pack)
            part.delete()
            keepPart = false
            revision += 1
            null
        } catch (e: CancelledException) {
            keepPart = true
            CANCELLED
        } catch (e: Exception) {
            // 网络/解压类失败保留残包，重试可续传；校验类失败上面已经删过
            ctx.getString(R.string.worker_err_download_fmt, "${e.javaClass.simpleName}: ${e.message ?: ""}")
        } finally {
            if (!keepPart) part.delete()
            tmp.deleteRecursively()
        }
    }

    /** npm 包在 registry 上的 tarball 路径（scoped 包去掉 scope 作为文件名前缀） */
    private fun tarballUrl(registry: String, pkg: String, version: String): String {
        val base = pkg.substringAfter('/')
        return "$registry/$pkg/-/$base-$version.tgz"
    }

    /** 用 Range 拉 1KB 真实探测 registry 的 tarball；官方源在部分网络下会一直吊着 */
    private fun probeRegistry(registry: String, npm: NpmInstall): Boolean = runCatching {
        val c = URL(tarballUrl(registry, npm.packageName, npm.version)).openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.connectTimeout = 1500
        c.readTimeout = 2500
        c.setRequestProperty("Range", "bytes=0-1023")
        try {
            if (c.responseCode !in 200..299) return@runCatching false
            c.inputStream.use { it.read(ByteArray(1024)) }
            true
        } finally { c.disconnect() }
    }.getOrDefault(false)

    /** 并发探测主源/镜像，谁先真的返回包体就用谁；都不行再按原顺序回退 */
    private fun pickRegistry(npm: NpmInstall): String? {
        val candidates = listOfNotNull(npm.registry, npm.fallbackRegistry).distinct()
        if (candidates.size == 1) return candidates.first()
        val pool = Executors.newFixedThreadPool(candidates.size) { r -> Thread(r).apply { isDaemon = true } }
        return try {
            val ec = ExecutorCompletionService<Pair<String, Boolean>>(pool)
            candidates.forEach { reg -> ec.submit { reg to probeRegistry(reg, npm) } }
            repeat(candidates.size) {
                val f = ec.poll(4, TimeUnit.SECONDS) ?: return@repeat
                val (reg, ok) = f.get()
                if (ok) return reg
            }
            null
        } finally { pool.shutdownNow() }
    }

    /**
     * v2：用户设备直接从 npm registry 安装官方包（主包 + optional 平台包），
     * 不在 letoy 侧托管/转发任何二进制。Claude/Codex 取平台包里的独立二进制，
     * dsh 保留 node_modules 并生成 wrapper。
     */
    private fun installFromNpm(ctx: Context, pack: Pack, onProgress: (done: Long, total: Long) -> Unit,
                               cancelled: () -> Boolean, onLog: (String) -> Unit): String? {
        val npm = pack.npm ?: return ctx.getString(R.string.worker_err_no_npm)
        // 安装入口再做一次白名单校验：Pack 可能不是走 parse() 来的
        if (NPM_PACKAGES[pack.id] != npm.packageName || !validPackage(npm.packageName) ||
            !validVersion(npm.version) || !validRegistry(npm.registry) ||
            pack.version != npm.version) return ctx.getString(R.string.worker_err_invalid_meta)
        val safeId = pack.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val safeVer = pack.version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = File(root(ctx), "${pack.id}/${pack.version}")
        // npm 临时目录移出 letoy-workers/ 到平级目录，杜绝 installed()/relink() 误把 .tmp-* 当成已安装 Worker
        val tmpBase = tmpRoot(ctx).apply { mkdirs() }
        val tmp = File(tmpBase, ".tmp-$safeId-$safeVer-npm")
        val guestTmp = "/root/.local/share/letoy-workers-tmp/.tmp-$safeId-$safeVer-npm"
        val logTail = ArrayDeque<String>(8)
        val doneMarker = File(tmp, ".npm-done")
        val resumeNpm = doneMarker.isFile && File(tmp, "node_modules").isDirectory
        if (!resumeNpm) {
            tmp.deleteRecursively()
            tmp.mkdirs()
        }
        var monitor: Thread? = null
        // 接下来收尾阶段会通过 rename/move 把 tmp 里的文件挪进 staging；一旦开始破坏性移动，
        // 必须清掉 .npm-done 并在 finally 清理 tmp，避免中途失败留下残缺目录卡死 resumeNpm。
        var tmpMutated = false
        return try {
            onLog(ctx.getString(R.string.worker_log_prepare_fmt, pack.label, pack.version))
            if (resumeNpm) onLog(ctx.getString(R.string.worker_log_resume_npm))
            val total = pack.bytes.coerceAtLeast(1L)
            onProgress(0, total)
            // npm 非 TTY 下没有字节进度；直接监控临时目录大小，让进度条真的动起来
            monitor = Thread {
                val startedAt = System.currentTimeMillis()
                var nextLogSec = 5L
                while (true) {
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                    val done = runCatching { dirSize(tmp) }.getOrDefault(0L).coerceAtMost(total)
                    onProgress(done, total)
                    val elapsed = (System.currentTimeMillis() - startedAt) / 1000
                    if (elapsed >= nextLogSec) {
                        if (done > 1_000_000) onLog(ctx.getString(R.string.worker_log_npm_progress_fmt, fmtBytes(done), fmtBytes(total), elapsed))
                        else onLog(ctx.getString(R.string.worker_log_npm_resolve_fmt, elapsed))
                        nextLogSec = elapsed + 5
                    }
                }
            }.apply { isDaemon = true; name = "worker-npm-progress"; start() }
            val pkg = "${npm.packageName}@${npm.version}"
            fun runNpm(registry: String, hardTimeoutSec: Int, fetchTimeoutMs: Int, retries: Int): Int {
                val timeout = if (hardTimeoutSec > 0) "/usr/bin/timeout -k 5 $hardTimeoutSec " else ""
                val cmd = timeout + "/opt/node/bin/npm install '$pkg'" +
                    " --prefix '$guestTmp'" +
                    " --ignore-scripts --omit=dev --no-audit --no-fund --package-lock=false" +
                    " --fetch-retries=$retries --fetch-timeout=$fetchTimeoutMs" +
                    " --registry='$registry'"
                onLog(ctx.getString(R.string.worker_log_npm_start_fmt, pkg, registry))
                val rc = ProotRuntime.runStream(ctx, cmd, 15 * 60, cancelled) { line ->
                    if (line.isNotBlank()) {
                        val clean = line.trim().take(220)
                        logTail.addLast(clean)
                        while (logTail.size > 8) logTail.removeFirst()
                        onLog(clean)
                    }
                }
                onLog(ctx.getString(R.string.worker_log_npm_exit_fmt, rc))
                return rc
            }
            if (!resumeNpm) {
                // 先并发探测两个源（最多各 2.5 秒，谁先真正返回包体用谁），
                // 避免官方源连不上时让用户盯着“正在连接 npm 源”干等 20 秒
                onLog(ctx.getString(R.string.worker_log_probe_fmt, listOfNotNull(npm.registry, npm.fallbackRegistry).joinToString(" / ")))
                val picked = pickRegistry(npm)
                if (picked != null) onLog(ctx.getString(R.string.worker_log_use_reg_fmt, picked))
                val ordered = if (picked != null)
                    listOf(picked) + listOfNotNull(npm.registry, npm.fallbackRegistry).filter { it != picked }
                else listOfNotNull(npm.registry, npm.fallbackRegistry).distinct()
                var code = -1
                for ((i, reg) in ordered.withIndex()) {
                    if (cancelled()) return CANCELLED
                    // 源已由 pickRegistry 2.5s 探测过，不再给官方源设 20 秒强杀硬上限（268~348MB 大包 20 秒装不完）
                    code = runNpm(reg, 0, if (i == 0) 30_000 else 60_000, if (i == 0) 0 else 1)
                    if (code == 0 || code == -2) break
                    logTail.addLast(ctx.getString(R.string.worker_log_reg_fail_fmt, reg, code))
                }
                if (code == -2 || cancelled()) { onLog(ctx.getString(R.string.worker_log_cancelled)); return CANCELLED }
                if (code == -1) { val m = ctx.getString(R.string.worker_err_timeout); onLog(m); return m }
                if (code != 0) {
                    val msg = ctx.getString(R.string.worker_err_npm_failed_fmt, code, logTail.joinToString(" | ").take(300))
                    onLog(msg)
                    return msg
                }
                onLog(ctx.getString(R.string.worker_log_npm_done))
                doneMarker.writeText("ok")
            }
            // npm 已完成，别让监控线程在收尾/rename 时把进度刷回 0
            monitor?.interrupt()
            val nm = File(tmp, "node_modules")
            var codexPackageRoot: File? = null
            val binary = when (pack.id) {
                "claude" -> File(nm, "@anthropic-ai/claude-code-linux-arm64/claude")
                    .takeIf { it.isFile }
                "codex" -> {
                    val exact = File(nm, "@openai/codex-linux-arm64/vendor/aarch64-unknown-linux-musl/bin/codex")
                    val found = exact.takeIf { it.isFile }
                        ?: nm.walkTopDown().firstOrNull { it.isFile && it.name == "codex" && it.length() > 10_000_000 }
                    codexPackageRoot = found?.parentFile?.parentFile
                    found
                }
                else -> null
            }
            if (pack.id != "dsh" && (binary == null || !binary.isFile)) {
                val msg = ctx.getString(R.string.worker_err_missing_binary_fmt, pack.id)
                onLog(msg)
                return msg
            }
            if (pack.id == "codex" &&
                codexPackageRoot?.let { File(it, "bin/codex-code-mode-host").isFile } != true) {
                val msg = ctx.getString(R.string.worker_err_missing_binary_fmt, "codex-code-mode-host")
                onLog(msg)
                return msg
            }
            onLog(ctx.getString(R.string.worker_log_linking))
            val staging = File(tmpBase, ".stage-$safeId-$safeVer")
            staging.deleteRecursively()
            staging.mkdirs()
            try {
                tmpMutated = true
                doneMarker.delete()
                if (pack.id == "dsh") {
                    staging.deleteRecursively()
                    if (!tmp.renameTo(staging)) {
                        tmp.copyRecursively(staging, overwrite = true)
                        tmp.deleteRecursively()
                    }
                    val binDir = File(staging, "bin").apply { mkdirs() }
                    File(binDir, "dsh").writeText(
                        "#!/bin/sh\nexec /opt/node/bin/node \"/root/.local/share/letoy-workers/dsh/${pack.version}/node_modules/@deepseek-ai/dsh/lib/bin.js\" \"\$@\"\n")
                    File(binDir, "dsh").setExecutable(true)
                    copyLicenses(File(staging, "node_modules"), staging)
                } else if (pack.id == "codex") {
                    // Codex CLI 不是单个二进制：bin/codex 及其同目录的 codex-code-mode-host、
                    // codex-package.json、codex-path/rg、codex-resources/bwrap 都是命令/工具模式
                    // 启动依赖。保留官方包里的相对布局，只跳过体积大且用不到的 voice 资源。
                    val root = codexPackageRoot!!
                    copyTree(File(root, "bin"), File(staging, "bin"), move = true)
                    File(staging, "bin/codex").takeIf { it.isFile }?.setExecutable(true)
                    File(staging, "bin/codex-code-mode-host").takeIf { it.isFile }?.setExecutable(true)
                    File(root, "codex-package.json").takeIf { it.isFile }?.let {
                        copyTree(it, File(staging, "codex-package.json"), move = true)
                    }
                    copyTree(File(root, "codex-resources"), File(staging, "codex-resources"),
                        skipDirs = setOf("voice"), move = true)
                    copyTree(File(root, "codex-path"), File(staging, "codex-path"), move = true)
                    copyLicenses(nm, staging)
                } else {
                    val binDir = File(staging, "bin").apply { mkdirs() }
                    val target = File(binDir, pack.bin)
                    // 同文件系统优先 rename（268/348MB 的复制在后台进程被杀时很容易留半截）
                    if (!binary!!.renameTo(target)) binary.copyTo(target, overwrite = true)
                    target.setExecutable(true)
                    copyLicenses(nm, staging)
                }
                dest.parentFile?.mkdirs()
                dest.deleteRecursively()
                if (!staging.renameTo(dest)) {
                    staging.copyRecursively(dest, overwrite = true)
                    File(dest, "bin/${pack.bin}").takeIf { it.isFile }?.setExecutable(true)
                }
                if (pack.id == "codex") {
                    listOf("bin/codex", "bin/codex-code-mode-host", "codex-resources/bwrap", "codex-path/rg")
                        .forEach { File(dest, it).takeIf { f -> f.isFile }?.setExecutable(true) }
                }
            } finally {
                staging.deleteRecursively()
            }
            link(ctx, pack)
            revision += 1
            onLog(ctx.getString(R.string.worker_log_done_fmt, pack.label, pack.version))
            null
        } catch (e: Exception) {
            val msg = ctx.getString(R.string.worker_err_install_fmt, "${e.javaClass.simpleName}: ${e.message ?: ""}")
            onLog(msg)
            msg
        } finally {
            monitor?.interrupt()
            // npm 已完成并写入 .npm-done 且尚未开始破坏性移走文件时保留 tmp，让下次重试可走 resumeNpm 断点收尾；
            // 一旦已破坏性移走文件或目标目录已完整，立即清理 tmp 避免残留半成品。
            if (tmpMutated || !doneMarker.isFile || isValidWorkerVersionDir(dest, pack.id)) tmp.deleteRecursively()
        }
    }

    private fun dirSize(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun fmtBytes(n: Long): String = when {
        n >= 1_000_000_000 -> "%.1f GB".format(java.util.Locale.US, n / 1_000_000_000.0)
        n >= 1_000_000 -> "%.0f MB".format(java.util.Locale.US, n / 1_000_000.0)
        n >= 1_000 -> "%.0f KB".format(java.util.Locale.US, n / 1_000.0)
        else -> "$n B"
    }

    /** 递归复制/移动目录（保留可执行位）；skipDirs 只在目录层按名字跳过（如 Codex 的 voice）。 */
    private fun copyTree(src: File, dest: File, skipDirs: Set<String> = emptySet(), move: Boolean = false) {
        if (!src.exists()) return
        if (src.isDirectory) {
            dest.mkdirs()
            src.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name in skipDirs) return@forEach
                copyTree(child, File(dest, child.name), skipDirs, move)
            }
            return
        }
        if (!src.isFile) return
        val executable = src.canExecute()
        dest.parentFile?.mkdirs()
        dest.delete()
        if (!(move && src.renameTo(dest))) src.copyTo(dest, overwrite = true)
        if (executable) dest.setExecutable(true)
    }

    /** 把官方包里自带的 LICENSE/NOTICE 留在安装目录，用户后续能查 */
    private fun copyLicenses(nm: File, dest: File) {
        val out = File(dest, "LICENSES").apply { mkdirs() }
        if (!nm.isDirectory) return
        runCatching {
            nm.walkTopDown().filter { it.isFile && (
                it.name.startsWith("LICENSE", ignoreCase = true) ||
                    it.name.startsWith("NOTICE", ignoreCase = true)) }
                .take(30).forEach { f ->
                    val target = File(out, f.name)
                    if (!target.exists()) f.copyTo(target, overwrite = false)
                }
        }
    }

    /** 在 rootfs 的 /opt/node/bin 里建单个二进制软链（指向容器内路径） */
    private fun linkBin(ctx: Context, id: String, version: String, binName: String) {
        val binDir = File(ProotRuntime.rootfsDir(ctx), "opt/node/bin").apply { mkdirs() }
        val linkFile = File(binDir, binName)
        if (linkFile.exists() && !Files.isSymbolicLink(Paths.get(linkFile.absolutePath))) {
            // 内置文件：不覆盖（老 runtime 的 builtin 优先）
            return
        }
        linkFile.delete()
        runCatching {
            Files.createSymbolicLink(
                Paths.get(linkFile.absolutePath),
                Paths.get("/root/.local/share/letoy-workers/$id/$version/bin/$binName"),
            )
            linkFile.setExecutable(true)
        }
    }

    /** 将版本目录 bin/ 下所有可执行文件软链到 /opt/node/bin（install 与 relink 共用同一口径） */
    private fun linkVersionDir(ctx: Context, id: String, version: String, verDir: File, fallbackBin: String? = null) {
        val bins = File(verDir, "bin").listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
        val names = if (bins.isNotEmpty()) bins else listOfNotNull(fallbackBin)
        names.forEach { binName -> runCatching { linkBin(ctx, id, version, binName) } }
        // dsh 的 adapter 认老路径 ~/.local/share/letoy-dsh/bin/dsh：用软链把它指到 pack
        if (id == "dsh") linkDshLegacy(ctx, version)
    }

    /** 在 rootfs 的 /opt/node/bin 里建软链（指向容器内路径） */
    private fun link(ctx: Context, pack: Pack) {
        linkVersionDir(ctx, pack.id, pack.version, File(root(ctx), "${pack.id}/${pack.version}"), fallbackBin = pack.bin)
    }

    /** dsh 老路径兼容：~/.local/share/letoy-dsh → letoy-workers/dsh/<ver>（已有真目录就不动） */
    private fun linkDshLegacy(ctx: Context, version: String) {
        runCatching {
            val legacy = File(ProotRuntime.rootHomeDir(ctx), ".local/share/letoy-dsh")
            val lp = Paths.get(legacy.absolutePath)
            when {
                Files.isSymbolicLink(lp) -> Files.delete(lp)
                legacy.exists() -> return // 旧的独立安装：保持原样
            }
            legacy.parentFile?.mkdirs()
            Files.createSymbolicLink(lp, Paths.get("/root/.local/share/letoy-workers/dsh/$version"))
        }
    }

    /** 清掉指向某 Worker 旧安装目录的软链（目录失效/被判定为不完整时） */
    private fun removePackLinks(ctx: Context, id: String) {
        val binDir = File(ProotRuntime.rootfsDir(ctx), "opt/node/bin")
        binDir.listFiles()?.forEach { f ->
            val target = runCatching { Files.readSymbolicLink(Paths.get(f.absolutePath)).toString() }
                .getOrNull() ?: return@forEach
            if (target.contains("/letoy-workers/$id/")) f.delete()
        }
    }

    /** runtime OTA 换 rootfs 后幂等重建所有软链 */
    fun relink(ctx: Context) {
        val prune = !prunedThisProcess
        prunedThisProcess = true
        val rootDir = root(ctx)
        rootDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { d ->
            val ver = newestValidWorkerVersionDir(d.listFiles(), d.name)
            if (ver == null) {
                // 旧安装缺伴生文件（如 Codex 缺 codex-code-mode-host）：别再挂旧软链，
                // 让 Worker 回到未安装态，用户/安装向导可重新装完整包。
                removePackLinks(ctx, d.name)
                return@forEach
            }
            if (prune) pruneOldVersions(d, ver)
            linkVersionDir(ctx, d.name, ver.name, ver)
        }
    }

    fun uninstall(ctx: Context, id: String) {
        root(ctx).listFiles()?.filter { it.name == id }?.forEach { it.deleteRecursively() }
        val legacy = File(ProotRuntime.rootHomeDir(ctx), ".local/share/letoy-dsh")
        if (Files.isSymbolicLink(Paths.get(legacy.absolutePath))) {
            val t = runCatching { Files.readSymbolicLink(Paths.get(legacy.absolutePath)).toString() }.getOrNull()
            if (t?.contains("/letoy-workers/$id/") == true) runCatching { Files.delete(Paths.get(legacy.absolutePath)) }
        }
        removePackLinks(ctx, id)
        // 等磁盘删除与清软链全部完成后再切主线程通知 Compose 刷新，避免抽屉/聊天页读到未删完的旧文件
        android.os.Handler(android.os.Looper.getMainLooper()).post { revision += 1 }
    }
}

/** 版本目录按数字段比较：2.0.10 > 2.0.9 */
internal fun compareWorkerVersion(a: String, b: String): Int {
    val pa = a.split(Regex("[^0-9]+")).mapNotNull { it.toLongOrNull() }
    val pb = b.split(Regex("[^0-9]+")).mapNotNull { it.toLongOrNull() }
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val x = pa.getOrElse(i) { 0L }; val y = pb.getOrElse(i) { 0L }
        if (x != y) return x.compareTo(y)
    }
    return a.compareTo(b)
}

/** 版本目录完整性：一般 Worker 要求 bin/ 下有非空可执行文件；
 *  Codex 还必须有同目录的 codex-code-mode-host（命令/工具模式依赖，缺了工具执行全报错）。
 *  workerId 缺省从父目录名推断。 */
internal fun isValidWorkerVersionDir(dir: File, workerId: String = dir.parentFile?.name.orEmpty()): Boolean {
    if (!dir.isDirectory || dir.name.startsWith(".")) return false
    val binDir = File(dir, "bin")
    if (!binDir.isDirectory) return false
    if (workerId == "codex") {
        return listOf("codex", "codex-code-mode-host").all { name ->
            val f = File(binDir, name)
            f.isFile && f.length() > 0L
        }
    }
    return binDir.listFiles()?.any { it.isFile && it.length() > 0L } == true
}

internal fun newestValidWorkerVersionDir(dirs: Array<File>?,
    workerId: String = dirs?.firstOrNull()?.parentFile?.name.orEmpty()): File? =
    dirs?.filter { isValidWorkerVersionDir(it, workerId) }
        ?.maxWithOrNull(Comparator { a, b -> compareWorkerVersion(a.name, b.name) })
