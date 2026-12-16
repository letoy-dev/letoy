package com.letoy.agent.android.runtime.attach

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.letoy.agent.android.R
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.settings.SettingsActivity
import java.io.FileNotFoundException
import com.letoy.agent.android.core.prefs.AuthorizedKeys
import com.letoy.agent.android.core.prefs.ConnPrefs
import com.letoy.agent.android.runtime.ProotRuntime
import com.letoy.agent.android.runtime.RuntimeState
import com.letoy.agent.android.runtime.daemon.SshDaemon
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.runtime.install.RuntimeUpdate

/**
 * 电脑经 adb 接入的对外入口（见 docs/adb-attach.md）。
 * 原型是有序广播 receiver + setResultData，但本机 One UI/Android 16 的
 * am broadcast 不回显 resultData，脚本侧拿不到结果——换成 content provider：
 * content call 是同步 IPC，shell 的 content 命令直接打印返回 Bundle。
 *
 * 安全：exported + android:permission="android.permission.DUMP"（保护级别
 * signature|privileged|development，第三方 App 拿不到，adb shell 有）；
 * 信任根 = adb 授权本身（能 adb shell 的人本就权限更大，没有扩大信任面）。
 *
 * 主路（免痕）：电脑 `adb shell -t "content read --uri content://…remote/attach | sh [-s cli]"`
 *   → openFile(/attach) 吐出手机侧脚本 → 脚本调 pty-open / pty-resize / pty-close，
 *   数据走 openFile(/pty/<id>/out|in) 两根管道（[AdbPtyBridge]）。电脑上不写任何文件。
 *
 * 其余 op（--method）：status（只读）｜attach（加公钥+开 sshd，进阶手动 ssh 用，
 * 电脑侧自备公钥、自己管 ssh 配置）｜ssh-off｜adb-ensure｜runtime-update。
 * 返回 Bundle 的 result 键：status 行（rootfs=ok workerd=x ssh=on port=8023
 * hostkey=SHA256:…）或 runtime=down / err=<原因>。
 */
class RemoteProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context?.applicationContext ?: return bundle("err=no-context")
        val result = when (method) {
            "status" -> statusLine(ctx)
            "attach" -> attach(ctx, extras?.getString("pubkey") ?: "", arg ?: "pc")
            "ssh-off" -> {
                ConnPrefs.setSshEnabled(ctx, false)
                SshDaemon.stop()
                "ssh=off"
            }
            // 手动触发本机 ADB 自连（诊断口：设置页「修复」同款，返回触发前状态）
            "adb-ensure" -> {
                val before = RuntimeState.adb
                com.letoy.agent.android.runtime.adb.AdbSetup.ensure(ctx, "manual")
                "adb-ensure fired (was: ${if (before.isBlank()) "blank" else before})"
            }
            // 运行时 OTA（shell 侧触发下载安装+健康握手）。异步起，
            // 进度与结论走 status 的 upd= 段轮询——content call 不适合挂几分钟
            "runtime-update" -> {
                if (RuntimeUpdate.running) "upd=already-running"
                else {
                    Thread { RuntimeUpdate.update(ctx) { } }.start()
                    "upd=started"
                }
            }
            // adb 免痕接入（docs/adb-attach.md）：手机侧脚本开 PTY 会话 / 报尺寸 / 关会话；
            // 数据面走 openFile 的两根管道。arg 用空格分隔（--extra 在老系统上没有）
            "pty-open" -> {
                val a = (arg ?: "").trim().split(Regex("\\s+"))
                val mode = if (a.getOrNull(0) == "cli") "cli" else "shell"
                val r = AdbPtyBridge.open(ctx, mode, a.getOrNull(1)?.toIntOrNull() ?: 100,
                    a.getOrNull(2)?.toIntOrNull() ?: 40)
                if (r.startsWith("id=")) notifyAdbAttach(ctx, mode)
                r
            }
            "pty-resize" -> {
                val a = (arg ?: "").trim().split(Regex("\\s+"))
                val cols = a.getOrNull(1)?.toIntOrNull()
                val rows = a.getOrNull(2)?.toIntOrNull()
                if (cols == null || rows == null) "err=bad-size" else AdbPtyBridge.resize(a[0], cols, rows)
            }
            "pty-close" -> AdbPtyBridge.close((arg ?: "").trim())
            else -> "err=unknown-op"
        }
        return bundle(result)
    }

    private fun bundle(result: String) = Bundle().apply { putString("result", result) }

    /** 只读状态行（电脑脚本判断双端健康 + 固定 known_hosts 用）。
     *  workerd 判定以进程活着为准：hello 快照会被页面生命周期清掉（null 不代表没在跑） */
    private fun statusLine(ctx: Context): String {
        val rootfs = if (ProotRuntime.isReady(ctx)) "ok" else "missing"
        val workerd = if (WorkerDaemon.isAlive()) {
            RuntimeState.hello?.let {
                runCatching { org.json.JSONObject(it).optString("workerd") }.getOrNull()
            } ?: "starting"
        } else "down"
        val ssh = if (SshDaemon.isAlive()) "on" else if (ConnPrefs.sshEnabled(ctx)) "starting" else "off"
        val hostkey = SshDaemon.hostKeyFingerprint(ctx) ?: "?"
        // adb 段：RuntimeState.adb 是 AdbSetup.settle() 写的进程内快照（空=没跑过/已退出）
        val adb = RuntimeState.adb.ifBlank { "idle" }
        // upd 段：runtime-update op 的进度（running）与结论（err:… / ok）
        val upd = if (RuntimeUpdate.running) "running"
        else RuntimeUpdate.lastError?.let { "err:" + it.replace(' ', '_').take(60) } ?: "ok"
        return "rootfs=$rootfs workerd=$workerd ssh=$ssh port=${SshDaemon.PORT} hostkey=$hostkey adb=$adb upd=$upd"
    }

    /** 加公钥 → 打开 SSH 开关 → 起 sshd；每次写入都发通知（被偷偷加钥匙也能看到）。
     *  同步执行：content call 无广播那种 10s 调度超时，sshd 首启 keygen 几秒可等 */
    private fun attach(ctx: Context, pubkey: String, label: String): String {
        if (!ProotRuntime.isReady(ctx)) return "runtime=down"
        val parts = pubkey.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size < 2) return "err=bad-pubkey(got=${pubkey.take(60)})"
        when (AuthorizedKeys.add(ctx, parts[0], parts[1], label)) {
            null -> return "err=bad-pubkey"
            true -> notifyKeyAdded(ctx, label, AuthorizedKeys.fingerprint(parts[0], parts[1]))
            false -> Unit // 已存在，幂等成功
        }
        ConnPrefs.setSshEnabled(ctx, true)
        return if (SshDaemon.start(ctx)) statusLine(ctx)
        else "err=sshd-failed: ${SshDaemon.logTail(2).replace('\n', ' ')}"
    }

    private fun notifyKeyAdded(ctx: Context, label: String, fingerprint: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        nm.createNotificationChannel(
            NotificationChannel(KEY_CHANNEL, ctx.getString(R.string.key_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        // 设置页压在聊天页上开（AppNav）：不叠第二个设置页，返回落到聊天
        val pi = AppNav.pendingOver(ctx, 0, Intent(ctx, SettingsActivity::class.java))
        nm.notify(
            KEY_NOTIFY_ID,
            android.app.Notification.Builder(ctx, KEY_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_letoy)
                .setContentTitle(ctx.getString(R.string.key_added_title))
                .setContentText(ctx.getString(R.string.key_added_text, label, fingerprint))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build(),
        )
    }

    /**
     * adb 免痕接入的数据面（`content read` / `content write` 走这里，权限同样是 DUMP）：
     *   /attach            r  手机侧连接脚本（assets/attach/letoy-attach.sh）——电脑上
     *                         `adb shell -t "content read --uri …/attach | sh"` 现取现跑，不落盘
     *   /pty/<id>/out      r  会话输出管道
     *   /pty/<id>/in       w  会话输入管道
     */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context?.applicationContext ?: throw FileNotFoundException("no context")
        val seg = uri.pathSegments
        val write = mode.contains('w')
        return when {
            seg == listOf("attach") && !write -> pipeBytes(
                // 脚本里的 authority 不能写死主包名：.dev 包的 applicationId 带后缀，
                // Manifest 用的是 ${applicationId}.remote，必须按当前包名替换。
                ctx.assets.open(ATTACH_SCRIPT).use { it.readBytes() }
                    .toString(Charsets.UTF_8)
                    .replace("com.letoy.agent.android", ctx.packageName)
                    .toByteArray(Charsets.UTF_8))
            seg.size == 3 && seg[0] == "pty" && seg[2] == "out" && !write -> AdbPtyBridge.openOut(seg[1])
            seg.size == 3 && seg[0] == "pty" && seg[2] == "in" && write -> AdbPtyBridge.openIn(seg[1])
            else -> throw FileNotFoundException("unsupported: ${uri.path} ($mode)")
        }
    }

    /** 字节写进管道交出读端（asset 可能被 APK 压缩，拿不到直接的 fd） */
    private fun pipeBytes(bytes: ByteArray): ParcelFileDescriptor {
        val (r, w) = ParcelFileDescriptor.createPipe()
        Thread {
            ParcelFileDescriptor.AutoCloseOutputStream(w).use { runCatching { it.write(bytes) } }
        }.apply { isDaemon = true }.start()
        return r
    }

    /** 每次有电脑经 adb 开会话都发一条通知：设备持有人能看到何时有外部接入 */
    private fun notifyAdbAttach(ctx: Context, mode: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        nm.createNotificationChannel(
            NotificationChannel(KEY_CHANNEL, ctx.getString(R.string.key_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        nm.notify(
            ADB_NOTIFY_ID,
            android.app.Notification.Builder(ctx, KEY_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_letoy)
                .setContentTitle(ctx.getString(R.string.adb_attach_notify_title))
                .setContentText(ctx.getString(
                    if (mode == "cli") R.string.adb_attach_notify_cli else R.string.adb_attach_notify_shell))
                .setAutoCancel(true)
                .build(),
        )
    }

    // call() 与 openFile() 之外的数据接口不开放（provider 已按 DUMP 保护，这里仍然一律拒绝）
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = 0
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun getType(uri: Uri): String? = null

    companion object {
        const val AUTHORITY = com.letoy.agent.android.BuildConfig.APPLICATION_ID + ".remote"
        private const val KEY_CHANNEL = "conn-keys"
        private const val KEY_NOTIFY_ID = 11
        private const val ADB_NOTIFY_ID = 12
        private const val ATTACH_SCRIPT = "attach/letoy-attach.sh"

        /** 电脑上（已 adb 连上手机）运行的一行命令；设置页「复制」与文档同源。
         *  外层双引号、里面无 $ 与单引号：bash/zsh/fish/PowerShell/cmd 原样可用 */
        fun hostCommand(mode: String): String =
            "adb shell -t \"content read --uri content://$AUTHORITY/attach | sh" +
                (if (mode == "cli") " -s cli" else "") + "\""
    }
}
