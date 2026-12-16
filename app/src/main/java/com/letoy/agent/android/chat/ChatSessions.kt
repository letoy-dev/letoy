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

/** 后台拉某 Worker的全量会话（服务端已分页，limit/offset 循环到
 *  total 拉完；上限 500 防极端库把 UI 撑爆）。调用方须在后台线程。 */
internal fun ChatState.fetchSessions(who: String): List<SessionRow> {
    val sock = WorkerDaemon.socketFile(context)
    val out = ArrayList<SessionRow>()
    var offset = 0
    while (offset < 500) {
        val raw = UdsClient.get(sock, "/sessions?worker=$who&limit=100&offset=$offset")
        val arr = JSONObject(raw).optJSONArray("sessions") ?: JSONArray()
        val total = JSONObject(raw).optInt("total", -1)
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val id = s.optString("id")
            if (id.isNotBlank()) out.add(SessionRow(id, s.optString("title"), s.optLong("updatedMs"),
                s.optString("cwd").takeIf { it.isNotBlank() }))
        }
        offset += arr.length()
        if (arr.length() == 0 || (total >= 0 && offset >= total)) break
    }
    return out
}

/** 终端 TUI / 别的客户端写库后的静默同步：拉会话列表，当前会话 updatedMs 比
 *  上次铺历史时新就原位重铺（不清屏不抢滚动）；TUI 新建的会话顺带进抽屉。
 *  stamp 只在这里比对；推进在 selectSession 和 reloadSessions(stampSession=…)
 *  （自己这轮答完补推进）——普通 reloadSessions 不动它，否则抽屉自己的
 *  3 秒轮询会把变更吞掉。 */
internal fun ChatState.syncFromTerminal() {
    val who = worker
    Thread {
        try {
            val rows = fetchSessions(who)
            main.post {
                if (worker != who || busy) return@post
                sessions = rows
                val id = currentSessionId ?: return@post
                when {
                    // 不在列表≠被删——分页列表可能只是排到页外；
                    // GET 详情 404 才认定被别的客户端删了，网络错误不动。
                    rows.none { it.id == id } -> confirmSessionGone(id)
                    // stamp 只跟同一会话比；当前会话的历史还没成功
                    // 铺过（失败/切换中）也要重铺，自愈不受旧会话基准压制。
                    id != syncedFor -> selectSession(id, silent = true)
                    rows.first { it.id == id }.updatedMs > syncedStamp -> selectSession(id, silent = true)
                }
            }
        } catch (e: Exception) {
            log("error", "sync: ${e.message ?: e.javaClass.simpleName}")
        }
    }.start()
}

/** 当前会话从列表消失后向服务端求证：404 → 真删了，开新会话；
 *  请求失败/其它状态 → 保守不动（分页排到页外或瞬时抖动都不该丢用户会话）。 */
internal fun ChatState.confirmSessionGone(id: String) {
    Thread {
        val gone = try {
            UdsClient.get(WorkerDaemon.socketFile(context), "/sessions/$id")
            false // 还在：只是掉出了列表页
        } catch (e: Exception) {
            (e.message ?: "").contains(" 404 ")
        }
        main.post { if (gone && currentSessionId == id && !busy) newSession() }
    }.start()
}


/** 流式中也允许切走/新建——流式回调按 historyRequest 代际自守，不写别人的视图。
 *  draftCwd 有意不清（协议 12 §4.4）：连着在同一项目里开新会话是最常见场景。 */
internal fun ChatState.newSession() {
    initialLoad = false
    historyRequest++
    viewEpoch++
    saveDraft()
    currentSessionId = null
    displayedSessionId = null
    draftModules = null
    recomputeBusy() // 视图换了：busy 跟着新会话重算（旧会话的轮还在跑，但不再挡这里）
    syncedFor = null
    syncedStamp = -1
    loadingHistory = false
    historyMasked = false
    val d = drafts[""] ?: ("" to emptyList())
    input = d.first
    pendingImages = d.second
    messages.clear()
    followBottom = true
}

/** 列表刷新不重铺当前消息，避免抽屉轮询覆盖正在流式更新的回复。
 *  [stampSession]：自己这轮刚写完库，把 syncedStamp 推到服务端现值——
 *  pollHealth 的静默同步就不会在 2 秒后把列表原位重铺一遍（无谓地换掉全部
 *  消息对象，打断长按选字）。只在会话仍是当前会话时推进，中途切走的不动。 */
internal fun ChatState.reloadSessions(loadSelected: Boolean, stampSession: String? = null) {
    if (!RuntimeService.isRunning()) return
    val who = worker
    val request = historyRequest
    Thread {
        try {
            val rows = fetchSessions(who) // 服务端已分页，这里拉全量
            main.post {
                if (worker != who) return@post
                sessions = rows
                if (stampSession != null && stampSession == currentSessionId) {
                    rows.firstOrNull { it.id == stampSession }?.let {
                        syncedFor = stampSession
                        if (it.updatedMs > syncedStamp) syncedStamp = it.updatedMs
                    }
                }
                if (loadSelected && !busy && request == historyRequest) {
                    initialLoad = false
                    val target = rows.firstOrNull { it.id == initialPick } ?: rows.firstOrNull()
                    if (target != null) {
                        selectSession(target.id)
                    } else {
                        // 空列表无需切会话：立刻把冷启动暂存的分享预填放进输入框
                        pendingPrefill?.let { pf ->
                            pendingPrefill = null
                            input = if (input.isBlank()) pf else input.trimEnd() + "\n" + pf
                        }
                    }
                }
            }
        } catch (e: Exception) {
            log("error", "sessions: ${e.message ?: e.javaClass.simpleName}")
        }
    }.start()
}

/** 当前会话已被看到（App 在前台且正停在它上面）：撤掉它的「回复完成」通知。
 *  ChatPage 回前台时、selectSession 铺完历史时调。 */
internal fun ChatState.markSeen() {
    val id = currentSessionId ?: return
    if (LetoyApp.visible) runCatching { ChatNotify.cancel(context, id) }
}

/** 点通知直达会话：Worker 不同先切过去（同 switchWorker 落偏好，回前台的
 *  syncFromPrefs 不会再切回来），再打开那个会话。 */
internal fun ChatState.openSession(who: String?, id: String) {
    if (!alive) {
        // 冷启动点通知直达时 workerd 可能尚未就绪：暂存目标，待首次健康探活就绪后自动打开
        pendingOpen = who to id
        initialLoad = false
        return
    }
    pendingOpen = null
    if (who != null && who != worker && (workers.isEmpty() || workers.any { it.id == who })) {
        saveWorker(who)
        worker = who
        sessions = emptyList()
        // 跨 Worker 切换时清空旧 Worker 的 displayedSessionId/messages，防止目标会话失败回退把旧会话挂进新 Worker
        displayedSessionId = null
        messages.clear()
        viewEpoch++
        reloadConfig()
    }
    initialLoad = false
    if (currentSessionId != id || messages.isEmpty()) selectSession(id) else markSeen()
    reloadSessions(loadSelected = false)
}

/** 常驻订阅 /events（进程级，断了 2 秒后重连）：别的客户端发起的轮实时跟看。
 *  ChatState 是进程单例，构造时启动一次。 */
internal fun ChatState.watchEvents() {
    Thread {
        while (true) {
            try {
                if (RuntimeService.isRunning()) {
                    UdsClient.streamLines(WorkerDaemon.socketFile(context), "/events", onLine = { line ->
                        val j = runCatching { JSONObject(line) }.getOrNull() ?: return@streamLines
                        main.post { onEvent(j) }
                    })
                }
            } catch (_: Exception) {}
            // 断流（workerd 重启/超时）：hello 快照之外错过的终态，重连后由 hello 裁决
            try { Thread.sleep(2000) } catch (_: InterruptedException) { return@Thread }
        }
    }.apply { isDaemon = true; name = "letoy-events" }.start()
}

/** 自己发的轮：已登记（老会话发送时就带 sid），或同 Worker 新会话还在等 start
 *  （那时还不知道 sid，保守当成自己的，宁可这一轮退回轮询也不画两个气泡） */
internal fun ChatState.isOwnRound(sid: String, who: String) =
    runs.values.any { it.sid == sid || (it.sid == null && it.pendingWorker == who) }

internal fun ChatState.onEvent(j: JSONObject) {
    val type = j.optString("type")
    // 余量（协议 14）：进程级一份，只由主聊天页这份转给 QuotaHub（悬浮框那份不重复判提醒）
    if (type == "quota.changed") { if (!floating) com.letoy.agent.android.quota.QuotaHub.onEvent(context, j); return }
    if (type == "hello") {
        if (!floating) com.letoy.agent.android.quota.QuotaHub.refresh(context)
        val live = HashMap<String, JSONObject>()
        j.optJSONArray("inflight")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                o.optString("session").takeIf { it.isNotBlank() }?.let { live[it] = o }
            }
        }
        // 断线期间已结束的跟看：收尾对账
        for (sid in follows.keys.toList()) if (sid !in live) endFollow(sid, null)
        for ((sid, o) in live) {
            if (sid in follows || runs.values.any { it.sid == sid }) continue
            val b = beginFollow(sid, null)
            o.optJSONArray("steps")?.let { arr ->
                for (i in 0 until arr.length()) Step.parse(arr.optJSONObject(i))?.let(b::upsertStep)
            }
            o.optString("text").takeIf { it.isNotEmpty() }?.let { updateReply(b, it) }
        }
        return
    }
    val sid = j.optString("session").takeIf { it.isNotBlank() } ?: return
    when (type) {
        "chat.start" -> if (sid !in follows && !isOwnRound(sid, j.optString("worker"))) {
            beginFollow(sid, j.optJSONObject("runtime"))
        }
        "chat.step" -> follows[sid]?.let { b -> Step.parse(j.optJSONObject("step"))?.let(b::upsertStep) }
        // 归一化全量正文：走 80ms 节流避免跨端跟看长回复时 O(n²) 主线程重解析掉帧
        "chat.text" -> follows[sid]?.let { b ->
            j.optString("text").takeIf { it.isNotBlank() || b.text.isEmpty() }?.let { t ->
                val th = followThrottles.getOrPut(sid) {
                    TextThrottle(main, 80L) { text ->
                        if (follows[sid] === b) updateReply(b, text)
                    }
                }
                th.push(t)
            }
        }
        "chat.status" -> follows[sid]?.let { b ->
            b.status = workerStatus(j.optString("worker"), j.optString("phase"), j.optLong("elapsedMs"))
        }
        "chat.done" -> endFollow(sid, "ok")
        "chat.stopped" -> endFollow(sid, "stopped")
        "chat.error" -> endFollow(sid, "error")
    }
}

/** 开一个跟看气泡。正看着这个会话：先挂上，再静默重铺一次把那边刚发的用户消息带出来
 *  （气泡在 liveReplies 里，重铺后自动挂回末尾）。 */
internal fun ChatState.beginFollow(sid: String, runtime: JSONObject?): ChatMessage {
    val b = ChatMessage(nextMsgId++, false, System.currentTimeMillis(), "")
    b.typing = true
    RuntimeMeta.parse(runtime)?.let { b.meta = it }
    follows[sid] = b
    liveReplies[sid] = b
    recomputeBusy()
    if (sid == currentSessionId) {
        messages.add(b)
        if (!loadingHistory) selectSession(sid, silent = true)
    }
    return b
}

/** 跟看的轮到终态（或 hello 裁决已结束，[kind]=null）：收掉转圈；正看着就从库里
 *  静默重铺（正文/耗时/错误分段以落库为准），没在看的记未读点。 */
internal fun ChatState.endFollow(sid: String, kind: String?) {
    followThrottles.remove(sid)?.flush()
    val b = follows.remove(sid) ?: return
    if (liveReplies[sid] === b) liveReplies.remove(sid)
    b.typing = false
    if (kind != null) b.outcome = kind
    recomputeBusy()
    if (sid == currentSessionId) selectSession(sid, silent = true)
    if (!viewing(sid)) markUnread(sid) // 悬浮框停在这里但关着 = 没人看到
    reloadSessions(loadSelected = false)
}

/** silent=true 是静默同步来的（终端 TUI 写过库）：不清屏不抢滚动，原子换内容。
 *  显式切换也不先清屏——数据到了在 post 里原子换（先 clear 会闪一下「还没有对话」空态）。
 *  历史没回来前 loadingHistory=true禁止发送；基准 syncedFor 清空
 *  失败重铺不再受旧会话 stamp 压制；成功后 liveReplies 里这会话的
 *  流式气泡重新挂回。 */
internal fun ChatState.selectSession(id: String, silent: Boolean = false) {
    initialLoad = false
    saveDraft()
    // 记下换之前是谁——失败时靠它把标题和正文退回同一份数据
    val previousId = currentSessionId
    val switching = previousId != id || !silent
    if (switching) viewEpoch++
    currentSessionId = id
    recomputeBusy() // 切到正在流式的会话：Stop 钮/发送闸门立刻就位（liveReplies 挂回见下）
    // 仅在真正切会话（非同会话静默同步）时加 loadingHistory 锁，避免静默对账闪现「正在加载对话」灰掉发送钮
    if (!silent || displayedSessionId != id) loadingHistory = true
    // 只有真的换了会话才遮：同会话静默重铺（终端写库后自愈）本来就不用盖
    historyMasked = previousId != id
    val request = ++historyRequest
    val who = worker
    val d = drafts[id] ?: ("" to emptyList())
    input = d.first
    pendingImages = d.second
    pendingPrefill?.let { pf ->
        pendingPrefill = null
        input = if (input.isBlank()) pf else input.trimEnd() + "\n" + pf
    }
    syncedFor = null
    syncedStamp = -1
    Thread {
        try {
            val raw = UdsClient.get(WorkerDaemon.socketFile(context), "/sessions/$id")
            val obj = JSONObject(raw)
            val stamp = obj.optJSONObject("session")?.optLong("updatedMs", -1L) ?: -1L
            val msgs = obj.optJSONArray("messages") ?: JSONArray()
            main.post {
                if (worker != who || currentSessionId != id || request != historyRequest) return@post
                val sameSession = silent && displayedSessionId == id
                val live = liveReplies[id]
                val existing = if (sameSession) messages.filter { !it.notice && it !== live } else emptyList()
                val rebuilt = ArrayList<ChatMessage>(msgs.length() + 1)
                var lastUserText: String? = null // 错误轮重试 fallback 的重发原文
                for (i in 0 until msgs.length()) {
                    val m = msgs.optJSONObject(i) ?: continue
                    val guest = m.optJSONArray("images")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
                    }?.takeIf { it.isNotEmpty() } ?: listOfNotNull(m.optString("media").takeIf { it.isNotBlank() })
                    val imgs = guest.map { File(mediaDir(), File(it).name).absolutePath }
                    val isMe = m.optString("role") == "user"
                    val text = m.optString("text")
                    val ts = m.optLong("createdMs", System.currentTimeMillis())
                    // 同会话静默同步：复用既有 ChatMessage 实例，保留稳定 key 与思考/步骤展开态，不打断选字/图片缓存
                    val prev = existing.getOrNull(rebuilt.size)?.takeIf {
                        it.me == isMe && it.images == imgs
                    }
                    val b = if (prev != null) {
                        if (prev.text != text) prev.text = text
                        prev.typing = false
                        prev
                    } else {
                        ChatMessage(nextMsgId++, isMe, ts, text, imgs)
                    }
                    if (!b.me) {
                        m.optString("meta").takeIf { it.isNotBlank() }?.let { s ->
                            runCatching { JSONObject(s) }.getOrNull()?.let { o ->
                                b.meta = RuntimeMeta.parse(o)
                                if (o.has("durationMs")) b.durationMs = o.optLong("durationMs")
                                if (o.has("costUsd")) b.costUsd = o.optDouble("costUsd")
                                if (o.has("errorAt")) b.errorAt = o.optInt("errorAt")
                                if (o.has("errorCode")) b.errorCode = o.optString("errorCode")
                                if (o.optInt("denials") > 0) b.denials = o.optInt("denials")
                            }
                        }
                        m.optJSONArray("steps")?.let { arr ->
                            val parsed = ArrayList<Step>(arr.length())
                            for (k in 0 until arr.length())
                                Step.parse(arr.optJSONObject(k))?.let(parsed::add)
                            if (b.steps.toList() != parsed) {
                                b.steps.clear()
                                b.steps.addAll(parsed)
                            }
                        }
                        val st = m.optString("status")
                        b.outcome = st.ifBlank { null }
                            ?: b.text.takeIf { it.startsWith("⚠") }?.let { "error" }
                        if (b.outcome == "error" || b.outcome == "stopped")
                            b.retryText = lastUserText
                    } else lastUserText = text
                    rebuilt.add(b)
                }
                // 这会话的流式气泡挂回末尾
                if (live != null) rebuilt.add(live)
                // 同会话增量同步：只替换尾部变化部分，已渲染的前缀消息保持原对象与原位置，不触发表格/选字/图片重建
                if (sameSession) {
                    var prefix = 0
                    while (prefix < messages.size && prefix < rebuilt.size && messages[prefix] === rebuilt[prefix]) prefix++
                    while (messages.size > prefix) messages.removeAt(messages.size - 1)
                    for (k in prefix until rebuilt.size) messages.add(rebuilt[k])
                } else {
                    messages.clear()
                    messages.addAll(rebuilt)
                }
                displayedSessionId = id
                syncedFor = id
                syncedStamp = stamp
                if (!silent) followBottom = true
                loadingHistory = false
                historyMasked = false
                if (!floating || visible) { // 悬浮框关着时的静默重铺不算看过
                    clearUnread(id) // 进来看过了（未读点）
                    markSeen() // 通知栏里这会话的「回复完成」也撤掉
                }
            }
        } catch (e: Exception) {
            log("error", "history $id: ${e.message ?: e.javaClass.simpleName}")
            // 拉不到就退回上一个会话——标题和正文必须同源。
            // 原来只 Toast、保留旧正文，结果顶栏是 B、底下是 A，而且是可发送状态，
            // 用户会对着 A 的内容往 B 里发。退回前先把新会话的草稿存回去，不丢输入。
            main.post {
                if (request != historyRequest) return@post // 已经切去别处，让新的那次收尾
                loadingHistory = false
                historyMasked = false
                // 回退到「正文真的在屏幕上」的会话，不是 currentSessionId 的上一个值：
                // A→B(未加载完)→C(失败) 时 previousId 是 B，正文却还是 A。
                val back = displayedSessionId
                if (back != id) {
                    saveDraft() // currentSessionId 还是 id：把刚载入的 draft 存回它自己的槽
                    currentSessionId = back
                    val pd = drafts[back ?: ""] ?: ("" to emptyList())
                    input = pd.first
                    pendingImages = pd.second
                    syncedFor = null // 下次静默同步重新铺，别再拿旧基准压着
                    recomputeBusy()
                }
                Toast.makeText(context, getString(R.string.chat_err_fmt, friendlyErr(e)), Toast.LENGTH_SHORT).show()
            }
        }
    }.start()
}


/** 重命名：乐观改本地列表，服务端确认后整包刷新回真值。
 *  端点是 workerd 0.21.0 的 PATCH /sessions/<id>；老运行时没这个方法分支
 *  （405/404）时刷新回旧标题并提示需要更新运行时。 */
internal fun ChatState.renameSession(id: String, title: String) {
    val t = title.trim().take(80)
    if (t.isEmpty()) return
    sessions = sessions.map { if (it.id == id) it.copy(title = t) else it }
    Thread {
        try {
            UdsClient.patch(WorkerDaemon.socketFile(context), "/sessions/$id",
                JSONObject().put("title", t).toString())
            main.post { reloadSessions(loadSelected = false) }
        } catch (e: Exception) {
            val ue = e as? UdsException
            val notSupported = ue?.http == "405" ||
                (ue?.http == "404" && ue.ecode != "not_found")
            main.post {
                reloadSessions(loadSelected = false) // 回真值（旧标题）
                Toast.makeText(context, if (notSupported) getString(R.string.chat_rename_need_runtime)
                    else getString(R.string.chat_err_fmt, friendlyErr(e)), Toast.LENGTH_SHORT).show()
            }
        }
    }.start()
}

internal fun ChatState.deleteSession(row: SessionRow) {
    if (row.id in busySessions) return // 正在流式写入的会话不让删，其余随便
    Thread {
        try {
            UdsClient.delete(WorkerDaemon.socketFile(context), "/sessions/${row.id}")
            main.post {
                clearUnread(row.id)
                runCatching { ChatNotify.cancel(context, row.id) }
                drafts.remove(row.id)
                if (row.id == currentSessionId) newSession()
                reloadSessions(loadSelected = false)
            }
        } catch (e: Exception) {
            main.post { Toast.makeText(context, getString(R.string.chat_err_fmt, friendlyErr(e)), Toast.LENGTH_SHORT).show() }
        }
    }.start()
}

