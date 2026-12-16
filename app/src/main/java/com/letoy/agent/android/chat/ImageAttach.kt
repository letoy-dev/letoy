package com.letoy.agent.android.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

/** 聊天图片（0.23）：相册选图压到限边 JPEG 落 files/media；气泡缩略图共用解码。 */
internal object ImageAttach {
    /** Anthropic 图片口径：长边不超 1568 最稳（再大模型端也会压，白占传输） */
    private const val MAX_EDGE = 1568

    /** 选图 → 限边 JPEG（EXIF 转正）写 [out]；失败抛异常（调用方 Toast）。 */
    fun toJpeg(context: Context, uri: Uri, out: File) {
        val resolver = context.contentResolver
        // inJustDecodeBounds=true 时 decodeStream 按官方语义返回 null 并
        // 把尺寸填进 Options——拿返回值判断成败会把所有合法图都判成 "cannot open
        // image"。成败只看输入流是否存在 + 尺寸是否有效。
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val stream = resolver.openInputStream(uri) ?: throw IllegalStateException("cannot open image")
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalStateException("not an image")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE) sample *= 2
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalStateException("decode failed")
        var bmp = decoded
        val scale = MAX_EDGE.toFloat() / maxOf(decoded.width, decoded.height)
        if (scale < 1f) { // 先缩再转：旋转 90/270 宽高互换，缩完再转省内存
            bmp = Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1),
                (decoded.height * scale).toInt().coerceAtLeast(1), true)
            if (bmp !== decoded) decoded.recycle()
        }
        val degrees = resolver.openInputStream(uri)?.use {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
        if (degrees != 0f) {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height,
                Matrix().apply { postRotate(degrees) }, true)
            if (rotated !== bmp) bmp.recycle()
            bmp = rotated
        }
        try {
            FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        } finally {
            bmp.recycle()
        }
    }

    /** 气泡缩略图：两段解码限内存；读不到（文件已清理）返回 null，气泡只显示文字。 */
    fun decodeSampled(path: String, maxEdge: Int): Bitmap? {
        // bounds-only 解码返回 null 是正常行为（同 toJpeg），
        // 失败判定只看 outWidth<=0（文件不存在/损坏时解码失败尺寸保持默认）。
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(path, bounds) }
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        return runCatching {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    // 缩略图 LRU：列表条目滚出视野再滚回来不必重新解码（720px 采样在主线程做
    // 会卡帧）。只缓存引用不做 recycle——淘汰时若仍在屏上，组合还持着它，
    // 交给 GC 最安全。
    private val thumbCache = object : LinkedHashMap<String, Bitmap>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean = size > 12
    }

    /** 解码（带缓存）：IO 线程调用——调用方用 LaunchedEffect/Dispatchers.IO 包。 */
    @Synchronized
    fun decodeCached(path: String): Bitmap? =
        thumbCache[path] ?: decodeSampled(path, 720)?.also { thumbCache[path] = it }

    // ───────── 收图（0.38）：回复里引用的图片 → 宿主可读文件 ─────────

    /** 回复里认作图片的扩展名（大小写不敏感） */
    private val IMAGE_EXT = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

    fun looksLikeImage(path: String): Boolean =
        path.substringBefore('?').substringAfterLast('.', "").lowercase() in IMAGE_EXT

    /**
     * agent 在 proot 里写的路径（guest 视角）换算成 App 能读的宿主文件。
     * 与 ProotRuntime.guestBinds 同一张表：/root、/media、/state、/workerd、
     * /opt/letoy-selfhost 是 bind 进去的宿主目录，其余落在 rootfs 下；`~/` 即 /root。
     * 只认绝对路径（相对路径不知道 agent 的 cwd，宁可不显示）。文件不存在返回 null。
     */
    fun resolveGuest(ctx: Context, raw: String): File? {
        var p = raw.trim().removePrefix("file://")
        if (p.startsWith("~/")) p = "/root/" + p.removePrefix("~/")
        if (!p.startsWith("/") || p.contains("/../")) return null
        val files = ctx.filesDir
        val binds = listOf(
            "/root" to File(files, "roothome"),
            "/media" to File(files, "media"),
            "/state" to File(files, "state"),
            "/workerd" to File(files, "workerd"),
            "/opt/letoy-selfhost" to File(files, "selfhost"),
        )
        val hit = binds.firstOrNull { (g, _) -> p == g || p.startsWith("$g/") }
        val f = if (hit != null) File(hit.second, p.removePrefix(hit.first).trimStart('/'))
            else if (p.startsWith("/sdcard/") || p.startsWith("/storage/")) File(p) // 共享存储原路径
            else File(File(files, "rootfs"), p.trimStart('/'))
        return f.takeIf { it.isFile && it.canRead() }
    }

    /** 网图下载到缓存（同 URL 只下一次）；超 20MB / 非图片 / 网络失败返回 null。IO 线程调用。 */
    fun fetchRemote(ctx: Context, url: String): File? {
        val dir = File(ctx.cacheDir, "chatimg").apply { mkdirs() }
        val name = java.security.MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
        // 带上扩展名：存到「下载」时 MediaStore 按扩展名定类型（无扩展名会被当成未知文件）
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase().takeIf { it in IMAGE_EXT } ?: "jpg"
        val out = File(dir, "$name.$ext")
        if (out.isFile && out.length() > 0) return out
        return runCatching {
            val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 20_000; instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                if (conn.contentType?.startsWith("text/") == true) return@runCatching null // 网页/报错页不当图
                val tmp = File(dir, "$name.part")
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { o ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > 20L * 1024 * 1024) { tmp.delete(); return@runCatching null }
                            o.write(buf, 0, n)
                        }
                    }
                }
                tmp.renameTo(out)
                out.takeIf { it.isFile }
            } finally { conn.disconnect() }
        }.getOrNull()
    }

    /** 回复里的图片引用 → 本地文件：http(s) 下载缓存，其余按 guest 路径换算。IO 线程调用。 */
    fun resolveRef(ctx: Context, src: String): File? =
        if (src.startsWith("http://") || src.startsWith("https://")) fetchRemote(ctx, src)
        else resolveGuest(ctx, src)

    /** 看大图「分享」：拷一份到 cache/share（FileProvider 只暴露这一处；源图可能在
     *  files/media、网图缓存或 rootfs 里），系统分享面板发给别的 App。上一次的副本
     *  顺手清掉，不攒。类型按文件头嗅探（网图缓存名不带扩展名）。主线程调也行（单张图）。 */
    fun share(ctx: Context, path: String) {
        val src = File(path)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.absolutePath, bounds)
        val mime = bounds.outMimeType?.takeIf { it.startsWith("image/") } ?: "image/*"
        val ext = when (mime) {
            "image/jpeg" -> "jpg"; "image/png" -> "png"; "image/webp" -> "webp"; "image/gif" -> "gif"
            else -> src.extension.ifBlank { "img" }
        }
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val name = src.nameWithoutExtension.ifBlank { "image" }.take(60) + "." + ext
        val dst = File(dir, name)
        src.copyTo(dst, overwrite = true)
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", dst)
        val send = android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(name, uri) // 部分接收方只认 clipData 授权
        val chooser = android.content.Intent.createChooser(send, null)
        if (ctx !is android.app.Activity) chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(chooser)
    }
}
