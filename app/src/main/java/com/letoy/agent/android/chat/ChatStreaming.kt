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

internal fun ChatState.send() = send(retry = false)

/** 气泡上的重试钮：已落库的失败轮走服务端 retry:true；没落库的（因为用户
 *  另打了字/挂了图而保留了气泡）撤掉失败气泡和原用户气泡，用原文/原图重发。 */
internal fun ChatState.retryFailed(reply: ChatMessage) {
    if (!reply.unsent) {
        if (busy || attaching || loadingHistory || applyingSelection) return
        if (gate != null) { send(retry = true); return }
        // 移除当前旧失败气泡再发起服务端重试，避免成功后旧错误气泡永久残留在新回复上方
        val oldIdx = messages.indexOf(reply)
        if (oldIdx >= 0) messages.removeAt(oldIdx)
        sendMessage(retry = true, override = null, replacedReply = reply)
        return
    }
    if (busy || attaching || loadingHistory || applyingSelection) return
    val idx = messages.indexOf(reply)
    if (idx < 0) return
    val userIdx = (idx - 1 downTo 0).firstOrNull { messages[it].me && !messages[it].notice }
    val user = userIdx?.let { messages.getOrNull(it) }
    val text = reply.retryText ?: user?.text ?: ""
    val imgs = (user?.images ?: emptyList()).filter { path -> File(path).exists() }
    if (text.isBlank() && imgs.isEmpty()) {
        Toast.makeText(context, getString(R.string.chat_retry_fail), Toast.LENGTH_SHORT).show()
        return
    }
    // 登录闸门由 sendMessage 自己拦；先别删旧气泡，闸门过了重发成功再删
    if (gate != null) {
        sendMessage(retry = false, override = text to imgs)
        return
    }
    messages.removeAll { it === reply }
    if (user != null) messages.removeAll { it === user }
    sendMessage(retry = false, override = text to imgs)
}

/** [retry]=true（重试钮）：POST /chat 带 retry:true 重跑失败那轮——
 *  不新建用户气泡、不动输入框，只追加回复气泡；服务端 404（老 workerd 不认）
 *  时 fallback 到旧逻辑：该轮用户原文重新走普通发送（retryText 铺历史时记下）。 */
internal fun ChatState.send(retry: Boolean) = sendMessage(retry, null)

/** 实际发送。[override] 非 null = 重发一条没落库的失败消息：用显式原文/原图，
 *  但不清空、不覆盖用户当前正在写的输入框和待发图。 */
internal fun ChatState.sendMessage(retry: Boolean, override: Pair<String, List<String>>?, replacedReply: ChatMessage? = null) {
    com.letoy.agent.android.quota.QuotaHub.banner = null // 余量横幅：继续发消息就收起
    // 斜杠命令（本地执行，不依赖登录态、不当消息发给模型）：
    // /new /model 直接生效；其余斜杠命令提示去终端用；绝对路径（/root/... 等）放行正常发送。
    if (!retry && override == null) {
        val cmd = slashCommandOf(input)
        if (cmd != null) {
            when (cmd) {
                "/new" -> { input = ""; newSession() }
                "/model" -> { input = ""; openModelSheet() }
                else -> Toast.makeText(context, getString(R.string.chat_slash_terminal),
                    Toast.LENGTH_SHORT).show()
            }
            return
        }
    }
    // 登录闸门：本地已知未就绪就不发——不加气泡、不清输入和待发图、
    // 不发网络请求。nudge 让提示条抖一下/空态卡主钮脉冲，顺手刷一次登录态
    // （陈旧窗口：TUI 里刚登录、App 这边还没收到，刷回来就绪引导会自己收起）。
    if (gate != null) {
        authNudge++
        // 只有触感/脉冲不够明显：补一句人话，别让人以为按钮坏了
        Toast.makeText(context, getString(R.string.chat_gate_need_connect_fmt, currentWorker.label),
            Toast.LENGTH_SHORT).show()
        reloadConfig(quiet = true)
        return
    }
    if (busy || attaching || loadingHistory || applyingSelection) return
    // 重试防御：失败那轮必然已建会话（start 到过才落库报错），新会话没有可重试的轮
    if (retry && currentSessionId == null) return
    val msg = override?.first ?: input.trim()
    val images = override?.second ?: pendingImages
    if (!retry && msg.isEmpty() && images.isEmpty()) return
    if (!RuntimeService.isRunning()) RuntimeService.start(context)
    initialLoad = false
    historyRequest++
    val request = historyRequest // 流式期间用户切走（new/select 都会自增）就不再回写
    followBottom = true
    val userBubble: ChatMessage?
    if (!retry) {
        if (override == null) {
            input = ""
            pendingImages = emptyList()
            drafts.remove(currentSessionId ?: "") // 消息已带上路，旧草稿作废
        }
        userBubble = addBubble(msg, me = true, images = images)
        log("me", msg + images.joinToString("") { " ⛛${File(it).name}" })
    } else {
        userBubble = null
        log("me", "(retry)")
    }
    val session = currentSessionId.orEmpty()
    val who = worker
    val phoneOn = phoneMode
    // 登记本轮（已有会话直接挂 sid；新会话先记 pendingWorker，start 事件到了转正）。
    // RuntimeState.chatBusy（设置页 OTA 前查：更新杀 workerd 会硬断在跑的轮）随重算维护
    val run = ChatState.Run(session.ifBlank { null }, session.ifBlank { who })
    val runId = nextRunId++
    runs[runId] = run
    recomputeBusy()
    val reply = addBubble("", me = false)
    reply.typing = true
    if (!retry) reply.retryText = msg
    // 已有会话发送时立刻挂进 liveReplies：start 到达前切走再切回也能找回在途回复
    if (session.isNotBlank()) liveReplies[session] = reply

    Thread {
        var lastText = ""
        var touchedStore = false // start 事件到了 = workerd 已建/找到会话
        var sawEnd = false // 业务终态（done/error/stopped）到过没有
        var hadError = false // error 终态时通知标题用「出错」而非「完成」
        var followMode = false // 静默超时转入事件流跟随，收尾移交给它
        val runStart = System.currentTimeMillis()
        // 全量文本按 ~80ms 合并上屏，避免长回复 O(n²) 重解析。
        // 声明在 try 外：catch 里要先把在途文本冲掉，否则会盖掉刚写的错误文案。
        val throttle = TextThrottle(main, 80L) { updateReply(reply, it) }
        try {
            // 模型/强度不再随请求带：workerd 按该 Worker 落库的四层选择解析（协议 10）。
            // retry=true（协议 12）：不带 msg/image，服务端重跑该会话最后失败的轮。
            // 新会话（session 为空）带 cwd（协议 12）：服务端建会话时定死。
            val body = JSONObject().put("session", session).put("worker", who)
            if (session.isBlank()) {
                draftCwd?.let { body.put("cwd", it) }
                draftModules?.let { body.put("modules", JSONArray(it.toList())) }
            }
            if (retry) body.put("retry", true)
            else {
                body.put("msg", msg)
                if (phoneOn) body.put("phone", true)
                // guest 路径给 workerd 读。协议 15 用 images 数组；image 同带第一张，
                // 老 workerd（不认 images）至少还收得到首图，不至于整条报错
                if (images.isNotEmpty()) {
                    val guest = images.map { "/media/" + File(it).name }
                    body.put("images", JSONArray(guest))
                    body.put("image", guest.first())
                }
            }
            val bodyStr = body.toString()
            UdsClient.postStream(WorkerDaemon.socketFile(context), "/chat", bodyStr, onLine = { line: String ->
                val j = runCatching { JSONObject(line) }.getOrNull()
                if (j == null) return@postStream
                // 只认 workerd 的 letoy 元事件：回复文本走归一化的 text 事件（全量文本，
                // 直接覆盖显示）——不再按 Worker 解析 claude/codex 各自的事件形状，
                // workerd 新注册的 Worker 这里不用改
                if (j.optString("type") != "letoy") return@postStream
                when (j.optString("event")) {
                        "status" -> main.post {
                            reply.status = workerStatus(j.optString("worker"), j.optString("phase"), j.optLong("elapsedMs"))
                        }
                        "text" -> {
                            // 剥身份块后可能为空（模型只回显了块）：空串不覆盖已有文本
                            j.optString("text").takeIf { it.isNotBlank() || lastText.isEmpty() }?.let {
                                lastText = it
                                throttle.push(it)
                            }
                        }
                        "step" -> {
                            // 协议 12 整条快照 upsert（后台线程解析，主线程替换）
                            Step.parse(j.optJSONObject("step"))?.let { s -> main.post { reply.upsertStep(s) } }
                        }
                        "start" -> {
                            val sid = j.optString("session").takeIf { it.isNotBlank() }
                            if (sid != null) {
                                run.sid = sid // Stop 在 start 一到就该能真停（不等 post）
                                run.pendingWorker = null
                                main.post {
                                    // /events 的 chat.start 可能比本流的 start 先到，被当成
                                    // 别处发起的轮开了跟看：是自己的，撤掉那个跟看气泡
                                    follows.remove(sid)?.let { f -> messages.removeAll { it === f } }
                                    recomputeBusy()
                                    liveReplies[sid] = reply // 切回时重新挂回
                                    if (request == historyRequest) {
                                        currentSessionId = sid
                                        displayedSessionId = sid
                                        draftModules = null
                                        recomputeBusy()
                                        // 标题别等答完才换：列表一进来顶栏立刻取到 40 字标题
                                        reloadSessions(loadSelected = false)
                                    } else if (sid == currentSessionId && messages.none { it === reply }) {
                                        // start 到达前用户切走又切回同一会话：服务端已落库 user 消息，立即静默重铺并把 live reply 挂回
                                        selectSession(sid, silent = true)
                                    }
                                }
                                touchedStore = true
                            }
                            // 本轮实际用的四层配置，落到气泡 meta 小字显示
                            RuntimeMeta.parse(j.optJSONObject("runtime"))?.let { m -> main.post { reply.meta = m } }
                        }
                        "done" -> {
                            sawEnd = true
                            throttle.flush()
                            // done 的 runtime 带上了 CLI 本轮自报的实际模型（CLI 登录 + 默认档时）
                            RuntimeMeta.parse(j.optJSONObject("runtime"))?.let { m -> main.post { reply.meta = m } }
                            main.post {
                                reply.outcome = "ok"
                                // 本轮耗时/费用（费用仅 Provider 模式带值）
                                if (j.has("durationMs")) reply.durationMs = j.optLong("durationMs")
                                if (j.has("costUsd")) reply.costUsd = j.optDouble("costUsd")
                                // 被权限模式拒绝的操作数（>0 时气泡下显示「去设置」行）
                                if (j.optInt("denials") > 0) reply.denials = j.optInt("denials")
                            }
                            val sid = j.optString("session").takeIf { it.isNotBlank() }
                            log("meta", "session=$sid cost=${j.optDouble("costUsd", 0.0)} " +
                                "${j.optLong("durationMs")}ms")
                        }
                        "error" -> {
                            sawEnd = true
                            hadError = true
                            throttle.flush()
                            // 跑起来才发现鉴权失败（code=not_logged_in/auth_failed）
                            // 时挂行动钮；文案按 code 翻人话（原始 error 常是 CLI 报错原文），
                            // 并刷登录态让提示条跟上。渲染口径（协议 12）：错误文本接在
                            // 已出正文后面，errorAt 记起始偏移，UI 分段显示（前正文后红字）
                            val code = j.optString("code").takeIf { it.isNotBlank() }
                            val action = when (code) {
                                "not_logged_in" -> "login"
                                "auth_failed" -> "provider"
                                else -> null
                            }
                            val errText = code?.let(::authErrText) ?: j.optString("error")
                            val sep = if (lastText.isEmpty()) "" else "\n\n"
                            val at = lastText.length + sep.length
                            main.post {
                                reply.outcome = "error"
                                reply.errorCode = code
                                reply.errorAt = at
                                updateReply(reply, lastText + sep + errText)
                                if (action != null) {
                                    reply.action = action
                                    reloadConfig(quiet = true)
                                }
                            }
                            log("error", j.optString("error"))
                        }
                        "stopped" -> {
                            sawEnd = true
                            throttle.flush()
                            // 协议 12：终态记 stopped 即可；无正文时 UI 显示「已停止」
                            // 小字标签，不再往正文里塞提示句（落库的也是空 partial）
                            main.post { reply.outcome = "stopped" }
                        }
                        // 续聊被新后端拒收自动回落时告知——UI 不再
                        // 伪装成连续会话，用户知道这轮模型不记得前文。
                        "context-reset" -> main.post {
                            if (request == historyRequest)
                                addBubble(getString(R.string.chat_context_reset), me = false, notice = true)
                        }
                }
            })
            if (!sawEnd) { // EOF 无业务终态（断流/服务端异常）不当正常完成
                throttle.flush()
                // 一字未出只给「输出前中断」一句；错误段接在已出正文后（errorAt 分段）
                val errOnly = lastText.isEmpty()
                val shown = if (errOnly) getString(R.string.chat_stream_empty)
                    else lastText + "\n\n" + getString(R.string.chat_stream_broken)
                main.post {
                    reply.outcome = "error"
                    reply.errorAt = if (errOnly) 0 else lastText.length + 2
                    updateReply(reply, shown)
                }
                log("error", "stream EOF without terminal event (session=${run.sid})")
            }
            log("assistant", lastText)
        } catch (e: Exception) {
            throttle.flush() // 在途正文先上屏，再让错误文案接在后面
            val sid = run.sid
            if (e is java.net.SocketTimeoutException && touchedStore && sid != null) {
                // 五分钟静默超时——socket 断了，服务端那轮还在跑。
                // 保持登记/Stop（Stop 走 /stop 不依赖这条连接），转事件流跟到
                // 终态再收尾；期间不能把「失联」显示成「空闲」。
                followMode = true
                followOffline(sid, who, reply, request, runStart, runId)
            } else {
                // retry:true 现服务端还不认：POST /chat 无 msg → 400 no_msg
                // （协议 12 落地前）；fallback 旧逻辑——该轮用户原文重新走普通发送
                // （重试钮语义不断档；原文铺历史/发送时记在 retryText）。
                // 只在轮没真正建立时兜底（touchedStore=false），跑一半挂的不算
                val ue0 = e as? UdsException
                if (retry && !touchedStore && (ue0?.http == "404" ||
                        ue0?.http == "400" && ue0.ecode == "no_msg")) {
                    // 先在主线程释放本次 run 占用的 busy，再走普通发送，避免 FIFO 顺序下撞 busy == true 静默失效
                    main.post {
                        runs.remove(runId)
                        liveReplies.remove(run.sid)
                        recomputeBusy()
                        val again = reply.retryText ?: messages.lastOrNull { it.me }?.text
                        messages.removeAll { it === reply }
                        if (!again.isNullOrBlank() && input.isBlank()) {
                            input = again
                            send(retry = false)
                        } else {
                            Toast.makeText(context, getString(R.string.chat_retry_fail),
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@Thread
                }
                // 409/503 = 本地登录态陈旧（闸门没拦住的网络路径兜底）。
                // 消息照样弹回输入框，但不 Toast——立刻刷新登录态，
                // 刷回来 gate 非空提示条/空态卡自然出现并 nudge；极端情况下刷新后
                // 仍就绪（服务端两次判定之间又变了）才退回 Toast，保证一定有交代。
                val ue = e as? UdsException
                val authRejected = !touchedStore &&
                    (ue?.ecode == "not_logged_in" || ue?.ecode == "worker_missing")
                val raw = friendlyErr(e)
                val e2 = getString(R.string.chat_err_fmt, raw)
                main.post {
                    reply.outcome = "error"
                    reply.errorAt = 0
                    updateReply(reply, raw)
                    // 没到 start（没落库）就失败——乐观气泡撤掉、
                    // 草稿回输入框重试；用户已另写新内容时不覆盖。
                    // 撤气泡的前提是「原文能完整还回去」。用户在这条
                    // 在飞的时候已经打了新字或挂了新图时，回填会被让位——原来照样
                    // 把两个气泡删了，原消息就只剩 chat-log.txt 里一份（附件还变孤儿）。
                    // 这时改为保留气泡（下面挂重试钮），宁可留两条也不吞用户内容。
                    if (!touchedStore && request == historyRequest) {
                        val canRestore = !retry && input.isEmpty() &&
                            (images.isEmpty() || pendingImages.isEmpty())
                        if (canRestore) {
                            messages.removeAll { it === reply }
                            userBubble?.let { messages.remove(it) } // 按引用删，不动同文的旧消息
                            if (!retry) input = msg
                            if (!retry && images.isNotEmpty()) {
                                pendingImages = images.filter { File(it).exists() }
                                drafts.remove(session)
                            }
                        } else if (!retry) {
                            // 气泡留着给用户看，但它从没落库：重试要走重发，不走 retry:true
                            reply.unsent = true
                        } else if (replacedReply != null) {
                            // 已落库重试在 start 前就失败（409/网络错误）：撤掉新增空错误气泡，恢复原失败气泡避免越叠越多
                            messages.removeAll { it === reply }
                            if (messages.none { it === replacedReply }) messages.add(replacedReply)
                        }
                        if (!authRejected) Toast.makeText(context, e2, Toast.LENGTH_LONG).show()
                    }
                }
                if (authRejected) refreshAuthNow(who) { stillReady ->
                    if (stillReady) Toast.makeText(context, e2, Toast.LENGTH_LONG).show()
                    else authNudge++
                }
                log("error", e2)
            }
        } finally {
            if (!followMode) {
                val sid = run.sid
                // 后台跑完的轮给个响——App 不可见才通知，前台自己看得见
                if (sawEnd && !LetoyApp.visible) runCatching {
                    ChatNotify.roundDone(context, ok = !hadError, preview = lastText, session = sid, worker = who)
                }
                main.post {
                    runs.remove(runId)
                    recomputeBusy()
                    liveReplies.remove(sid)
                    reply.typing = false
                    // 用户不在看的会话答完 → 抽屉画未读点，进去才清
                    if (sawEnd && sid != null && !viewing(sid)) markUnread(sid)
                    if (touchedStore) {
                        val replyVisible = sid != null && sid == currentSessionId && messages.any { it === reply }
                        if (sid != null && sid == currentSessionId && !replyVisible) {
                            // 本轮回复不在当前屏幕上（例如 start 前切走又切回）：不能推进 syncedStamp 掩盖缺失，立即静默重铺对齐
                            syncedStamp = -1
                            selectSession(sid, silent = true)
                            reloadSessions(loadSelected = false)
                        } else {
                            reloadSessions(loadSelected = false, stampSession = if (replyVisible) sid else null)
                        }
                    }
                }
            }
        }
    }.start()
}

/** /chat 连接静默超时后的跟随恢复——订阅 /events 等该会话的终态
 *  （hello 快照裁决断线期间已结束的情况），终态后从库里对账正文并收尾。
 *  在原 send 线程里跑，期间本轮登记/busy 保持，Stop 仍可用。 */
internal fun ChatState.followOffline(sid: String, who: String, reply: ChatMessage, request: Int, runStart: Long, runId: Long) {
    // 声明放 try 外：finally 里也要读（try/finally 是兄弟作用域，块内声明互相不可见）
    var ended = false
    var endKind: String? = null // 终态类型（ok|error|stopped）：跟到的直接用
    var dbFinalText: String? = null
    try {
        repeat(3) { // 事件流也可能再超时/断：重试几次，期间从库对账兜底
            try {
                UdsClient.streamLines(
                    WorkerDaemon.socketFile(context),
                    "/events",
                    onLine = { line ->
                        val j = runCatching { JSONObject(line) }.getOrNull() ?: return@streamLines
                        when (j.optString("type")) {
                            "hello" -> { // 快照里没有 = 断线期间已结束
                                val item = j.optJSONArray("inflight")?.let { a ->
                                    (0 until a.length()).mapNotNull { a.optJSONObject(it) }
                                        .find { it.optString("session") == sid }
                                }
                                if (item == null) ended = true
                                else main.post {
                                    // 协议 12 §1.6：断线期间已出的步骤/正文从快照补齐
                                    item.optJSONArray("steps")?.let { arr ->
                                        for (i in 0 until arr.length())
                                            Step.parse(arr.optJSONObject(i))?.let(reply::upsertStep)
                                    }
                                    item.optString("text").takeIf { it.isNotEmpty() }?.let { updateReply(reply, it) }
                                }
                            }
                            "chat.text" -> if (j.optString("session") == sid) {
                                val t = j.optString("text")
                                if (t.isNotEmpty()) main.post { updateReply(reply, t) }
                            }
                            "chat.done", "chat.error", "chat.stopped" ->
                                if (j.optString("session") == sid) {
                                    ended = true
                                    // 事件名 chat.done → 终态 ok（与落库 status 同值域）
                                    endKind = when (j.optString("type")) {
                                        "chat.done" -> "ok"
                                        "chat.stopped" -> "stopped"
                                        else -> "error"
                                    }
                                }
                            // 协议 12：跟随期间别的连接推的步骤广播（App 自己的 /chat
                            // 流已断，步骤只从这里来）
                            "chat.step" -> if (j.optString("session") == sid) {
                                Step.parse(j.optJSONObject("step"))?.let { s -> main.post { reply.upsertStep(s) } }
                            }
                            "chat.status" -> if (j.optString("session") == sid) main.post {
                                reply.status = workerStatus(j.optString("worker"), j.optString("phase"), j.optLong("elapsedMs"))
                            }
                        }
                    },
                    shouldStop = { ended },
                )
                if (ended) return@repeat
            } catch (_: Exception) {}
            // 事件流断了还没等到终态：库对账（最后一条 assistant 比轮开始新 = 已落库）
            val done = runCatching {
                val raw = UdsClient.get(WorkerDaemon.socketFile(context), "/sessions/$sid")
                val msgs = JSONObject(raw).optJSONArray("messages")
                val last = msgs?.optJSONObject(msgs.length() - 1)
                (last != null && last.optString("role") == "assistant" &&
                    last.optLong("createdMs", 0) > runStart).also {
                    if (it) {
                        endKind = last?.optString("status")?.ifBlank { "ok" }
                        dbFinalText = last?.optString("text")
                    }
                }
            }.getOrDefault(false)
            if (done) { ended = true; return@repeat }
        }
    } finally {
        // 终态对账：不论 hello 还是 chat.done 结束，都从库补读最新一条 assistant 的完整正文与状态，
        // 避免超时期间或最后一帧漏掉的正文丢失。
        var kind = endKind
        if (ended && (kind == null || dbFinalText == null)) {
            runCatching {
                val raw = UdsClient.get(WorkerDaemon.socketFile(context), "/sessions/$sid")
                val msgs = JSONObject(raw).optJSONArray("messages")
                val last = msgs?.optJSONObject(msgs.length() - 1)?.takeIf {
                    it.optString("role") == "assistant" && it.optLong("createdMs", 0) > runStart
                }
                if (last != null) {
                    if (kind == null) kind = last.optString("status").takeIf { it.isNotBlank() }
                    dbFinalText = last.optString("text")
                }
            }
        }
        val finalText = dbFinalText
        if (ended && !LetoyApp.visible) runCatching {
            ChatNotify.roundDone(context, ok = kind != "error", preview = finalText.orEmpty(), session = sid, worker = who)
        }
        main.post {
            runs.remove(runId)
            recomputeBusy()
            liveReplies.remove(sid)
            reply.typing = false
            if (!finalText.isNullOrEmpty()) updateReply(reply, finalText)
            if (kind != null) reply.outcome = kind
            // 断线跟随收尾的轮同样记未读（用户多半已切走）
            if (!viewing(sid)) markUnread(sid)
            if (ended) {
                if (request == historyRequest) reloadSessions(loadSelected = false, stampSession = sid)
                else if (syncedFor == sid) syncedStamp = -1
            } else {
                // 三轮跟随未等到终态：保持可由 syncFromTerminal 自动补齐，不推进 stamp
                if (syncedFor == sid) syncedStamp = -1
                reloadSessions(loadSelected = false)
            }
        }
    }
}


