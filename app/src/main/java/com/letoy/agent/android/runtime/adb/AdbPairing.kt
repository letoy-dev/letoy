package com.letoy.agent.android.runtime.adb

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import com.letoy.agent.android.R
import java.util.concurrent.TimeUnit

/**
 * 无线调试配对（免电脑）：用户开「无线调试 → 使用配对码配对设备」，
 * 输入 6 位码；配对成功后经调试端口 grant WRITE_SECURE_SETTINGS、切 tcpip 5555。
 * 之后 AdbSetup 的自愈链路接管。
 */
object AdbPairing {
    data class Result(val ok: Boolean, val message: String)

    fun pair(ctx: Context, portText: String, code: String,
             progress: (String) -> Unit, done: (Result) -> Unit) {
        val app = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        fun progressUi(t: String) = main.post { progress(t) }
        fun doneUi(r: Result) = main.post { done(r) }
        Thread {
            try {
                val trimmedCode = code.trim()
                if (!trimmedCode.matches(Regex("^\\d{6}$"))) {
                    doneUi(Result(false, app.getString(R.string.adb_pair_err_code)))
                    return@Thread
                }
                val trimmedPort = portText.trim()
                val explicitPort = if (trimmedPort.isNotEmpty()) {
                    val p = trimmedPort.toIntOrNull()
                    if (p == null || p !in 1..65535) {
                        doneUi(Result(false, app.getString(R.string.adb_pair_err_port)))
                        return@Thread
                    }
                    p
                } else null
                if (!AdbServerDaemon.start(app)) { doneUi(Result(false, app.getString(R.string.adb_pair_err_keeper))); return@Thread }
                progressUi(app.getString(R.string.adb_pair_working))
                val port = explicitPort
                    ?: WirelessDebug.findPairingPort(app, 30_000)
                    ?: run { doneUi(Result(false, app.getString(R.string.adb_pair_err_no_port))); return@Thread }
                val out = AdbCli.out(AdbCli.run(app, 60, "pair", "127.0.0.1:$port", trimmedCode))
                if (!out.contains("Successfully paired", ignoreCase = true)) {
                    doneUi(Result(false, out.lineSequence().lastOrNull { it.isNotBlank() } ?: app.getString(R.string.adb_pair_err_failed))); return@Thread
                }
                progressUi(app.getString(R.string.adb_pair_finding_port))
                val cp = WirelessDebug.findPort(app, 40_000)
                    ?: run { doneUi(Result(false, app.getString(R.string.adb_pair_err_no_debug_port))); return@Thread }
                AdbCli.run(app, 30, "connect", "127.0.0.1:$cp")
                val st = AdbCli.out(AdbCli.run(app, 20, "-s", "127.0.0.1:$cp", "get-state")).trim()
                if (st != "device") { doneUi(Result(false, app.getString(R.string.adb_pair_err_state_fmt, st))); return@Thread }
                progressUi(app.getString(R.string.adb_pair_granting))
                AdbCli.run(app, 30, "-s", "127.0.0.1:$cp", "shell", "pm", "grant",
                    app.packageName, WirelessDebug.WRITE_SECURE_SETTINGS)
                if (app.checkSelfPermission(WirelessDebug.WRITE_SECURE_SETTINGS)
                    != PackageManager.PERMISSION_GRANTED) {
                    doneUi(Result(false, app.getString(R.string.adb_pair_err_grant))); return@Thread
                }
                progressUi(app.getString(R.string.adb_pair_switching))
                AdbCli.run(app, 30, "-s", "127.0.0.1:$cp", "tcpip", "5555")
                AdbPrefs.setEnabled(app, true)
                AdbSetup.ensure(app, "pairing")
                doneUi(Result(true, app.getString(R.string.adb_pair_ok)))
            } catch (e: Exception) {
                doneUi(Result(false, e.message ?: e.javaClass.simpleName))
            }
        }.apply { isDaemon = true }.start()
    }

    /** 有 root 时一步到位；没有 su 返回 false */
    fun rootGrant(ctx: Context): Boolean = runCatching {
        val p = ProcessBuilder("su", "-c",
            "pm grant ${ctx.packageName} ${WirelessDebug.WRITE_SECURE_SETTINGS}; " +
                "setprop service.adb.tcp.port 5555; stop adbd; start adbd")
            .redirectErrorStream(true)
            .redirectOutput(java.io.File("/dev/null")).start()
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); return false }
        ctx.checkSelfPermission(WirelessDebug.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
}
