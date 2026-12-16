package com.letoy.agent.android.runtime.attach

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.terminal.engine.PtyClient

/**
 * 电脑 adb 免痕接入的会话桥（docs/adb-attach.md）：手机侧脚本以 adb shell 身份经
 * [RemoteProvider]（DUMP 保护）开一个 PTY 会话，再用两根管道接起来——
 *   `content read  …/pty/<id>/out` ← [openOut]：workerd 的 'o' 帧原样写进管道
 *   `content write …/pty/<id>/in`  → [openIn] ：管道里的按键打成 'i' 帧
 * 背后是一条到 workerd pty.sock 的 LocalSocket（与内嵌终端同一个网关、同一套帧）。
 *
 * 不开任何端口、不发任何钥匙：能调到这里的只有持 DUMP 的 adb shell，信任根就是手机上
 * 点过的「允许 USB 调试」。会话 create 时带 ephemeral=true——任一管道断开（shell 退出、
 * 电脑 Ctrl-C、拔线、App 被杀）会话都会结束，手机上不留孤儿 shell。
 *
 * 输出与输入都是原始字节直通，不做 UTF-8 解码（多字节字符跨帧也不会坏）。
 */
object AdbPtyBridge {

    /** pty-open 之后这么久还没接上 out 管道就作废（脚本被打断在半路） */
    private const val ATTACH_TTL_MS = 60_000L
    private const val CONNECT_TIMEOUT_MS = 15_000

    private val bridges = ConcurrentHashMap<String, Bridge>()
    private val rnd = SecureRandom()

    private class Bridge(val token: String, val socket: LocalSocket, val sessionId: String) {
        val input: InputStream = socket.inputStream
        private val out: OutputStream = socket.outputStream
        @Volatile var outOpened = false
        @Volatile var inOpened = false
        @Volatile private var closed = false

        fun frame(type: Char, payload: ByteArray, off: Int = 0, len: Int = payload.size - off) {
            synchronized(out) {
                out.write(byteArrayOf(type.code.toByte(), (len shr 8).toByte(), len.toByte()))
                out.write(payload, off, len)
                out.flush()
            }
        }

        /** 幂等：发 end 结束会话（ephemeral 下断连也会结束，这里是双保险）再关连接 */
        fun close() {
            synchronized(this) {
                if (closed) return
                closed = true
            }
            bridges.remove(token)
            runCatching {
                frame('j', JSONObject().put("type", "end").put("id", sessionId).toString().toByteArray())
            }
            runCatching { socket.close() }
        }
    }

    /** 当前活着的 adb 会话数（设置页/诊断用） */
    fun active(): Int = bridges.size

    /**
     * 开会话：连 pty.sock → create（run=shell|cli、ephemeral）→ 等 attached 拿到会话 id。
     * 返回 Bundle result 串：`id=<token>` | `runtime=down` | `err=…`。
     * 读到 attached 就停手：之后的输出帧留在 socket 里，等 out 管道接上再搬。
     */
    fun open(ctx: Context, mode: String, cols: Int, rows: Int): String {
        if (!ProotRuntime.isReady(ctx) || !WorkerDaemon.isAlive()) return "runtime=down"
        val sockFile = PtyClient.socketFile(ctx)
        if (!sockFile.exists()) return "runtime=down"
        val s = LocalSocket()
        try {
            s.connect(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        } catch (e: IOException) {
            runCatching { s.close() }
            return "runtime=down"
        }
        try {
            s.soTimeout = CONNECT_TIMEOUT_MS
            val req = JSONObject().put("type", "create")
                .put("cols", cols).put("rows", rows)
                .put("run", if (mode == "cli") "cli" else "shell")
                .put("ephemeral", true)
            val body = req.toString().toByteArray()
            val os = s.outputStream
            os.write(byteArrayOf('j'.code.toByte(), (body.size shr 8).toByte(), body.size.toByte()))
            os.write(body)
            os.flush()
            val head = ByteArray(3)
            var sessionId: String? = null
            while (sessionId == null) {
                readFully(s.inputStream, head)
                val len = ((head[1].toInt() and 0xff) shl 8) or (head[2].toInt() and 0xff)
                val payload = ByteArray(len)
                readFully(s.inputStream, payload)
                if (head[0] != 'j'.code.toByte()) continue // attached 之前不该有输出；有也丢（create 的回放为空）
                val msg = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: continue
                when (msg.optString("type")) {
                    "attached" -> sessionId = msg.optJSONObject("session")?.optString("id")?.ifBlank { null }
                        ?: return fail(s, "err=bad-attached")
                    "error" -> return fail(s, "err=" + (msg.optString("error").ifBlank { "pty" }))
                }
            }
            s.soTimeout = 0
            val token = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val b = Bridge(token, s, sessionId!!)
            bridges[token] = b
            Thread {
                runCatching { Thread.sleep(ATTACH_TTL_MS) }
                if (!b.outOpened) b.close()
            }.apply { isDaemon = true; name = "adb-pty-ttl" }.start()
            return "id=$token"
        } catch (e: Exception) {
            return fail(s, "err=pty-open:" + (e.message ?: e.javaClass.simpleName).replace(' ', '_').take(60))
        }
    }

    private fun fail(s: LocalSocket, result: String): String {
        runCatching { s.close() }
        return result
    }

    fun resize(token: String, cols: Int, rows: Int): String {
        val b = bridges[token] ?: return "err=no-session"
        return runCatching { b.frame('r', "$cols,$rows".toByteArray()); "ok" }
            .getOrElse { b.close(); "err=closed" }
    }

    fun close(token: String): String {
        bridges[token]?.close()
        return "ok"
    }

    /** `content read …/pty/<token>/out`：会话输出 → 管道。会话结束或对端走了就关管道并收会话 */
    fun openOut(token: String): ParcelFileDescriptor {
        val b = bridges[token] ?: throw FileNotFoundException("no such session")
        synchronized(b) {
            if (b.outOpened) throw FileNotFoundException("out already attached")
            b.outOpened = true
        }
        val (r, w) = ParcelFileDescriptor.createPipe()
        Thread {
            val sink = ParcelFileDescriptor.AutoCloseOutputStream(w)
            try {
                val head = ByteArray(3)
                var buf = ByteArray(4096)
                loop@ while (true) {
                    readFully(b.input, head)
                    val len = ((head[1].toInt() and 0xff) shl 8) or (head[2].toInt() and 0xff)
                    if (buf.size < len) buf = ByteArray(len)
                    readFully(b.input, buf, len)
                    when (head[0]) {
                        'o'.code.toByte() -> if (len > 0) { sink.write(buf, 0, len); sink.flush() }
                        'j'.code.toByte() -> {
                            val msg = runCatching { JSONObject(String(buf, 0, len, Charsets.UTF_8)) }.getOrNull()
                            if (msg?.optString("type") == "ended") break@loop
                        }
                    }
                }
            } catch (_: Exception) {
                // socket 被关（另一根管道先断）或对端 content read 退出（EPIPE）——都是正常收尾
            } finally {
                runCatching { sink.close() }
                b.close()
            }
        }.apply { isDaemon = true; name = "adb-pty-out" }.start()
        return r
    }

    /** `content write …/pty/<token>/in`：管道 → 'i' 帧。管道 EOF（电脑那头断了）即收会话 */
    fun openIn(token: String): ParcelFileDescriptor {
        val b = bridges[token] ?: throw FileNotFoundException("no such session")
        synchronized(b) {
            if (b.inOpened) throw FileNotFoundException("in already attached")
            b.inOpened = true
        }
        val (r, w) = ParcelFileDescriptor.createPipe()
        Thread {
            val src = ParcelFileDescriptor.AutoCloseInputStream(r)
            try {
                val buf = ByteArray(4096)
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    if (n > 0) b.frame('i', buf, 0, n)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { src.close() }
                b.close()
            }
        }.apply { isDaemon = true; name = "adb-pty-in" }.start()
        return w
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int = buf.size) {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) throw IOException("EOF")
            off += n
        }
    }
}
