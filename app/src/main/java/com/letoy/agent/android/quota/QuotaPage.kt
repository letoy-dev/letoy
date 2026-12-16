package com.letoy.agent.android.quota

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.R
import com.letoy.agent.android.worker.WorkerInfo
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.SettingsHeader
import com.letoy.agent.android.ui.TopBarHeight
import com.letoy.agent.android.ui.fadingEdges
import com.letoy.agent.android.ui.LetoyChip
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyField
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.SettingsDivider
import com.letoy.agent.android.ui.SettingsSection
import com.letoy.agent.android.ui.SwitchRow

/*
 * 设置 → Provider 余量：配置过的每家都列出来（不只在用的），
 * 按「订阅额度（按窗口重置）」「API 余额 / 资源包」分两组；点一行原地展开详情 + 预警线档位。
 * 底下一组提醒开关。右上角刷新 = 全部重新查。
 */
@Composable
internal fun QuotaPage(workers: List<WorkerInfo>, focusKey: String?, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val now = rememberMinuteClock()
    val items = QuotaHub.items
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    var expanded by remember { mutableStateOf(focusKey) }
    var custom by remember { mutableStateOf<QuotaItem?>(null) }
    val labelOf = { id: String -> WorkerInfo.labelOf(id, workers) }
    val currentOf = { it: QuotaItem -> it.active }
    Surface(color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().fadingEdges(topInset, 0.dp).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = topInset + 8.dp, bottom = 24.dp).navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        QuotaHub.unsupported -> stringResource(R.string.quota_unsupported)
                        QuotaHub.loadError != null ->
                            stringResource(R.string.providers_err_fmt, QuotaHub.loadError ?: "")
                        QuotaHub.loadedAt > 0 -> stringResource(R.string.quota_all_refreshed_fmt, agoText(now - QuotaHub.loadedAt))
                        else -> stringResource(R.string.quota_fetching)
                    }, style = MaterialTheme.typography.labelMedium,
                        color = if (QuotaHub.loadError != null) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.outline,
                        modifier = Modifier.weight(1f))
                    if (QuotaHub.loadError != null) {
                        LetoyTextButton(onClick = { QuotaHub.refresh(ctx, force = true) }) {
                            Text(stringResource(R.string.providers_retry))
                        }
                    }
                }
                if (items.isEmpty() && QuotaHub.loadedAt > 0 && QuotaHub.loadError == null && !QuotaHub.unsupported) {
                    SettingsCard {
                        Text(stringResource(R.string.quota_no_provider),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(8.dp))
                }
                val (subs, rest) = items.partition { it.quota.kind == "windows" || it.source == "login" }
                listOf(R.string.quota_section_windows to subs, R.string.quota_section_balance to rest).forEach { (title, list) ->
                    if (list.isEmpty()) return@forEach
                    SettingsSection(stringResource(title))
                    SettingsCard(padded = false) {
                        list.forEachIndexed { i, item ->
                            if (i > 0) SettingsDivider()
                            Column(Modifier.fillMaxWidth().clickable { expanded = if (expanded == item.key) null else item.key }
                                .padding(start = 20.dp, end = 18.dp, top = 13.dp, bottom = 13.dp)) {
                                QuotaRowSummary(item, labelOf(item.worker), currentOf(item), now)
                            }
                            if (expanded == item.key) QuotaExpand(item, onCustom = { custom = item })
                        }
                    }
                }
                SettingsSection(stringResource(R.string.quota_section_alerts))
                SettingsCard(padded = false) {
                    @Suppress("UNUSED_VARIABLE") val rev = QuotaHub.prefsRev
                    SwitchRow(stringResource(R.string.quota_notify_low), stringResource(R.string.quota_notify_low_sub),
                        QuotaPrefs.notifyLow(ctx), { QuotaPrefs.set(ctx, "notify_low", it); QuotaHub.bumpPrefs(ctx) })
                    SettingsDivider()
                    SwitchRow(stringResource(R.string.quota_notify_out), stringResource(R.string.quota_notify_out_sub),
                        QuotaPrefs.notifyOut(ctx), { QuotaPrefs.set(ctx, "notify_out", it); QuotaHub.bumpPrefs(ctx) })
                    SettingsDivider()
                    SwitchRow(stringResource(R.string.quota_show_badge), stringResource(R.string.quota_show_badge_sub),
                        QuotaPrefs.showBadge(ctx), { QuotaPrefs.set(ctx, "show_badge", it); QuotaHub.bumpPrefs(ctx) })
                }
                Text(stringResource(R.string.quota_footer), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp))
            }
            SettingsHeader(stringResource(R.string.quota_title), onBack) {
                Box(Modifier.padding(end = 4.dp)) { RefreshPill(QuotaHub.refreshing) { QuotaHub.refresh(ctx, force = true) } }
            }
        }
    }
    custom?.let { item -> CustomLineDialog(item) { custom = null } }
}

/** 展开区：详情正文 + 预警线档位（查不到的只有说明 + 本机统计） */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuotaExpand(item: QuotaItem, onCustom: () -> Unit) {
    val ctx = LocalContext.current
    val now = rememberMinuteClock()
    val uri = LocalUriHandler.current
    @Suppress("UNUSED_VARIABLE") val rev = QuotaHub.prefsRev
    val q = item.quota
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = .25f))
        .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 14.dp)) {
        if (q.kind != "windows") { QuotaDetailBody(item, now); Spacer(Modifier.height(10.dp)) }
        else if (q.stale && q.reason != null) Text(stringResource(R.string.quota_stale_fmt, q.reason),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        if (q.kind in setOf("windows", "balance", "packs")) {
            Text(stringResource(if (q.kind == "balance") R.string.quota_line_title_money else R.string.quota_line_title_pct),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val cur = QuotaPrefs.line(ctx, item.key, q)
            val choices = lineChoices(q)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                choices.forEach { v ->
                    LetoyChip(selected = cur == v, onClick = { QuotaPrefs.setLine(ctx, item.key, v); QuotaHub.bumpPrefs(ctx) },
                        label = { Text(if (q.kind == "balance") money(q.balance?.currency ?: "CNY", v) else "${lineNum(v)}%") })
                }
                LetoyChip(selected = cur >= 0 && cur !in choices, onClick = onCustom,
                    label = { Text(if (cur >= 0 && cur !in choices) (if (q.kind == "balance")
                        money(q.balance?.currency ?: "CNY", cur) else "${lineNum(cur)}%") else stringResource(R.string.quota_line_custom)) })
                LetoyChip(selected = cur < 0, onClick = { QuotaPrefs.setLine(ctx, item.key, QuotaPrefs.OFF); QuotaHub.bumpPrefs(ctx) },
                    label = { Text(stringResource(R.string.quota_line_off)) })
            }
        }
        q.consoleUrl?.let { url ->
            LetoyTextButton(onClick = { runCatching { uri.openUri(url) } }, contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(R.string.quota_open_console), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun CustomLineDialog(item: QuotaItem, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val money = item.quota.kind == "balance"
    val curVal = QuotaPrefs.line(ctx, item.key, item.quota)
    var text by remember(item.key) { mutableStateOf(if (curVal >= 0) lineNum(curVal) else "") }
    val v = text.trim().toDoubleOrNull()
    val bad = v == null || v < 0 || (!money && v > 100)
    LetoyDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(if (money) R.string.quota_line_title_money else R.string.quota_line_title_pct)) },
        text = {
            LetoyField(text, { text = it }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                suffix = if (money) (item.quota.balance?.currency ?: "CNY") else "%",
                isError = text.isNotBlank() && bad)
        },
        confirmButton = {
            LetoyTextButton(enabled = !bad, onClick = { QuotaPrefs.setLine(ctx, item.key, v!!); QuotaHub.bumpPrefs(ctx); onDismiss() }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = { LetoyTextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } })
}
