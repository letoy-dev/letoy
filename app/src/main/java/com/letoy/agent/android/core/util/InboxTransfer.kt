package com.letoy.agent.android.core.util

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import com.letoy.agent.android.runtime.ProotRuntime

/**
 * 手机 ⇄ 容器文件互通：/root/inbox 是统一落点。
 * App 侧路径 = files/roothome/inbox（ProotRuntime 把 roothome bind 到容器 /root），
 * agent 在容器里读 /root/inbox/<文件名>。导出走 MediaStore Downloads（API 29+，
 * 无需权限），API 26–28 没有 Downloads 集合，回退 SAF CREATE_DOCUMENT 由调用方接手。
 */
object InboxTransfer {

    /** 容器侧固定落点 /root/inbox（App 侧 files/roothome/inbox） */
    fun inboxDir(ctx: Context): File =
        File(ProotRuntime.ensureRootHome(ctx), "inbox").apply { mkdirs() }

    /**
     * 把 content uri 拷进 inbox。文件名取提供方 DISPLAY_NAME（取不到用时间戳），
     * 冲突自动加 -1/-2 序号。返回容器内路径（/root/inbox/xxx），失败抛异常。
     */
    fun importUri(ctx: Context, uri: Uri): String {
        val name = displayName(ctx, uri) ?: "file-${System.currentTimeMillis()}"
        val dest = uniqueDest(inboxDir(ctx), name)
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { input.copyTo(it) }
        } ?: throw IllegalStateException("provider refused to open $uri")
        return "/root/inbox/${dest.name}"
    }

    /** 列 /root 下可直接导出的文件（顶层 + inbox），导出选择器用 */
    fun exportableFiles(ctx: Context): List<File> {
        val home = ProotRuntime.ensureRootHome(ctx)
        val top = home.listFiles()?.filter { it.isFile } ?: emptyList()
        val inbox = inboxDir(ctx).listFiles()?.filter { it.isFile } ?: emptyList()
        return (inbox + top).sortedByDescending { it.lastModified() }
    }

    /** 导出结果：[Saved] 成功；[NeedSaf] 需调用方走 SAF 让用户选保存位置（API<29） */
    sealed class ExportResult {
        data class Saved(val displayName: String) : ExportResult()
        data class NeedSaf(val src: File) : ExportResult()
    }

    /**
     * 容器内路径（/root/…）→ 手机 Downloads。
     * [containerPath] 必须在 /root 下；API 29+ 直接写 MediaStore.Downloads，
     * 更早版本返回 [ExportResult.NeedSaf]（调用方 CREATE_DOCUMENT 后 [exportToStream]）。
     */
    fun export(ctx: Context, containerPath: String): ExportResult =
        exportFile(ctx, File(ProotRuntime.ensureRootHome(ctx),
            containerPath.removePrefix("/root/")))

    /** 按已解析的 App 侧文件导出（[exportableFiles] 出来的就是） */
    fun exportFile(ctx: Context, f: File): ExportResult {
        if (!f.isFile) throw IllegalStateException("no such file: ${f.name}")
        if (Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, f.name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeOf(f.name))
            }
            val uri = ctx.contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            ctx.contentResolver.openOutputStream(uri)?.use { out -> FileInputStream(f).use { it.copyTo(out) } }
                ?: throw IllegalStateException("MediaStore openOutputStream failed")
            return ExportResult.Saved(f.name)
        }
        return ExportResult.NeedSaf(f)
    }

    /** SAF 分支：用户选好位置后把源文件写过去（API 26–28） */
    fun exportToStream(src: File, uri: Uri, ctx: Context) {
        ctx.contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(src).use { it.copyTo(out) }
        } ?: throw IllegalStateException("SAF openOutputStream failed")
    }

    private fun displayName(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0)?.trim()?.takeIf { it.isNotBlank() } else null }
    }.getOrNull()?.takeLast(120)?.replace('/', '_')

    /** 同名不覆盖：name.txt → name-1.txt、name-2.txt…（保留扩展名） */
    private fun uniqueDest(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) {
            f = File(dir, "$base-$i$ext")
            if (!f.exists()) return f
            i++
        }
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "txt", "md", "log" -> "text/plain"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        "zip", "letoychat" -> "application/zip"
        "gz" -> "application/gzip"
        "tar" -> "application/x-tar"
        "json" -> "application/json"
        "csv" -> "text/csv"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }
}
