package com.letoy.agent.android.runtime.daemon

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.File

/** workerd 的结构化错误：HTTP 状态 + body 里的 error 码（not_logged_in 等）+ 人话 message。
 *  继承 IllegalStateException，既有 catch 不受影响；需要区分错误码的调用方（登录页）cast 取字段。 */
class UdsException(
    val http: String,
    val ecode: String?,
    message: String,
    /** 原始错误 body（截断到 120 字符，已压空白）；login_busy/already_logged_in 会带 job/auth JSON */
    val body: String,
) : IllegalStateException(message)

/** App 侧 UDS 客户端：对 workerd 的文件系统 socket 发 HTTP/1.1 请求（协议 v0）。 */
object UdsClient {

    /** GET 并返回 body；连接失败/超时/非 200 抛异常，message 带原因。 */
    fun get(sock: File, path: String, timeoutMs: Int = 3000): String =
        request(sock, "GET", path, null, timeoutMs)

    /** 普通 JSON POST（sessions 族，非流式）；返回 body 字符串。 */
    fun post(sock: File, path: String, jsonBody: String, timeoutMs: Int = 5000): String =
        request(sock, "POST", path, jsonBody, timeoutMs)

    /** PATCH（会话重命名，workerd 0.21.0 起）；2xx 即成功，返回 body。 */
    fun patch(sock: File, path: String, jsonBody: String, timeoutMs: Int = 5000): String =
        request(sock, "PATCH", path, jsonBody, timeoutMs)

    /** DELETE（会话删除等）；2xx 即成功，返回 body。 */
    fun delete(sock: File, path: String, timeoutMs: Int = 5000): String =
        request(sock, "DELETE", path, null, timeoutMs)

    private fun request(
        sock: File, method: String, path: String, jsonBody: String?, timeoutMs: Int,
    ): String {
        checkPath(path)
        val s = LocalSocket()
        try {
            s.connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            s.soTimeout = timeoutMs
            val body = jsonBody?.toByteArray(Charsets.UTF_8)
            s.outputStream.apply {
                val head = buildString {
                    append("$method $path HTTP/1.1\r\nHost: workerd\r\n")
                    if (body != null) append("Content-Type: application/json\r\nContent-Length: ${body.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                write(head.toByteArray())
                body?.let { write(it) }
                flush()
            }
            // Connection: close → 服务端发完就关，读到 EOF 即完整响应
            val raw = s.inputStream.readBytes().toString(Charsets.UTF_8)
            val status = raw.substringBefore("\r\n")
            if (!status.contains(" 200 ")) throw errOf(status, raw)
            return raw.substringAfter("\r\n\r\n")
        } finally {
            runCatching { s.close() }
        }
    }

    /**
     * POST JSON 并逐行流式读 ndjson body（/chat，协议 v1）。服务端不用 chunked、
     * 无 Content-Length，读到 EOF 即结束（与 get 同一定界方式）。[onLine] 在 IO
     * 线程回调，每行一个；读完/异常前不返回。单次 read 超时 [readTimeoutMs] 给足
     * （claude 两事件间可能安静几分钟）。
     */
    fun postStream(
        sock: File, path: String, jsonBody: String,
        onLine: (String) -> Unit, readTimeoutMs: Int = 300_000,
    ) {
        checkPath(path)
        val s = LocalSocket()
        try {
            s.connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            s.soTimeout = readTimeoutMs
            val body = jsonBody.toByteArray(Charsets.UTF_8)
            s.outputStream.apply {
                write(
                    ("POST $path HTTP/1.1\r\nHost: workerd\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray()
                )
                write(body)
                flush()
            }
            val reader = s.inputStream.bufferedReader(Charsets.UTF_8)
            val status = reader.readLine() ?: throw IllegalStateException("空响应")
            if (!status.contains(" 200 ")) {
                // 先消费完整响应头（读到空行），再读真正的错误正文——
                // 原来只再读两行，读到的还是 Content-Type 之类的头字段，
                // {"error":"session_busy"} 永远到不了调用方的人话映射。
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isBlank()) break
                }
                var body = ""
                reader.readLine()?.let { body += it } // 服务端错误都是单行 JSON
                throw errOf(status, body)
            }
            while (true) { // 200 响应同样先消费完整响应头，避免把头字段喂给 onLine
                val h = reader.readLine() ?: return
                if (h.isBlank()) break
            }
            generateSequence { reader.readLine() }.takeWhile { it != null }.forEach(onLine)
        } finally {
            runCatching { s.close() }
        }
    }

    /** GET 一个 ndjson 流（events）逐行回调，读到 EOF/断开或 [shouldStop] 返回 true 时退出（跟随恢复用）。 */
    fun streamLines(
        sock: File,
        path: String,
        onLine: (String) -> Unit,
        readTimeoutMs: Int = 300_000,
        shouldStop: () -> Boolean = { false },
    ) {
        checkPath(path)
        val s = LocalSocket()
        try {
            s.connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            s.soTimeout = readTimeoutMs
            s.outputStream.apply {
                write(("GET $path HTTP/1.1\r\nHost: workerd\r\nConnection: close\r\n\r\n").toByteArray())
                flush()
            }
            val reader = s.inputStream.bufferedReader(Charsets.UTF_8)
            val status = reader.readLine() ?: throw IllegalStateException("空响应")
            if (!status.contains(" 200 ")) throw errOf(status, "")
            while (true) { // 头读到空行为止
                val h = reader.readLine() ?: return
                if (h.isBlank()) break
            }
            while (!shouldStop()) {
                val line = reader.readLine() ?: break
                onLine(line)
                if (shouldStop()) break
            }
        } finally {
            runCatching { s.close() }
        }
    }

    /** 请求行注入闸：path 只能是单段可见 ASCII，不许 CR/LF、空格和控制字符。
     *  导入包里的模块 id 等外部字符串拼进 path 前必须先过 [safeSegment]。 */
    private fun checkPath(path: String) {
        require(path.startsWith("/")) { "path 必须以 / 开头" }
        require(path.none { it <= ' ' || it == '\u007f' }) { "path 含控制字符或空格" }
    }

    /** 把外部 id 编成单个 path 段；已符合 [A-Za-z0-9._-] 的原样返回。 */
    fun safeSegment(raw: String): String {
        require(raw.matches(Regex("[A-Za-z0-9._-]{1,128}"))) { "非法路径段" }
        return java.net.URLEncoder.encode(raw, "UTF-8")
    }

    /** "HTTP/1.1 409 x" + body → "HTTP 409 session_busy"：直接拼状态行会出现
     *  「HTTP HTTP/1.1 …」双前缀，且看不到错误码对应的 body 语义。 */
    private fun errOf(statusLine: String, rawOrBody: String): UdsException {
        val code = statusLine.trim().split(" ").getOrNull(1) ?: statusLine.trim()
        val rawBody = rawOrBody.substringAfter("\r\n\r\n", rawOrBody).trim()
        val body = rawBody.take(8000) // 登录页要解析 body 里的 job/auth 快照，不能截太狠
        val brief = rawBody.replace(Regex("\\s+"), " ").take(120)
        // 结构化错误（workerd 0.18+）：body 是 JSON 时优先取人话 message，
        // 免得 Toast 打出整段 {"error":"fetch_failed","code":…}
        val json = runCatching { org.json.JSONObject(body) }.getOrNull()
        val human = json?.optString("message")?.takeIf { it.isNotBlank() }
        // error 是 HTTP 语义码（not_logged_in/login_busy…），code 是子分类（auth_failed 等）
        val ecode = json?.optString("error")?.takeIf { it.isNotBlank() }
            ?: json?.optString("code")?.takeIf { it.isNotBlank() }
        return UdsException(code, ecode,
            listOf("HTTP", code, human ?: brief).filter { it.isNotBlank() }.joinToString(" "), body)
    }
}
