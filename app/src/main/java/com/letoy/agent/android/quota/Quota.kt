package com.letoy.agent.android.quota

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.floor
import kotlin.math.roundToInt
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.R

/*
 * Provider 余量（workerd 协议 14 GET /quota，docs/provider-quota.md）在 App 侧的口径。
 *
 * workerd 把各家五花八门的计费归成三种显示（App 只认这三种，不按厂商分支）：
 *  · windows：额度窗口——Claude/Codex 订阅、GLM/Kimi/MiniMax 等 Coding Plan，
 *    每个窗口一个「已用百分比 + 重置时间」，标签统一 5h / 7d / 30d；
 *  · balance：金额余额——DeepSeek、Kimi 开放平台、302.ai、OpenRouter 等；
 *  · packs：不重置的资源包——token 包 / 次数包（剩余量 + 总量 + 到期）；
 *  · none：查不到（接口不提供 / 需要云账号 AK/SK），带原因和本机统计的消耗。
 * 预警线、提醒开关、「这个周期提醒过了」都存在 App 偏好里（workerd 只管查）。
 */

data class QuotaWindow(val id: String, val label: String, val usedPct: Double, val resetsAt: Long?,
    val used: Double? = null, val limit: Double? = null, val unit: String = "") {
    val leftPct get() = (100 - usedPct).coerceIn(0.0, 100.0)
    fun expired(now: Long) = resetsAt != null && resetsAt <= now
}

data class QuotaBalance(val total: Double, val currency: String, val toppedUp: Double? = null,
    val granted: Double? = null, val available: Boolean = true)

/** 资源包：unit = tokens | requests | money；total null = 接口只给了剩余量 */
data class QuotaPack(val name: String, val remaining: Double, val total: Double?, val unit: String, val expiresAt: Long?)

data class LocalUsage(val todayTokens: Long, val todayTurns: Int, val weekTokens: Long, val weekTurns: Int)

data class Quota(
    /** windows | balance | packs | none | error | pending */
    val kind: String,
    val plan: String? = null,
    val windows: List<QuotaWindow> = emptyList(),
    val balance: QuotaBalance? = null,
    val packs: List<QuotaPack> = emptyList(),
    val local: LocalUsage? = null,
    /** none 时为什么查不到 / error 时的原因（已是给人看的中文句子） */
    val reason: String? = null,
    /** 本次刷新失败、显示的是上次成功的旧值 */
    val stale: Boolean = false,
    val fetchedAt: Long? = null,
    /** 官网用量页（查不到时给「去官网查看」） */
    val consoleUrl: String? = null,
)

/** /quota 的一行：一个额度来源。key = login:<worker> 或 provider:<id>（同一把 Key 多个 Worker 复用时各占一行） */
data class QuotaItem(val key: String, val worker: String, val providerId: String?, val name: String,
    val source: String, val active: Boolean, val quota: Quota)

enum class QuotaLevel { OK, LOW, OUT, NONE }

/** org.json 的 optString 遇到 JSON null 回字符串 "null"：null/缺失/空串一律当没有 */
private fun JSONObject.optStr(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }

private fun JSONObject.optDoubleOrNull(k: String): Double? =
    if (has(k) && !isNull(k)) optDouble(k).takeIf { !it.isNaN() } else null

private fun JSONObject.optLongOrNull(k: String): Long? =
    if (has(k) && !isNull(k)) optLong(k).takeIf { it > 0 } else null

internal fun parseQuota(o: JSONObject?): Quota {
    if (o == null) return Quota("pending")
    val windows = buildList {
        val a = o.optJSONArray("windows") ?: JSONArray()
        for (i in 0 until a.length()) {
            val w = a.optJSONObject(i) ?: continue
            val used = w.optDoubleOrNull("usedPct") ?: continue
            add(QuotaWindow(w.optString("id"), w.optString("label").ifBlank { w.optString("id") }, used,
                w.optLongOrNull("resetsAt"), w.optDoubleOrNull("used"), w.optDoubleOrNull("limit"), w.optString("unit")))
        }
    }
    val balance = o.optJSONObject("balance")?.let { b ->
        val total = b.optDoubleOrNull("total") ?: return@let null
        QuotaBalance(total, b.optString("currency").ifBlank { "CNY" }, b.optDoubleOrNull("toppedUp"),
            b.optDoubleOrNull("granted"), b.optBoolean("available", true))
    }
    val packs = buildList {
        val a = o.optJSONArray("packs") ?: JSONArray()
        for (i in 0 until a.length()) {
            val p = a.optJSONObject(i) ?: continue
            val rem = p.optDoubleOrNull("remaining") ?: continue
            add(QuotaPack(p.optStr("name") ?: "", rem, p.optDoubleOrNull("total"), p.optStr("unit") ?: "tokens",
                p.optLongOrNull("expiresAt")))
        }
    }
    val local = o.optJSONObject("local")?.let { l ->
        val t = l.optJSONObject("today") ?: JSONObject()
        val w = l.optJSONObject("week") ?: JSONObject()
        LocalUsage(t.optLong("tokens"), t.optInt("turns"), w.optLong("tokens"), w.optInt("turns"))
    }
    return Quota(o.optString("kind").ifBlank { "none" }, o.optStr("plan"),
        windows, balance, packs, local,
        o.optStr("reason") ?: o.optStr("error"),
        o.optBoolean("stale"), o.optLongOrNull("fetchedAt"), o.optStr("consoleUrl"))
}

internal fun parseQuotaItems(arr: JSONArray?): List<QuotaItem> = buildList {
    if (arr == null) return@buildList
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val key = o.optString("key").takeIf { it.isNotBlank() } ?: continue
        add(QuotaItem(key, o.optString("worker"), o.optStr("providerId"),
            o.optString("name").ifBlank { key }, o.optString("source").ifBlank { "provider" },
            o.optBoolean("active"), parseQuota(o.optJSONObject("quota"))))
    }
}

// ———————————————————————— 显示口径 ————————————————————————

/** 「¥23.5」「$8.4」「¥120」：两位小数去尾零，≥100 取整 */
internal fun money(currency: String, v: Double): String {
    val symbol = when (currency.uppercase(Locale.US)) {
        "CNY", "RMB" -> "¥"
        "USD" -> "$"
        else -> "$currency "
    }
    val s = if (kotlin.math.abs(v) >= 100) v.roundToInt().toString()
        else String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
    return symbol + s
}

/** token/次数的短写：1.2M、312K、980 */
internal fun shortCount(v: Double): String = when {
    v >= 1e9 -> String.format(Locale.US, "%.1fB", v / 1e9)
    v >= 1e6 -> String.format(Locale.US, "%.1fM", v / 1e6)
    v >= 1e4 -> "${(v / 1e3).roundToInt()}K"
    v >= 1e3 -> String.format(Locale.US, "%.1fK", v / 1e3)
    else -> floor(v).toLong().toString()
}.replace(".0", "")

/** 预警线显示：12.5 → 12.5，20.0 → 20 */
internal fun lineNum(v: Double): String =
    if (v == floor(v)) v.toLong().toString() else String.format(Locale.US, "%.1f", v).trimEnd('0').trimEnd('.')

/** 百分比显示：整数（62.4 → 62）；剩一点点但不到 1% 时给 1，别显示成「剩 0%」却还能用 */
internal fun pctInt(left: Double): Int = when {
    left <= 0 -> 0
    left < 1 -> 1
    else -> floor(left).toInt()
}

object QuotaPrefs {
    private const val FILE = "quota"
    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 不提醒 */
    const val OFF = -1.0

    /** 默认预警线：窗口 / 资源包按剩余百分比，余额按金额（人民币 10、美元 1.5） */
    fun defaultLine(q: Quota): Double = when (q.kind) {
        "balance" -> if (q.balance?.currency.equals("USD", true)) 1.5 else 10.0
        "packs" -> 10.0
        else -> 20.0
    }

    fun line(ctx: Context, key: String, q: Quota): Double =
        sp(ctx).getFloat("line_$key", Float.NaN).toDouble().takeIf { !it.isNaN() } ?: defaultLine(q)

    fun setLine(ctx: Context, key: String, v: Double) {
        sp(ctx).edit().putFloat("line_$key", v.toFloat()).apply()
    }

    fun notifyLow(ctx: Context) = sp(ctx).getBoolean("notify_low", true)
    fun notifyOut(ctx: Context) = sp(ctx).getBoolean("notify_out", true)
    fun showBadge(ctx: Context) = sp(ctx).getBoolean("show_badge", true)
    fun set(ctx: Context, name: String, on: Boolean) { sp(ctx).edit().putBoolean(name, on).apply() }

    internal fun notified(ctx: Context, key: String) = sp(ctx).getString("sent_$key", null)
    internal fun setNotified(ctx: Context, key: String, v: String?) {
        sp(ctx).edit().apply { if (v == null) remove("sent_$key") else putString("sent_$key", v) }.apply()
    }
}

/** 窗口里最紧的那个（剩得最少的，已过重置点的不算——那是旧值） */
internal fun Quota.tightest(now: Long): QuotaWindow? =
    windows.filter { !it.expired(now) }.minByOrNull { it.leftPct }

/** 资源包按单位合计（取第一个单位；混单位时只看第一种） */
internal fun Quota.packSum(): Triple<Double, Double?, String>? {
    val unit = packs.firstOrNull()?.unit ?: return null
    val same = packs.filter { it.unit == unit }
    val total = if (same.all { it.total != null }) same.sumOf { it.total!! } else null
    return Triple(same.sumOf { it.remaining }, total, unit)
}

/** 灰/橙/红：低于预警线 = LOW，归零 = OUT；查不到 = NONE */
internal fun QuotaItem.level(ctx: Context, now: Long = System.currentTimeMillis()): QuotaLevel =
    quota.level(QuotaPrefs.line(ctx, key, quota), now)

internal fun Quota.level(line: Double, now: Long): QuotaLevel = when (kind) {
    "windows" -> tightest(now)?.let { w ->
        when {
            w.leftPct <= 0.0 -> QuotaLevel.OUT
            line >= 0 && w.leftPct < line -> QuotaLevel.LOW
            else -> QuotaLevel.OK
        }
    } ?: QuotaLevel.NONE
    "balance" -> balance?.let { b ->
        when {
            !b.available || b.total <= 0.0 -> QuotaLevel.OUT
            line >= 0 && b.total < line -> QuotaLevel.LOW
            else -> QuotaLevel.OK
        }
    } ?: QuotaLevel.NONE
    "packs" -> packSum()?.let { (rem, total, _) ->
        when {
            rem <= 0.0 -> QuotaLevel.OUT
            line >= 0 && total != null && total > 0 && rem / total * 100 < line -> QuotaLevel.LOW
            else -> QuotaLevel.OK
        }
    } ?: QuotaLevel.NONE
    else -> QuotaLevel.NONE
}

// ———————————————————————— 进程级数据 + 提醒 ————————————————————————

/** 一条要提醒的事（前台 = 聊天页横幅，后台 = 系统通知） */
data class QuotaAlert(val key: String, val worker: String, val level: QuotaLevel, val title: String, val body: String)

/**
 * 余量的进程级单例：聊天页顶栏、抽屉 Worker 浮窗、设置页都读这一份。
 * 数据来源两条：主动 GET /quota（打开页面/浮窗、点刷新），被动 /events 的 quota.changed
 * （workerd 每轮结束后顺手刷新当前那家，变了才推）。每次更新都过一遍 [evaluate]：
 * 从预警线以上跌到以下提醒一次，归零再提醒一次，同一周期不重复；回到线上清零重新计。
 */
object QuotaHub {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "letoy-quota").apply { isDaemon = true } }

    var items by mutableStateOf(listOf<QuotaItem>())
        private set
    var refreshing by mutableStateOf(false)
        private set
    /** 在途的强制刷新数（几次刷新交叠时，最后一次结束才停转圈） */
    private var forcing = 0
    /** 主聊天页正在前台（ChatPage 维护）：只有这时提醒才走横幅，否则发系统通知 */
     var chatResumed = false
    /** 最近一次整包拉取的时间（「x 分钟前刷新」） */
    var loadedAt by mutableStateOf(0L)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    /** 前台横幅（聊天页顶栏下）；点 ✕ / 发消息就清掉 */
    var banner by mutableStateOf<QuotaAlert?>(null)
    /** workerd 不支持 /quota（老版本）：整块隐藏 */
    var unsupported by mutableStateOf(false)
        private set
    /** 改了预警线等偏好：只为让读偏好的界面重组 */
    var prefsRev by mutableStateOf(0)
        private set

    fun bumpPrefs(ctx: Context) {
        prefsRev++
        evaluate(ctx.applicationContext, items)
    }

    /** 当前 Worker 现在用的那家（顶栏小标签、抽屉每行） */
    fun forWorker(worker: String): QuotaItem? = items.firstOrNull { it.worker == worker && it.active }

    /** [force]=true 让 workerd 绕过缓存去问厂商（它自己还有 1 分钟防抖）；[key] 只刷一家 */
    fun refresh(ctx: Context, force: Boolean = false, key: String? = null) {
        val app = ctx.applicationContext
        if (force) { forcing++; refreshing = true }
        io.execute {
            val r = runCatching {
                val q = buildList {
                    if (force) add("refresh=1")
                    if (key != null) add("key=" + java.net.URLEncoder.encode(key, "UTF-8"))
                }.joinToString("&")
                val raw = UdsClient.get(WorkerDaemon.socketFile(app), "/quota" + if (q.isEmpty()) "" else "?$q",
                    timeoutMs = if (force) 30_000 else 8_000)
                val parsed = parseQuotaItems(JSONObject(raw).optJSONArray("items"))
                val installed = runCatching {
                    com.letoy.agent.android.runtime.install.WorkerPacks.installed(app).keys
                }.getOrDefault(emptySet<String>())
                parsed to installed
            }
            main.post {
                if (force) { forcing = (forcing - 1).coerceAtLeast(0); refreshing = forcing > 0 }
                r.onSuccess { (list, installed) ->
                    unsupported = false
                    loadError = null
                    apply(app, if (key == null) list else merge(items, list), installed)
                    if (key == null) loadedAt = System.currentTimeMillis()
                }.onFailure { e ->
                    if ((e as? com.letoy.agent.android.runtime.daemon.UdsException)?.http == "404") unsupported = true
                    else loadError = e.message ?: e.javaClass.simpleName
                }
            }
        }
    }

    /** /events 的 quota.changed（主线程调） */
    fun onEvent(ctx: Context, j: JSONObject) {
        val list = parseQuotaItems(j.optJSONArray("items"))
        if (list.isEmpty()) return
        val app = ctx.applicationContext
        val partial = j.optBoolean("partial")
        io.execute {
            val installed = runCatching {
                com.letoy.agent.android.runtime.install.WorkerPacks.installed(app).keys
            }.getOrDefault(emptySet<String>())
            main.post {
                unsupported = false
                loadError = null
                apply(app, if (partial) merge(items, list) else list, installed)
            }
        }
    }

    private fun merge(old: List<QuotaItem>, upd: List<QuotaItem>): List<QuotaItem> {
        val byKey = upd.associateBy { it.key }
        val merged = old.map { byKey[it.key] ?: it }
        return merged + upd.filter { u -> old.none { it.key == u.key } }
    }

    private fun apply(ctx: Context, list: List<QuotaItem>, installed: Set<String>) {
        // 只留「真加过的」：CLI 订阅类条目跟着已装 worker 走，没装的（比如只装了 dsh 时的
        // Claude/Codex）不显示；provider 条目只会在配了 provider 时才有
        val visible = list.filter { it.providerId != null || it.worker in installed }
        items = visible
        evaluate(ctx, visible)
    }

    /** 跌破提醒：只看各 Worker 正在用的那家（没在用的跌了也不吵，设置页里照样标色） */
    private fun evaluate(ctx: Context, list: List<QuotaItem>) {
        val now = System.currentTimeMillis()
        for (it in list) {
            if (!it.active || it.quota.stale) continue
            val level = it.level(ctx, now)
            val cycle = when (it.quota.kind) {
                // 窗口按「最紧那个窗口 + 重置点（10 分钟粒度，防各家秒级抖动）」算一个周期
                "windows" -> it.quota.tightest(now)?.let { w -> w.id + "@" + ((w.resetsAt ?: 0L) / 600_000) } ?: "w"
                else -> it.quota.kind
            }
            val sent = QuotaPrefs.notified(ctx, it.key)
            when (level) {
                QuotaLevel.OK -> if (sent != null) QuotaPrefs.setNotified(ctx, it.key, null)
                QuotaLevel.NONE -> {}
                QuotaLevel.LOW -> if (sent != "LOW|$cycle" && sent != "OUT|$cycle") {
                    QuotaPrefs.setNotified(ctx, it.key, "LOW|$cycle")
                    if (QuotaPrefs.notifyLow(ctx)) alert(ctx, it, level, now)
                }
                QuotaLevel.OUT -> if (sent != "OUT|$cycle") {
                    QuotaPrefs.setNotified(ctx, it.key, "OUT|$cycle")
                    if (QuotaPrefs.notifyOut(ctx)) alert(ctx, it, level, now)
                }
            }
        }
    }

    private fun alert(ctx: Context, item: QuotaItem, level: QuotaLevel, now: Long) {
        val a = QuotaText.alert(ctx, item, level, now)
        if (chatResumed) banner = a else QuotaNotify.show(ctx, a)
    }
}

/** 文案（Context 版，通知/横幅用；Compose 里走 stringResource 的同名函数在 ui/QuotaUi.kt） */
object QuotaText {
    /** 「2 小时 14 分后重置」「4 天 6 时后重置」「即将重置」 */
    fun resetIn(ctx: Context, ms: Long): String {
        val m = (ms + 59_999) / 60_000
        return when {
            m >= 2880 -> ctx.getString(R.string.quota_reset_days_fmt, (m / 1440).toInt(), (m % 1440 / 60).toInt())
            m >= 60 -> ctx.getString(R.string.quota_reset_hours_fmt, (m / 60).toInt(), (m % 60).toInt())
            m > 1 -> ctx.getString(R.string.quota_reset_mins_fmt, m.toInt())
            else -> ctx.getString(R.string.quota_reset_soon)
        }
    }

    /** 顶栏/抽屉小标签上的字 */
    fun headline(ctx: Context, q: Quota, level: QuotaLevel, now: Long): String = when (q.kind) {
        "windows" -> q.tightest(now)?.let { w ->
            if (level == QuotaLevel.OUT) ctx.getString(R.string.quota_window_out_fmt, w.label)
            else ctx.getString(R.string.quota_window_left_fmt, w.label, pctInt(w.leftPct))
        } ?: ctx.getString(R.string.quota_window_reset)
        "balance" -> q.balance?.let { b ->
            val s = money(b.currency, b.total)
            if (level == QuotaLevel.OUT) ctx.getString(R.string.quota_balance_out_fmt, s) else s
        } ?: "—"
        "packs" -> q.packSum()?.let { (rem, _, unit) ->
            ctx.getString(if (unit == "requests") R.string.quota_pack_req_left_fmt else R.string.quota_pack_tok_left_fmt,
                shortCount(rem))
        } ?: "—"
        else -> "—"
    }

    fun alert(ctx: Context, item: QuotaItem, level: QuotaLevel, now: Long): QuotaAlert {
        val q = item.quota
        val out = level == QuotaLevel.OUT
        val (title, body) = when (q.kind) {
            "windows" -> {
                val w = q.tightest(now)
                val label = w?.label ?: ""
                val reset = w?.resetsAt?.let { resetIn(ctx, it - now) } ?: ""
                if (out) ctx.getString(R.string.quota_alert_window_out_fmt, item.name, label) to
                    ctx.getString(R.string.quota_alert_window_out_body_fmt, reset)
                else ctx.getString(R.string.quota_alert_window_low_fmt, item.name, label, pctInt(w?.leftPct ?: 0.0)) to
                    ctx.getString(R.string.quota_alert_low_body_fmt, reset)
            }
            "balance" -> {
                val s = q.balance?.let { money(it.currency, it.total) } ?: ""
                if (out) ctx.getString(R.string.quota_alert_balance_out_fmt, item.name) to
                    ctx.getString(R.string.quota_alert_balance_out_body_fmt, s)
                else ctx.getString(R.string.quota_alert_balance_low_fmt, item.name, s) to
                    ctx.getString(R.string.quota_alert_low_body_fmt, "")
            }
            else -> {
                val left = headline(ctx, q, level, now)
                if (out) ctx.getString(R.string.quota_alert_pack_out_fmt, item.name) to
                    ctx.getString(R.string.quota_alert_balance_out_body_fmt, "")
                else ctx.getString(R.string.quota_alert_pack_low_fmt, item.name, left) to
                    ctx.getString(R.string.quota_alert_low_body_fmt, "")
            }
        }
        // 没有重置时间时占位为空：去掉开头残留的标点/空格
        return QuotaAlert(item.key, item.worker, level, title, body.trim().trimStart('。', '.', ' '))
    }
}

/** 系统通知：独立「余量提醒」渠道（用户可在系统设置里单独关），按额度来源分条，点开进余量页 */
object QuotaNotify {
    private const val CHANNEL = "quota"
    private const val ID = 4

    fun show(ctx: Context, a: QuotaAlert) {
        val c = ctx.applicationContext
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, c.getString(R.string.quota_notify_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val pi = AppNav.pendingOver(c, a.key.hashCode(), Intent(c, QuotaActivity::class.java).putExtra("key", a.key))
        nm.notify(a.key, ID, Notification.Builder(c, CHANNEL)
            .setContentTitle(a.title)
            .setContentText(a.body)
            .setStyle(Notification.BigTextStyle().bigText(a.body))
            .setSmallIcon(R.drawable.ic_stat_letoy)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build())
    }
}
