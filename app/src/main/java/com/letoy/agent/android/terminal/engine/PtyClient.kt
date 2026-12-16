package com.letoy.agent.android.terminal.engine

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONObject

/**
 * PTY 网关客户端（内嵌终端）：连 workerd 的 pty.sock，二进制帧双向中继——
 * 出口 'i'+len2(BE)+UTF-8（输入）、'r'+len2+"cols,rows"（缩放）、'j'+len2+JSON（控制）；
 * 入口 'o'+len2+payload（输出）、'j'+len2+JSON（控制），回调在 IO 线程。
 *
 * 会话与连接解耦：连接只是管道，shell 会话由 create/attach 建立、
 * detach 保活、end 显式结束；断线只丢管道不杀 shell，重连 attach 回放缓冲。
 * 控制消息口径见 workerd/lib/pty.cjs（create/attach/detach/end/list ↔
 * attached/list/detached/ended/error）。
 */
object PtyClient {

    class Session constructor(
        private val socket: LocalSocket,
        private val out: OutputStream,
    ) {
        @Volatile var closed = false
            private set

        /** 读写线程收尾时由外部类标记（closed 的 setter 是 private）。 */
        fun markClosed() { closed = true }

        /** 终端输入（i 帧）。 */
        fun write(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            synchronized(out) {
                var i = 0
                while (i < bytes.size) {
                    val n = minOf(bytes.size - i, 65535)
                    writeFrame('i'.code.toByte(), bytes, i, n)
                    i += n
                }
                out.flush()
            }
        }

        fun writeFrame(type: Byte, payload: ByteArray, off: Int = 0, len: Int = payload.size - off) {
            synchronized(out) {
                out.write(byteArrayOf(type, (len shr 8).toByte(), len.toByte()))
                out.write(payload, off, len)
                out.flush()
            }
        }

        /** 控制消息（j 帧）：create/attach/detach/end/list，见类注释。 */
        fun control(json: JSONObject) = writeFrame('j'.code.toByte(), json.toString().toByteArray(Charsets.UTF_8))

        fun resize(cols: Int, rows: Int) =
            writeFrame('r'.code.toByte(), "$cols,$rows".toByteArray(Charsets.UTF_8))

        /** 关管道。先 detach/end 过的话 shell 不受影响。 */
        fun close() {
            if (closed) return
            closed = true
            runCatching { socket.close() } // 读线程随即 EOF 走 onClosed
        }
    }

    /** 只建管道不建会话；会话用返回的 [Session] 发 create/attach 控制。
     *  连不上/中途断开抛异常或回调 [onClosed]（message=null 表示自己关的）。
     *  [onControl] 收服务端 j 帧（attached/list/ended/error…，IO 线程）。
     *  synchronized：两个 TerminalActivity 实例快速进出时 onCreate 线程可能并发
     *  connect，lastSession 置换交错会漏记旧会话（漏掉的那条就没人关了）。 */
    @Synchronized
    fun connect(sock: File, onOutput: (String) -> Unit, onControl: (JSONObject) -> Unit, onClosed: (String?) -> Unit): Session {
        val s = LocalSocket()
        s.connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        val session = Session(s, s.outputStream)
        Thread {
            // PTY 输出帧没有字符边界——一个「中」的三字节可能拆在两帧。
            // Java NIO CharsetDecoder 不会在内部保留不完整尾字节，必须把上一帧 remaining()
            // 显式拼到下一帧前面再 decode，否则跨帧中文会被丢弃变成替换字符 U+FFFD。
            val utf8 = Utf8StreamDecoder()
            try {
                val input = s.inputStream
                val head = ByteArray(3)
                while (true) {
                    readFully(input, head)
                    val type = head[0]
                    val len = ((head[1].toInt() and 0xff) shl 8) or (head[2].toInt() and 0xff)
                    val payload = ByteArray(len)
                    readFully(input, payload)
                    if (len == 0) continue
                    if (type == 'o'.code.toByte()) {
                        val text = utf8.decode(payload)
                        if (text.isNotEmpty()) onOutput(text)
                    } else if (type == 'j'.code.toByte()) {
                        runCatching { JSONObject(String(payload, Charsets.UTF_8)) }
                            .onSuccess { onControl(it) }
                    }
                }
            } catch (e: Exception) {
                if (!session.closed) onClosed(e.message ?: e.javaClass.simpleName)
            } finally {
                session.markClosed()
                runCatching { s.close() }
            }
        }.apply { isDaemon = true }.start()
        lastSession?.let { prev -> runCatching { prev.close() } }
        lastSession = session
        return session
    }

    // 进程内兜底：无论 Activity 生命周期怎么漏 close，新连接建立前先断掉上一条，
    // 免得占着服务端连接数。会话本身（create 出的 shell）不受这条影响。
    @Volatile private var lastSession: Session? = null

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("EOF")
            off += n
        }
    }

    fun socketFile(ctx: android.content.Context): File =
        File(File(ctx.filesDir, "sockets"), "pty.sock")

    /**
     * 跨帧保序 UTF-8 流式解码器：保留帧尾未闭合的多字节前缀拼到下一帧开头，
     * 解决 NIO CharsetDecoder 每次 wrap 新 ByteBuffer 丢弃残余尾字节导致中文/emoji 乱码。
     */
    internal class Utf8StreamDecoder {
        private val decoder = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
        private var pending = ByteArray(0)

        fun decode(chunk: ByteArray): String {
            if (chunk.isEmpty()) return ""
            val bytes = if (pending.isEmpty()) chunk else ByteArray(pending.size + chunk.size).also {
                System.arraycopy(pending, 0, it, 0, pending.size)
                System.arraycopy(chunk, 0, it, pending.size, chunk.size)
            }
            val inBuf = java.nio.ByteBuffer.wrap(bytes)
            val outBuf = java.nio.CharBuffer.allocate(bytes.size + 16)
            val sb = StringBuilder(bytes.size)
            while (true) {
                outBuf.clear()
                val res = decoder.decode(inBuf, outBuf, false)
                outBuf.flip()
                if (outBuf.hasRemaining()) sb.append(outBuf)
                if (res.isOverflow) continue
                break
            }
            val rem = inBuf.remaining()
            pending = if (rem > 0) ByteArray(rem).also { inBuf.get(it) } else ByteArray(0)
            return sb.toString()
        }

        fun reset() {
            pending = ByteArray(0)
            decoder.reset()
        }
    }
}
