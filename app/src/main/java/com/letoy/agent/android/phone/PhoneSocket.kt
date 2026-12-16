package com.letoy.agent.android.phone

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * 手机工具的本地入口（docs/phone-ctrl.md §2）：抽象命名空间 Unix socket「<包名>.phone」。
 * proot 里的进程和 App 同一个 uid，按对端 uid 放行，别的 App（包括 adb shell）一律断开——不开 TCP 端口、不用 token。
 *
 * 每个连接先发一行 JSON（hello）：
 *  - {"role":"admin","op":…}：workerd 登记/续租/撤销任务，回一行就关；
 *  - {"role":"mcp","taskId":…}：stdio 小桥，回 {"ok":true} 后逐行收发 JSON-RPC，直到对端关闭。
 * 请求切到主线程交给 [PhoneControl]；每个连接一个线程，确认/接管等用户时只占自己那条线程。
 */
internal class PhoneSocket(private val name: String) {
    @Volatile private var server: LocalServerSocket? = null

    /** 开始监听；名字被占等失败返回 false */
    fun start(): Boolean {
        val s = runCatching { LocalServerSocket(name) }.getOrElse {
            Log.e(TAG, "监听 @$name 失败：${it.message}")
            return false
        }
        server = s
        thread(name = "phone-accept", isDaemon = true) {
            while (server === s) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                thread(name = "phone-conn", isDaemon = true) { serve(c) }
            }
        }
        Log.i(TAG, "手机工具在 @$name 上监听")
        return true
    }

    private fun serve(c: LocalSocket) = runCatching {
        c.use {
            val uid = runCatching { c.peerCredentials.uid }.getOrDefault(-1)
            if (uid != Process.myUid()) { Log.w(TAG, "拒绝 uid=$uid 的连接"); return@runCatching }
            val reader = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8))
            val out = c.outputStream
            val hello = reader.readLine()?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@runCatching
            when (hello.optString("role")) {
                "admin" -> write(out, onMain { PhoneControl.admin(hello) })
                "mcp" -> {
                    val taskId = hello.optString("taskId")
                    val ok = onMain { PhoneControl.mcpHello(taskId) }
                    write(out, ok)
                    if (!ok.optBoolean("ok")) return@runCatching
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val msg = runCatching { JSONObject(line) }.getOrNull()
                        val reply = if (msg == null) JSONObject().put("jsonrpc", "2.0").put("id", JSONObject.NULL)
                            .put("error", JSONObject().put("code", -32700).put("message", "Parse error"))
                            else onMain { PhoneControl.mcp(taskId, msg) }
                        reply?.let { write(out, it) }
                    }
                }
                else -> write(out, JSONObject().put("ok", false).put("error", "unknown role"))
            }
        }
    }.onFailure { Log.w(TAG, "连接出错：${it.message}") }

    private fun <T> onMain(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }

    private fun write(out: OutputStream, obj: JSONObject) {
        synchronized(out) {
            out.write((obj.toString() + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private companion object { const val TAG = "LetoyPhone" }
}
