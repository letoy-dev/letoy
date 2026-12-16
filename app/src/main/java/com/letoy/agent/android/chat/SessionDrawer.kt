package com.letoy.agent.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.R
import com.letoy.agent.android.settings.SettingsActivity
import com.letoy.agent.android.terminal.TerminalActivity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import com.letoy.agent.android.quota.QuotaBadge
import com.letoy.agent.android.quota.rememberMinuteClock
import com.letoy.agent.android.ui.LetoyDangerActionButton
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyField
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.runtimeSummary
import com.letoy.agent.android.ui.TopBarHeight
import com.letoy.agent.android.ui.MenuGap
import com.letoy.agent.android.ui.WorkerMenuWidth
import com.letoy.agent.android.ui.endAnchor
import com.letoy.agent.android.ui.rememberInstalledWorkerIds
import com.letoy.agent.android.ui.FloatingIconButton
import com.letoy.agent.android.ui.BreathingDot
import com.letoy.agent.android.ui.fadingEdges

@Composable
internal fun SessionDrawer(state: ChatState, open: Boolean,
    onPick: (SessionRow) -> Unit, onOpen: (Class<*>) -> Unit) {
    var deleting by remember { mutableStateOf<SessionRow?>(null) }
    // 长按先弹菜单（重命名/删除），删除确认从菜单进
    var menuRow by remember { mutableStateOf<SessionRow?>(null) }
    var renaming by remember { mutableStateOf<SessionRow?>(null) }
    val haptic = LocalHapticFeedback.current
    val headerHeight = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    val footerHeight = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 90.dp
    var expanded by remember { mutableStateOf(false) }
    // 会话搜索（ChatGPT 口径：抽屉顶上一条搜索框，按标题本地过滤）；抽屉收起即清空
    var query by remember { mutableStateOf("") }
    LaunchedEffect(open) { if (!open) query = "" }
    // 抽屉只按标题搜索，不再分「全部 / 当前项目」两档（去掉项目筛选 chip，
    // 显示成「全部 / root」既看不懂又像权限开关）。会话的项目仍在顶栏副标题里看/选。
    val quotaCtx = LocalContext.current
    val shown = remember(state.sessions, query) {
        val q = query.trim()
        if (q.isEmpty()) state.sessions else state.sessions.filter { it.title.contains(q, ignoreCase = true) }
    }
    val grouped = remember(shown) { groupByDay(shown) }
    // 0.46.114：Worker 下拉的宽度必须按抽屉实际宽度算，不能写死。
    // 菜单右端钉在胶囊右下角 → 向左展开：抽屉 307dp 宽、胶囊右缘在 290dp，而原定宽 292dp
    // 差 2dp 放不下，DropdownMenu 会被挤到窗口左沿，整条从 x=0 通到胶囊右侧，看着像通栏面板。
    // 留左右各 20dp，让菜单左缘与标题、搜索框落在同一条线上。
    // /workers 是 workerd 的注册表，包含本机没装的 Worker；抽屉不能拿它当“可用 Worker”。
    // 本机一个都没装时，胶囊和下拉都应该消失，而不是挂着默认 Claude Code。
    val installedIds = rememberInstalledWorkerIds()
    val availableWorkers = state.workers.filter { it.id in installedIds }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val workerMenuW = (maxWidth - 40.dp).coerceIn(160.dp, WorkerMenuWidth)
        LazyColumn(Modifier.fillMaxSize().fadingEdges(headerHeight, footerHeight),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = headerHeight + 4.dp, bottom = footerHeight)) {
            item(key = "search") { DrawerSearch(query) { query = it } }
            if (shown.isEmpty()) item(key = "empty") {
                Text(stringResource(if (query.isBlank()) R.string.drawer_empty else R.string.drawer_no_match),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(start = 16.dp, top = 18.dp))
            }
            grouped.forEach { (label, rows) ->
                item(key = label) {
                    Text(stringResource(label), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(start = 16.dp, top = 18.dp, bottom = 6.dp))
                }
                items(rows, key = { it.id }) { row ->
                    val selected = row.id == state.currentSessionId
                    // 在跑的会话行尾小转圈；答完没看的画未读点，进去才消
                    val running = row.id in state.busySessions
                    val unread = row.id in state.unreadSessions
                    // 长按菜单锚在这一行上（0.46.121：原来是居中 Dialog，很突兀；
                    // 改成和抽屉 Worker 下拉同一套——16dp 圆角浮窗贴行下方弹出）
                    Box {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (selected) .07f else 0f))
                        .combinedClickable(onClick = { onPick(row) }, onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            menuRow = row
                        }).padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(row.title.ifBlank { stringResource(R.string.chat_untitled) },
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                            color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (running) {
                            Spacer(Modifier.width(10.dp))
                            val runningDesc = stringResource(R.string.chat_running_desc)
                            CircularProgressIndicator(Modifier.size(14.dp).semantics { contentDescription = runningDesc },
                                strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else if (unread) {
                            Spacer(Modifier.width(10.dp))
                            val unreadDesc = stringResource(R.string.chat_unread_desc)
                            Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape)
                                .semantics { contentDescription = unreadDesc })
                        }
                    }
                    DropdownMenu(
                        expanded = menuRow?.id == row.id,
                        onDismissRequest = { menuRow = null },
                        shape = RoundedCornerShape(16.dp),
                        offset = DpOffset(0.dp, MenuGap),
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_rename)) },
                            onClick = { renaming = row; menuRow = null })
                        HorizontalDivider(thickness = .5.dp, color = MaterialTheme.colorScheme.outline.copy(alpha = .25f))
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.providers_del), color = MaterialTheme.colorScheme.error) },
                            onClick = { deleting = row; menuRow = null })
                    }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().statusBarsPadding().height(TopBarHeight).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.app_title), style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onSurface)
            BreathingDot(state.alive)
            Spacer(Modifier.weight(1f))
            Box {
                // 流式中也允许换 Worker：原 Worker 的轮继续在后台跑（切回去 liveReplies 重新挂上）
                // 一个 worker 都没装时不显示胶囊：列表是空的，挂个默认名只会误导
                if (availableWorkers.isNotEmpty()) {
                    val shownWorker = availableWorkers.firstOrNull { it.id == state.worker } ?: availableWorkers.first()
                    Row(Modifier.clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .07f))
                        .clickable {
                            expanded = !expanded
                            if (expanded) { state.reloadConfig(); com.letoy.agent.android.quota.QuotaHub.refresh(quotaCtx) }
                        }.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(shownWorker.label, style = MaterialTheme.typography.labelLarge)
                        Icon(LetoyIcons.ChevronDown, null, Modifier.size(16.dp))
                    }
                }
                // 浮窗定宽 + 右端钉在胶囊右下角（隐形锚），离胶囊 MenuGap——内容刷新、
                // 切 Worker 胶囊变长变短都不再左右跳
                Box(Modifier.align(Alignment.BottomEnd).endAnchor(workerMenuW)) {
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
                    offset = DpOffset(0.dp, MenuGap), modifier = Modifier.width(workerMenuW),
                    shape = RoundedCornerShape(16.dp)) {
                    val quotaNow = rememberMinuteClock() // 只在浮窗开着时走钟，抽屉本身不每分钟重组
                    // Worker 列表来自 workerd 注册表（新增 Worker 自动出现）；每项一句四层摘要
                    //（接入 · 模型），CLI 登录也是合法模式，不当「未配置」
                    availableWorkers.forEach { w ->
                        DropdownMenuItem(text = {
                            Column {
                                Text(w.label, fontWeight = if (w.id == state.worker) FontWeight.Bold else FontWeight.Normal)
                                Text(runtimeSummary(w.effective, compact = true), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }, trailingIcon = {
                            // 余量标签（只看不点，点整行仍是切 Worker）+ 勾位恒占宽：各行标签右对齐成一列
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val q = com.letoy.agent.android.quota.QuotaHub.forWorker(w.id)
                                if (q != null) QuotaBadge(q, quotaNow)
                                Box(Modifier.padding(start = 6.dp).size(22.dp), contentAlignment = Alignment.Center) {
                                    if (w.id == state.worker) Icon(LetoyIcons.Check, null)
                                }
                            }
                        },
                            onClick = { state.switchWorker(w.id); expanded = false })
                    }
                }
                }
            }
        }
        // 终端与设置并排常驻抽屉底部。布局约定：设置在最左（固定位、
        // 肌肉记忆），终端挨着它
        Row(Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(start = 20.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FloatingIconButton(LetoyIcons.Settings, stringResource(R.string.settings_title),
                { onOpen(SettingsActivity::class.java) })
            FloatingIconButton(LetoyIcons.Terminal, stringResource(R.string.terminal_open),
                { onOpen(TerminalActivity::class.java) })
        }
        // 版本号收在右下，与左下按钮行同一条底线（完整 letoy·workerd 行仍在设置页「关于」）。
        // 原来在 40dp 行高里居中，按钮带投影、视觉重心偏下，版本号显得高出一截——
        // 改为贴底再上提 8dp，字的基线落到按钮图标下缘附近
        val context = LocalContext.current
        val version = remember {
            runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        }
        Box(Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 22.dp, bottom = 20.dp)
            .height(40.dp), contentAlignment = Alignment.BottomEnd) {
            Text(version?.let { "v$it" }.orEmpty(), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(bottom = 8.dp))
        }
    }
    deleting?.let { row ->
        // busySessions 是可观察状态：回复中打开对话框、答完后按钮自己亮回来
        val busy = state.isStreamTarget(row.id)
        LetoyDialog(
            onDismissRequest = { deleting = null },
            title = {
                Text(stringResource(R.string.chat_delete_confirm_fmt,
                    row.title.ifBlank { stringResource(R.string.chat_untitled) }))
            },
            text = if (busy) {
                { Text(stringResource(R.string.chat_delete_busy_hint)) }
            } else null,
            dismissButton = {
                LetoyTextButton(onClick = { deleting = null }) { Text(stringResource(android.R.string.cancel)) }
            },
            confirmButton = {
                LetoyDangerActionButton(
                    text = stringResource(R.string.providers_del),
                    onClick = { state.deleteSession(row); deleting = null },
                    enabled = !busy,
                )
            },
        )
    }
    renaming?.let { row ->
        var text by remember(row) { mutableStateOf(row.title) }
        LetoyDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.chat_rename)) },
            text = {
                LetoyField(
                    value = text,
                    onValueChange = { text = it.take(80) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (text.isNotBlank()) { state.renameSession(row.id, text); renaming = null }
                    }),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            dismissButton = {
                LetoyTextButton(onClick = { renaming = null }) { Text(stringResource(android.R.string.cancel)) }
            },
            confirmButton = {
                LetoyTextButton(
                    onClick = { state.renameSession(row.id, text); renaming = null },
                    enabled = text.isNotBlank(),
                ) { Text(stringResource(R.string.chat_rename_ok)) }
            },
        )
    }
}

/** 抽屉顶部搜索框：圆角胶囊 + 放大镜 + 清除。 */
@Composable
private fun DrawerSearch(query: String, onChange: (String) -> Unit) {
    val focusManager = LocalFocusManager.current
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(scheme.onSurface.copy(alpha = .06f))
        .padding(start = 14.dp, end = 4.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(LetoyIcons.Search, null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Text(stringResource(R.string.drawer_search), style = MaterialTheme.typography.bodyLarge,
                color = scheme.onSurfaceVariant, maxLines = 1)
            BasicTextField(value = query, onValueChange = onChange, singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
                cursorBrush = SolidColor(scheme.onSurface),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }), // 结果是实时过滤的，搜索键=收键盘看结果
                modifier = Modifier.fillMaxWidth())
        }
        if (query.isNotEmpty()) IconButton(onClick = { onChange("") }, modifier = Modifier.size(36.dp)) {
            Icon(LetoyIcons.Close, stringResource(R.string.ui_clear), Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
        } else Spacer(Modifier.width(10.dp))
    }
}

private fun groupByDay(sessions: List<SessionRow>): Map<Int, List<SessionRow>> {
    val today = LocalDate.now()
    return sessions.groupBy {
        val day = Instant.ofEpochMilli(it.updatedMs).atZone(ZoneId.systemDefault()).toLocalDate()
        when (ChronoUnit.DAYS.between(day, today)) {
            in Long.MIN_VALUE..0L -> R.string.sessions_today
            1L -> R.string.sessions_yesterday
            in 2L..6L -> R.string.sessions_week
            else -> R.string.sessions_older
        }
    }
}
