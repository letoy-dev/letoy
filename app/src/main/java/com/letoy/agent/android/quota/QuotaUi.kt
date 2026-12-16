package com.letoy.agent.android.quota

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import android.content.Intent
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.R
import com.letoy.agent.android.ui.theme.floatingColor
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.layout.boundsInWindow
import com.letoy.agent.android.chat.ChatState
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.PillBadge
import com.letoy.agent.android.ui.StatusBadge

/*
 * 余量的界面零件（设计稿 docs/provider-quota.md §界面）：顶栏/抽屉共用的小标签、点开的详情卡、
 * 前台横幅、设置页的一行。颜色三态：灰 = 高于预警线、橙 = 低于预警线、红 = 用完；查不到「—」描边。
 */

/** 每分钟走一格的「现在」：倒计时、「x 分钟前」跟着动 */
@Composable
internal fun rememberMinuteClock(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) { delay(60_000); now = System.currentTimeMillis() }
    }
    return now
}

@Immutable
internal data class QuotaTone(val fg: Color, val bg: Color, val bar: Color)

@Composable
internal fun quotaTone(level: QuotaLevel): QuotaTone {
    val cs = MaterialTheme.colorScheme
    val dark = cs.background.luminance() < 0.5f
    return when (level) {
        QuotaLevel.OK -> QuotaTone(cs.onSurfaceVariant, cs.onSurface.copy(alpha = .07f), cs.primary)
        QuotaLevel.LOW -> if (dark) QuotaTone(Color(0xFFFFB868), Color(0xFF3D2C16), Color(0xFFF29A1F))
            else QuotaTone(Color(0xFFB85E00), Color(0xFFFFEFD9), Color(0xFFF29A1F))
        QuotaLevel.OUT -> QuotaTone(cs.error, cs.error.copy(alpha = if (dark) .18f else .10f), cs.error)
        QuotaLevel.NONE -> QuotaTone(cs.outline, Color.Transparent, cs.outline)
    }
}

/** 数据超过这么久没刷新成功：小标签变淡，详情里写「x 分钟前」 */
private const val STALE_MS = 30 * 60_000L

/** 顶栏 / 抽屉 / 设置页共用的余量小标签：「5h 剩 62%」「¥23.5」「—」 */
@Composable
internal fun QuotaBadge(item: QuotaItem, now: Long, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val rev = QuotaHub.prefsRev // 改预警线后重组
    val level = item.level(ctx, now)
    val tone = quotaTone(level)
    val old = item.quota.stale || (item.quota.fetchedAt?.let { now - it > STALE_MS } ?: false)
    // 0.46.128：交给 PillBadge 统一固定高 20dp——原来靠 padding 撑高度，
    // 中文（7d 剩 45%）和纯拉丁（$1.99）的字形高度不同，并排一高一矮。
    PillBadge(
        QuotaText.headline(ctx, item.quota, level, now),
        bg = tone.bg, fg = tone.fg,
        modifier = modifier.alpha(if (old) .55f else 1f),
        bold = true,
        borderColor = if (level == QuotaLevel.NONE) MaterialTheme.colorScheme.outlineVariant else null,
    )
}

@Composable
private fun resetIn(ms: Long): String {
    val m = (ms + 59_999) / 60_000
    return when {
        m >= 2880 -> stringResource(R.string.quota_reset_days_fmt, (m / 1440).toInt(), (m % 1440 / 60).toInt())
        m >= 60 -> stringResource(R.string.quota_reset_hours_fmt, (m / 60).toInt(), (m % 60).toInt())
        m > 1 -> stringResource(R.string.quota_reset_mins_fmt, m.toInt())
        else -> stringResource(R.string.quota_reset_soon)
    }
}

@Composable
internal fun agoText(ms: Long): String {
    val m = ms / 60_000
    return when {
        m < 1 -> stringResource(R.string.quota_ago_now)
        m < 60 -> stringResource(R.string.quota_ago_mins_fmt, m.toInt())
        m < 2880 -> stringResource(R.string.quota_ago_hours_fmt, (m / 60).toInt())
        else -> stringResource(R.string.quota_ago_days_fmt, (m / 1440).toInt())
    }
}

/** 窗口的全名：5 小时窗口 / 7 天窗口 / 30 天窗口（label 里带模型名的原样跟在后面） */
@Composable
private fun windowName(w: QuotaWindow): String {
    val base = when (w.id.substringBefore('-')) {
        "5h" -> stringResource(R.string.quota_window_5h)
        "7d" -> stringResource(R.string.quota_window_7d)
        "30d" -> stringResource(R.string.quota_window_30d)
        "1d" -> stringResource(R.string.quota_window_1d)
        else -> w.label
    }
    val extra = w.label.substringAfter('·', "").trim()
    return if (extra.isNotEmpty()) "$base · $extra" else base
}

/** 一根剩余条：左上窗口名、下面重置倒计时；右侧剩余百分比；条长 = 剩余 */
@Composable
internal fun WindowBar(w: QuotaWindow, line: Double, now: Long, compact: Boolean = false) {
    val expired = w.expired(now)
    val left = w.leftPct
    val level = when {
        expired -> QuotaLevel.NONE
        left <= 0 -> QuotaLevel.OUT
        line >= 0 && left < line -> QuotaLevel.LOW
        else -> QuotaLevel.OK
    }
    val tone = quotaTone(level)
    val outline = MaterialTheme.colorScheme.outline
    Column {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f).padding(end = 6.dp)) {
                Text(if (compact) w.label else windowName(w), style = if (compact) MaterialTheme.typography.labelSmall
                    else MaterialTheme.typography.bodySmall, color = if (compact) outline else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!compact) {
                    val sub = buildList {
                        when {
                            expired -> add(stringResource(R.string.quota_window_reset))
                            w.resetsAt != null -> add(resetIn(w.resetsAt - now))
                        }
                        if (w.used != null && w.limit != null) add(stringResource(
                            if (w.unit == "tokens") R.string.quota_used_tokens_fmt else R.string.quota_used_count_fmt,
                            shortCount(w.used), shortCount(w.limit)))
                    }.joinToString(" · ")
                    if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.labelSmall, color = outline,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(if (expired) "—" else "${pctInt(left)}%",
                style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = when (level) {
                    QuotaLevel.OK -> MaterialTheme.colorScheme.onSurface
                    QuotaLevel.NONE -> outline
                    else -> tone.fg
                })
        }
        Spacer(Modifier.height(if (compact) 3.dp else 5.dp))
        Box(Modifier.fillMaxWidth().height(if (compact) 4.dp else 6.dp).clip(RoundedCornerShape(3.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)) {
            if (!expired && left > 0) Box(Modifier.fillMaxWidth((left / 100).toFloat()).fillMaxHeight()
                .clip(RoundedCornerShape(3.dp)).background(tone.bar))
        }
    }
}

/** 名字后面的灰底小字：「CLI 登录 · Pro」「dsh · API 余额」 */
@Composable
internal fun quotaSubtitle(item: QuotaItem, workerLabel: String): String {
    val q = item.quota
    val src = if (item.source == "login") stringResource(R.string.auth_login) else workerLabel
    val kind = when (q.kind) {
        "windows" -> q.plan ?: stringResource(R.string.quota_kind_windows)
        "balance" -> stringResource(R.string.quota_kind_balance)
        "packs" -> stringResource(R.string.quota_kind_packs)
        "pending" -> stringResource(R.string.quota_fetching)
        else -> stringResource(R.string.quota_kind_none)
    }
    return "$src · $kind"
}

/** agy 的窗口 label 形如「5h · Gemini」；点号后是模型组 */
private fun quotaGroupOf(w: QuotaWindow): String? =
    w.label.substringAfter('·', "").trim().takeIf { it.isNotBlank() }

private fun quotaWindowInGroup(w: QuotaWindow): QuotaWindow =
    w.copy(label = w.label.substringBefore('·').trim().ifBlank { w.label })

/** 详情卡正文（顶栏浮窗、设置页展开共用）：窗口条 / 大号余额 / 资源包 / 查不到说明 + 本机统计 */
@Composable
internal fun QuotaDetailBody(item: QuotaItem, now: Long) {
    val ctx = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val rev = QuotaHub.prefsRev
    val q = item.quota
    val line = QuotaPrefs.line(ctx, item.key, q)
    val outline = MaterialTheme.colorScheme.outline
    when (q.kind) {
        "windows" -> {
            val grouped = q.windows.all { quotaGroupOf(it) != null }
            if (grouped && q.windows.isNotEmpty()) {
                // agy 账号按模型组分池（Gemini / Claude·GPT）：大浮窗里套两个小卡，
                // 每组自己一个标题，避免四条窗口看起来像重复额度。
                val byGroup = q.windows.groupBy { quotaGroupOf(it)!! }
                val order = listOf("Gemini", "Claude/GPT")
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    byGroup.entries.sortedBy {
                        val i = order.indexOf(it.key)
                        if (i >= 0) i else 100
                    }.forEach { (group, windows) ->
                        Column(Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(group, style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            windows.forEach { WindowBar(quotaWindowInGroup(it), line, now) }
                        }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
                    q.windows.forEach { WindowBar(it, line, now) }
                }
            }
        }
        "balance" -> q.balance?.let { b ->
            val level = q.level(line, now)
            Text(money(b.currency, b.total), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                color = if (level == QuotaLevel.OK) MaterialTheme.colorScheme.onSurface else quotaTone(level).fg)
            val parts = buildList {
                if (!b.available) add(stringResource(R.string.quota_unavailable))
                if (b.toppedUp != null && b.granted != null) add(stringResource(R.string.quota_balance_split_fmt,
                    money(b.currency, b.toppedUp), money(b.currency, b.granted)))
            }
            if (parts.isNotEmpty()) Text(parts.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = outline)
        }
        "packs" -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val sum = q.packSum()
            if (sum != null) Text(QuotaText.headline(ctx, q, q.level(line, now), now),
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            q.packs.forEach { p ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name.ifBlank { stringResource(R.string.quota_kind_packs) }, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        p.expiresAt?.let {
                            Text(stringResource(R.string.quota_expires_fmt, java.text.SimpleDateFormat("yyyy-MM-dd",
                                java.util.Locale.US).format(java.util.Date(it))),
                                style = MaterialTheme.typography.labelSmall, color = outline)
                        }
                    }
                    val unit = if (p.unit == "requests") stringResource(R.string.quota_unit_requests) else "tokens"
                    Text(shortCount(p.remaining) + (p.total?.let { " / " + shortCount(it) } ?: "") + " " + unit,
                        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        "pending" -> Text(stringResource(R.string.quota_fetching), style = MaterialTheme.typography.bodySmall, color = outline)
        else -> Column {
            Text("—", style = MaterialTheme.typography.headlineMedium, color = outline)
            Text(q.reason ?: stringResource(R.string.quota_none_generic), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
            q.local?.let { LocalUsageTiles(it) }
        }
    }
    // 有官方数字但这次刷新失败：说清楚是旧值
    if (q.stale && q.reason != null) Text(stringResource(R.string.quota_stale_fmt, q.reason),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error,
        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun LocalUsageTiles(l: LocalUsage) {
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(Triple(R.string.quota_local_today, l.todayTokens, l.todayTurns),
            Triple(R.string.quota_local_week, l.weekTokens, l.weekTurns)).forEach { (label, tok, turns) ->
            Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 10.dp, vertical = 8.dp)) {
                Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                Text(shortCount(tok.toDouble()) + " tokens", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.quota_local_turns_fmt, turns), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline)
            }
        }
    }
    Text(stringResource(R.string.quota_local_note), style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(top = 6.dp))
}

/** 「低于 20% 时提醒我 ›」行的值 */
@Composable
internal fun lineLabel(item: QuotaItem): String {
    val ctx = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val rev = QuotaHub.prefsRev
    val line = QuotaPrefs.line(ctx, item.key, item.quota)
    if (line < 0) return stringResource(R.string.quota_line_off)
    val v = if (item.quota.kind == "balance") money(item.quota.balance?.currency ?: "CNY", line) else "${lineNum(line)}%"
    return stringResource(R.string.quota_line_fmt, v)
}

/** 详情浮窗整卡：头（名字 + 来源）、正文、预警线入口、底栏（x 分钟前刷新 · 刷新） */
@Composable
internal fun QuotaPopupCard(item: QuotaItem, workerLabel: String, onOpenSettings: () -> Unit) {
    val ctx = LocalContext.current
    val now = rememberMinuteClock()
    Column(Modifier.width(300.dp).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(8.dp))
            StatusBadge(quotaSubtitle(item, workerLabel))
        }
        Spacer(Modifier.height(12.dp))
        QuotaDetailBody(item, now)
        if (item.quota.kind in setOf("windows", "balance", "packs")) {
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onOpenSettings).padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(lineLabel(item), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Icon(LetoyIcons.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.quota.fetchedAt?.let { stringResource(R.string.quota_refreshed_fmt, agoText(now - it)) } ?: "",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, modifier = Modifier.weight(1f))
            RefreshPill(QuotaHub.refreshing) { QuotaHub.refresh(ctx, force = true, key = item.key) }
        }
    }
}

/** 黄底小「刷新」胶囊；刷新中换转圈，宽度不变 */
@Composable
internal fun RefreshPill(busy: Boolean, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.primaryContainer)
        .clickable(enabled = !busy, onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.alpha(if (busy) 0f else 1f)) {
            Icon(LetoyIcons.Refresh, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.quota_refresh), style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        if (busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
    }
}

/** 聊天页顶栏下的一次性横幅：橙 = 快没了，红 = 用完（带「换 Worker」） */
@Composable
internal fun QuotaBannerView(a: QuotaAlert, onSwitch: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val tone = quotaTone(a.level)
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(tone.bg)
        .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(a.title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = tone.fg)
            if (a.body.isNotBlank()) Text(a.body, style = MaterialTheme.typography.labelSmall, color = tone.fg.copy(alpha = .85f),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (a.level == QuotaLevel.OUT) Text(stringResource(R.string.gate_btn_switch_worker),
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = tone.fg,
            modifier = Modifier.padding(start = 6.dp).clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = .75f)).clickable(onClick = onSwitch)
                .padding(horizontal = 10.dp, vertical = 5.dp))
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(50)).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
            Icon(LetoyIcons.Close, stringResource(R.string.quota_dismiss), Modifier.size(16.dp), tint = tone.fg.copy(alpha = .7f))
        }
    }
}

/** 设置页 / 余量页的一行：名字 + 小标签 + 来源说明；窗口型下面两根窄条并排 */
@Composable
internal fun QuotaRowSummary(item: QuotaItem, workerLabel: String, current: Boolean, now: Long) {
    val ctx = LocalContext.current
    val q = item.quota
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 0.46.126：名字用 weight(1f) 吃掉全部剩余宽度，胶囊才会在所有行右对齐。
            // 原来是 Text(weight(1f, fill=false)) + Spacer(weight(1f)) 两个权重组抢空间，
            // fill=false 空出来的那截不会补给 Spacer，胶囊位置就随名字长度漂移。
            Text(item.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            if (current) { Spacer(Modifier.width(6.dp)); StatusBadge(stringResource(R.string.badge_current)) }
            Spacer(Modifier.width(8.dp))
            QuotaBadge(item, now)
        }
        val sub = buildList {
            add(quotaSubtitle(item, workerLabel))
            val b = q.balance
            if (q.kind == "balance" && b != null && b.toppedUp != null && b.granted != null)
                add(stringResource(R.string.quota_balance_split_fmt, money(b.currency, b.toppedUp), money(b.currency, b.granted)))
            if (q.kind == "none" && q.local != null) add(stringResource(R.string.quota_local_today_fmt,
                shortCount(q.local.todayTokens.toDouble())))
            if (q.kind != "none" && q.kind != "pending") add(lineLabel(item))
        }.joinToString(" · ")
        Text(sub, style = MaterialTheme.typography.bodySmall,
            color = if (item.level(ctx, now) == QuotaLevel.OUT) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        if (q.kind == "windows" && q.windows.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            val line = QuotaPrefs.line(ctx, item.key, q)
            q.windows.chunked(2).forEach { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                    pair.forEach { w -> Box(Modifier.weight(1f)) { WindowBar(w, line, now, compact = true) } }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

/** 预警线可选档：窗口/资源包按剩余百分比，余额按金额（美元另一套） */
internal fun lineChoices(q: Quota): List<Double> = when (q.kind) {
    "balance" -> if (q.balance?.currency.equals("USD", true)) listOf(1.0, 1.5, 5.0, 10.0) else listOf(5.0, 10.0, 20.0, 50.0)
    else -> listOf(10.0, 20.0, 30.0, 50.0)
}

/** 聊天页顶栏副标题末尾的小标签 + 点开的详情浮窗 */
@Composable
internal fun TopBarQuota(state: ChatState) {
    val ctx = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val rev = QuotaHub.prefsRev
    if (!QuotaPrefs.showBadge(ctx)) return
    val item = QuotaHub.forWorker(state.worker) ?: return
    val now = rememberMinuteClock()
    // 没 Provider / 拿不到额度时不画那个「—」胶囊，顶栏已经够挤了
    if (item.level(ctx, now) == com.letoy.agent.android.quota.QuotaLevel.NONE) return
    var open by remember { mutableStateOf(false) }
    var badgeRect by remember { mutableStateOf(Rect.Zero) }
    Box(Modifier.onGloballyPositioned { badgeRect = it.boundsInWindow() }) {
        QuotaBadge(item, now, Modifier.padding(start = 2.dp).clip(RoundedCornerShape(50)).clickable {
            open = true
            QuotaHub.refresh(ctx, force = true, key = item.key) // workerd 自带 1 分钟防抖，连点不打爆厂商
        })
        if (open) {
            // DropdownMenu 会把浮窗夹到屏幕最右（贴边），且点外部不关。这里用全屏 Popup：
            // 透明遮罩负责「点外部关闭」，卡片自己按 12dp 边距定位。
            val density = LocalDensity.current
            val screen = LocalWindowInfo.current.containerSize
            val cardWidth = 300.dp
            Popup(
                popupPositionProvider = remember {
                    object : PopupPositionProvider {
                        override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize,
                            layoutDirection: LayoutDirection, popupContentSize: IntSize) = IntOffset.Zero
                    }
                },
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true)
            ) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null) { open = false })
                    val margin = with(density) { 12.dp.roundToPx() }
                    val gap = with(density) { 6.dp.roundToPx() }
                    val widthPx = with(density) { cardWidth.roundToPx() }
                    val x = badgeRect.left.toInt()
                        .coerceIn(margin, (screen.width - widthPx - margin).coerceAtLeast(margin))
                    val y = (badgeRect.bottom.toInt() + gap)
                        .coerceAtMost((screen.height - margin).coerceAtLeast(margin))
                    Surface(
                        shape = RoundedCornerShape(24.dp), color = floatingColor(), shadowElevation = 12.dp,
                        modifier = Modifier.offset { IntOffset(x, y) }.width(cardWidth)
                            .heightIn(max = with(density) { (screen.height - y - margin).coerceAtLeast(160).toDp() })
                    ) {
                        // 浮窗开着时数据可能被刷新换了一份：按 key 取最新的；横屏或多窗口分组时支持滚动防裁切
                        val cur = QuotaHub.items.firstOrNull { it.key == item.key } ?: item
                        Box(Modifier.verticalScroll(rememberScrollState())) {
                            QuotaPopupCard(cur, state.currentWorker.label, onOpenSettings = {
                                open = false
                                AppNav.open(ctx, Intent(ctx, QuotaActivity::class.java).putExtra("key", cur.key))
                            })
                        }
                    }
                }
            }
        }
    }
}
