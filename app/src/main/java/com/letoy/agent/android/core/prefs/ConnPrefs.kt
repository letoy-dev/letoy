package com.letoy.agent.android.core.prefs

import android.content.Context
import java.io.File
import java.security.MessageDigest
import android.util.Base64
import com.letoy.agent.android.runtime.ProotRuntime

/**
 * 「连接」相关持久化：SSH 开关 + authorized_keys 管理。
 * 公钥的单一事实源是 roothome/.ssh/authorized_keys（bind 到容器 /root/.ssh），
 * 设置页列表/增删都直接操作该文件，不另存元数据（label 写在公钥行注释里）。
 */
object ConnPrefs {
    private const val FILE = "letoy"

    fun sshEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("sshEnabled", false)

    fun setSshEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("sshEnabled", on).apply()
    }

    /** 开发者选项（0.42）：设置「关于 → App 版本」连点 7 下打开；SSH 进阶接入收在里面 */
    fun devMode(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("devMode", false)

    fun setDevMode(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("devMode", on).apply()
    }
}

/** authorized_keys 文件操作（RemoteReceiver 写、设置页读写展示） */
object AuthorizedKeys {
    /** letoy 注入的公钥行注释前缀：`letoy-<label>`，解析时还原 label */
    private const val LABEL_PREFIX = "letoy-"

    fun file(ctx: Context): File = File(File(ProotRuntime.ensureRootHome(ctx), ".ssh"), "authorized_keys")

    /** 确保文件与目录存在（首启 roothome 里还没有 .ssh 时） */
    fun ensure(ctx: Context): File = file(ctx).apply {
        parentFile?.mkdirs()
        if (!exists()) createNewFile()
    }

    data class Entry(val type: String, val key: String, val label: String, val fingerprint: String)

    fun list(ctx: Context): List<Entry> =
        ensure(ctx).readLines().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 2 || parts[0].startsWith("#")) return@mapNotNull null
            val label = parts.getOrNull(2)?.removePrefix(LABEL_PREFIX) ?: ""
            Entry(parts[0], parts[1], label, fingerprint(parts[0], parts[1]))
        }

    /**
     * 追加公钥（按 key 段去重）。校验 type 与 key 格式；返回 null=校验失败，false=已存在，true=已写入。
     */
    fun add(ctx: Context, type: String, key: String, label: String): Boolean? {
        if (!validType(type) || !validKey(key)) return null
        if (list(ctx).any { it.key == key }) return false
        val comment = LABEL_PREFIX + label.replace(Regex("\\s+"), "_").ifEmpty { "pc" }
        ensure(ctx).appendText("$type $key $comment\n")
        return true
    }

    /** 按指纹删除（按每行解析出的 key/指纹匹配，兼容无 letoy- 前缀、无注释或含多空格的公钥行）；返回是否删了行 */
    fun remove(ctx: Context, fingerprint: String): Boolean {
        val lines = ensure(ctx).readLines()
        var removed = false
        val kept = lines.filter { line ->
            val parts = line.trim().split(Regex("\\s+"))
            val match = parts.size >= 2 && !parts[0].startsWith("#") &&
                fingerprint(parts[0], parts[1]) == fingerprint
            if (match) removed = true
            !match
        }
        if (!removed) return false
        // 清空时不能写 "\n"（sshd 会当坏行解析）；joinToString 的 postfix 对空表也会拼上
        ensure(ctx).writeText(if (kept.isEmpty()) "" else kept.joinToString("\n", postfix = "\n"))
        return true
    }

    /** SSH 公钥指纹：SHA256(base64(key))，OpenSSH 格式（无填充 =） */
    fun fingerprint(type: String, key: String): String = runCatching {
        val digest = MessageDigest.getInstance("SHA-256").digest(Base64.decode(key, Base64.DEFAULT))
        "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING).trimEnd('=')
    }.getOrElse { "?" }

    private fun validType(t: String) =
        t in setOf(
            "ssh-ed25519", "sk-ssh-ed25519@openssh.com", "ecdsa-sha2-nistp256",
            "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "sk-ecdsa-sha2-nistp256@openssh.com",
        ) || (t == "ssh-rsa" && true) // rsa key 长度在 fingerprint 解码后才能看，这里先放行类型

    /** key 段长度按类型：ed25519 公钥 base64 只有 ~68 字符（512bit），门槛不能一刀切 80+ */
    private fun validKey(k: String): Boolean =
        k.length >= 60 && runCatching { Base64.decode(k, Base64.DEFAULT).size >= 30 }.getOrDefault(false)
}
