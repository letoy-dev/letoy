package com.letoy.agent.android.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.worker.ProviderRow
import com.letoy.agent.android.LetoyApp
import com.letoy.agent.android.R
import com.letoy.agent.android.worker.RuntimeMeta
import com.letoy.agent.android.core.notify.ChatNotify
import com.letoy.agent.android.worker.WorkerAuth
import com.letoy.agent.android.worker.WorkerInfo
import com.letoy.agent.android.worker.parseProviders
import com.letoy.agent.android.worker.parseWorkers
import com.letoy.agent.android.core.prefs.WorkerPrefs
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.runtime.RuntimeState
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.UdsException
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** 相册选图（可多选）：后台按顺序压到限边 JPEG 落 files/media，逐张追加到待发
 *  （失败的那张 Toast、不挂，其余照挂）。超出剩余名额的不压，提示一次上限。 */
internal fun ChatState.attachImages(uris: List<android.net.Uri>) {
    if (uris.isEmpty()) return
    val take = uris.take(attachRoom)
    if (take.size < uris.size) Toast.makeText(context, getString(R.string.attach_limit_fmt, MAX_IMAGES),
        Toast.LENGTH_SHORT).show()
    if (take.isEmpty()) return
    val owner = currentSessionId // 压缩窗口内切了会话，图挂回原会话草稿
    bumpAttaching(owner, take.size) // 压缩窗口内发送钮不可点，消息不会先走、图变孤儿
    Thread {
        for (uri in take) {
            var out: File? = null
            try {
                val f = newMediaFile().also { out = it }
                ImageAttach.toJpeg(context, uri, f)
                main.post { deliverPendingImage(owner, f.absolutePath) }
            } catch (e: Throwable) { // 含 OOM：漏接一张计数就减不掉，发送钮一直灰
                out?.delete() // 压坏的半截文件不留在 media 里
                val e2 = getString(R.string.image_failed_fmt, e.message ?: e.javaClass.simpleName)
                main.post { Toast.makeText(context, e2, Toast.LENGTH_SHORT).show(); bumpAttaching(owner, -1) }
            }
        }
    }.start()
}

internal fun ChatState.attachImage(uri: android.net.Uri) = attachImages(listOf(uri))

/** 同一毫秒连压几张不撞名（文件名就是 guest 路径，撞了后一张会覆盖前一张） */
internal fun ChatState.newMediaFile(): File {
    val dir = mediaDir()
    var t = System.currentTimeMillis()
    while (true) {
        val f = File(dir, "img-$t.jpg")
        if (f.createNewFile()) return f
        t++
    }
}

/** 相机这次要写的临时文件。原来固定叫 capture.jpg：连拍两张时
 *  第二张会盖掉第一张正在被压缩线程读的文件，或者第一张线程 `src.delete()` 把
 *  第二张删了——表现为「拍两张只挂上一张」或图是坏的。每次换名就没这问题。 */
internal fun ChatState.newCaptureFile(): File {
    val dir = mediaDir()
    // 上一次拍照被放弃/进程被杀遗留的文件：新拍一张就作废，别让它一直占 media
    pendingCapture?.let { runCatching { it.delete() } }
    pendingCapture = null
    prefs.edit().remove(captureKey).apply()
    // 顺手清掉以前留下的空壳（用户取消拍照时 FileProvider 已建了 0 字节文件）
    runCatching {
        dir.listFiles { f -> f.name.startsWith("capture") && f.length() == 0L }
            ?.forEach { it.delete() }
    }
    val f = File(dir, "capture-${System.currentTimeMillis()}.jpg")
    pendingCapture = f
    prefs.edit().putString(captureKey, f.absolutePath).apply()
    return f
}

/** 相机取消/失败：删掉刚建的文件并清偏好，别把无效路径留到下次启动。 */
internal fun ChatState.cancelCapture() {
    val f = pendingCapture ?: prefs.getString(captureKey, null)?.let { File(it) }
    pendingCapture = null
    prefs.edit().remove(captureKey).apply()
    runCatching { f?.delete() }
}

/** 拍照回调：压成待发图，源文件随手删（相机经 FileProvider 直写这里）。 */
internal fun ChatState.attachCapture() {
    // 进程被杀后 pendingCapture 只在偏好里：内存丢了也要能从 captureKey 找回来
    val src = pendingCapture ?: prefs.getString(captureKey, null)?.let { File(it) }
        ?: File(mediaDir(), "capture.jpg")
    pendingCapture = null
    prefs.edit().remove(captureKey).apply()
    if (attachRoom == 0) {
        src.delete()
        Toast.makeText(context, getString(R.string.attach_limit_fmt, MAX_IMAGES), Toast.LENGTH_SHORT).show()
        return
    }
    val owner = currentSessionId
    bumpAttaching(owner, 1)
    Thread {
        var out: File? = null
        try {
            val f = newMediaFile().also { out = it }
            ImageAttach.toJpeg(context, android.net.Uri.fromFile(src), f)
            main.post { deliverPendingImage(owner, f.absolutePath) }
        } catch (e: Throwable) {
            out?.delete()
            val e2 = getString(R.string.image_failed_fmt, e.message ?: e.javaClass.simpleName)
            main.post { Toast.makeText(context, e2, Toast.LENGTH_SHORT).show(); bumpAttaching(owner, -1) }
        } finally {
            runCatching { src.delete() } // 成功/失败都不留相机临时文件
        }
    }.start()
}

/** 压缩完成回主线程：还在原会话 → 追加到待发；已切走 → 追加进原会话草稿，切回再见。
 *  原来是「换图删旧」，第二张进来把第一张顶掉。名额已满（草稿那边另挂了图）的这张删掉不挂。 */
internal fun ChatState.deliverPendingImage(owner: String?, path: String) {
    bumpAttaching(owner, -1)
    if (owner == currentSessionId) {
        if (pendingImages.size >= MAX_IMAGES) File(path).delete()
        else pendingImages = pendingImages + path
    } else {
        val key = owner ?: ""
        val (text, list) = drafts[key] ?: ("" to emptyList())
        if (list.size >= MAX_IMAGES) File(path).delete()
        else drafts[key] = text to (list + path)
    }
}

/** 移除一张待发图（缩略图右上角小叉） */
internal fun ChatState.removePendingImage(path: String) {
    if (path !in pendingImages) return
    File(path).delete()
    pendingImages = pendingImages - path
}

internal fun ChatState.clearPendingImages() {
    pendingImages.forEach { File(it).delete() }
    pendingImages = emptyList()
}

/** 仅清空待发图列表引用但不删磁盘文件（悬浮窗向主聊天页交接草稿时用）。 */
internal fun ChatState.detachAllPendingImagesWithoutDelete() {
    pendingImages = emptyList()
}

/** 系统分享进来的预填路径：冷启动尚未加载会话时先暂存，避免被首次自动 selectSession 清空；
 *  热启动若输入框已有内容则换行追加，不再静默丢弃。 */
internal fun ChatState.applyPrefill(text: String) {
    val clean = text.trim()
    if (clean.isEmpty()) return
    if (initialLoad && currentSessionId == null) {
        pendingPrefill = listOfNotNull(pendingPrefill, clean).joinToString("\n")
        return
    }
    input = if (input.isBlank()) clean else input.trimEnd() + "\n" + clean
}

/** 悬浮框开一个预填好的新对话（docs/edge-float.md）：系统分享进来的文字/图片、面板「操作手机」。
 *  新对话原有的草稿让位给分享内容；[images] 走和相册选图同一条压缩路径（content:// 或 file://）。 */
internal fun ChatState.startDraft(text: String, images: List<android.net.Uri>, phone: Boolean) {
    newSession()
    // 清理新对话草稿槽，避免删图后 drafts[""] 残留悬空文件路径
    drafts.remove("")
    input = text
    phoneMode = phone
    clearPendingImages()
    attachImages(images)
}

/** 悬浮框点击「在 letoy 中打开」无缝交接草稿（文字、待发图、操作手机态）到主聊天页。 */
internal fun ChatState.adoptFloatingDraft(who: String, text: String, images: List<String>, phone: Boolean, sessionId: String?) {
    if (who.isNotBlank() && who != worker && (workers.isEmpty() || workers.any { it.id == who })) {
        saveWorker(who)
        worker = who
        sessions = emptyList()
        displayedSessionId = null
        messages.clear()
        viewEpoch++
        reloadConfig()
    }
    if (!sessionId.isNullOrBlank()) {
        openSession(who, sessionId)
        if (text.isNotBlank() || images.isNotEmpty()) {
            val cur = drafts[sessionId]
            val mergedText = if (cur == null || cur.first.isBlank()) text
            else if (text.isBlank()) cur.first else cur.first.trimEnd() + "\n" + text
            val mergedImgs = ((cur?.second ?: emptyList()) + images).distinct().take(MAX_IMAGES)
            drafts[sessionId] = mergedText to mergedImgs
            if (currentSessionId == sessionId) {
                input = mergedText
                pendingImages = mergedImgs
            }
        }
        if (phone) phoneMode = true
    } else {
        newSession()
        input = text
        pendingImages = images.filter { File(it).exists() }.take(MAX_IMAGES)
        phoneMode = phone
        reloadSessions(loadSelected = false)
    }
}

internal fun ChatState.mediaDir() = File(context.filesDir, "media").apply { mkdirs() }

/** 当前输入落草稿（主线程调用）：空草稿不占位。 */
internal fun ChatState.saveDraft() {
    val key = currentSessionId ?: ""
    if (input.isBlank() && pendingImages.isEmpty()) drafts.remove(key)
    else drafts[key] = input to pendingImages
}


