package com.letoy.agent.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.R
import com.letoy.agent.android.worker.RuntimeMeta
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.runtime.getValue
import com.letoy.agent.android.caps.CapsPage
import com.letoy.agent.android.chat.ModelSheet
import com.letoy.agent.android.chat.effortLabelEn

/*
 * 设置类页面的公共零件（设置首页、Worker 详情共用）：分组标题 + 卡片 + 行。
 * 行高固定：副标题恒为单行（省略号收尾）、右侧附件位固定宽——状态文字变化
 * （检查更新进度、加载中/失败）只在行内换字，不把下面的整列表顶得上下跳。
 *
 * 统一口径（0.38 设置页整理，四种行各司其职，「能点的」和「只是看的」一眼分开）：
 *  · 导航行 [SettingsRow] + chevron：整行可点，右箭头 = 进下一页/弹选择；
 *  · 开关行 [SwitchRow]：整行可点 = 拨开关，副标题只描述这个开关的当前状态；
 *  · 动作行 [ActionRow]：行本身不可点，右侧一颗明确的小按钮（检查更新/重启/修复），
 *    副标题是这件事的状态（版本、进度、结果）——状态与按钮不再混在一整行点击里；
 *  · 信息行 [InfoRow]：纯展示，标题左、值右，无点击无箭头。
 * 字重：页标题 SemiBold、分组标题 Medium、行标题 Normal——各页同一套，不再各写各的。
 * 图标：同一张卡里要么都有前导图标、要么都没有（分隔线起点跟着一致）。
 */

/** 前导图标位宽（图标 20 + 间距 14）：有图标的卡里，没图标的行用 inset 占位对齐。 */
private val LeadingSlot = 34.dp

/** 分组标题（卡片上方的小字类目名）：全 App 设置页唯一写法 */
@Composable
internal fun SettingsSection(title: String, first: Boolean = false) {
    // 0.46.121：Medium(500) 在中文上会落到 400（Noto CJK 只有 400/700），拉丁文却有真 500，
    // 于是同一组标题里「Provider」比「概览/模型」粗一档。统一用 Normal，中英一致。
    Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Normal,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = if (first) 4.dp else 24.dp, bottom = 8.dp))
}


/** 卡片/区块下方的说明文字（0.46.123：原来 CapsPage/WorkerPage/ModelSheet 各写了一份）。
 *  默认带 20dp 左右 + 8dp 上边距；浮层里不需要时传 [Modifier] 关掉。 */
@Composable
internal fun NoteText(text: String, modifier: Modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp)) {
    Text(text, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier)
}

/** 卡内分隔线；[start] 有图标的卡用 54（对齐标题文字起点），无图标用 20。 */
@Composable
internal fun SettingsDivider(start: Int = 20) {
    HorizontalDivider(Modifier.padding(start = start.dp, end = 20.dp), thickness = .5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f))
}

/** 行的公共骨架：前导图标（或占位）+ 标题/副标题 + 尾部附件。 */
@Composable
private fun RowShell(title: String, subtitle: String?, leading: ImageVector?, inset: Boolean,
    enabled: Boolean, subtitleColor: Color?, modifier: Modifier,
    trailing: (@Composable RowScope.() -> Unit)?) {
    Row(modifier.fillMaxWidth()
        .padding(horizontal = 20.dp, vertical = if (subtitle != null) 12.dp else 15.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) {
            Icon(leading, null, Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) .87f else .38f))
            Spacer(Modifier.width(14.dp))
        } else if (inset) Spacer(Modifier.width(LeadingSlot))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f))
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = subtitleColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

/**
 * 导航/通用行：[leading] 图标 + 标题/副标题 + [trailing] 附件 + 可选右箭头。
 * clickable 在 padding 之前（波纹铺满整行到卡片圆角）。
 * 可点的行请带 chevron（导航）或改用 [SwitchRow]/[ActionRow]，不要做「看着像状态、点了却会动」的行。
 */
@Composable
internal fun SettingsRow(
    title: String,
    subtitle: String? = null,
    leading: ImageVector? = null,
    chevron: Boolean = false,
    enabled: Boolean = true,
    subtitleColor: Color? = null,
    inset: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    RowShell(title, subtitle, leading, inset, enabled, subtitleColor,
        if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier) {
        trailing?.invoke(this)
        if (chevron) {
            Spacer(Modifier.width(4.dp))
            Icon(LetoyIcons.ChevronRight, null, Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 开关行：整行可点即拨开关（原来只有右侧开关能点，点行没反应或触发别的动作）。 */
@Composable
internal fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit,
    leading: ImageVector? = null, enabled: Boolean = true) {
    RowShell(title, subtitle, leading, false, enabled, null,
        Modifier.clickable(enabled = enabled) { onChange(!checked) }) {
        LetoySwitch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/**
 * 统一开关（0.48.x）：用 Material3 原生 Switch 拿它的动效（圆点滑动、按下变大、
 * 有界水波纹），只把配色换成「A 方案」——黄轨 + 白点，并整体缩到 46×28 的视觉尺寸。
 *
 * 之前用自绘 Canvas 实现，虽然尺寸对，但 toggleable 的水波纹是按 48dp 方框裁的，
 * 点下去会出现一个方形高亮；也没有按下时圆点变大的反馈。原生组件这些都自带。
 * Modifier.scale 只缩绘制，布局/热区仍是 Material 3 的 48dp 最小触摸目标。
 */
@Composable
internal fun LetoySwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true) {
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val offTrack = if (dark) MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
        else MaterialTheme.colorScheme.outlineVariant
    val colors = androidx.compose.material3.SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = MaterialTheme.colorScheme.primary,
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = Color.White,
        uncheckedTrackColor = offTrack,
        uncheckedBorderColor = Color.Transparent,
        disabledCheckedThumbColor = Color.White.copy(alpha = .7f),
        disabledCheckedTrackColor = MaterialTheme.colorScheme.primary.copy(alpha = .38f),
        disabledUncheckedThumbColor = Color.White.copy(alpha = .7f),
        disabledUncheckedTrackColor = offTrack.copy(alpha = .5f),
    )
    androidx.compose.material3.Switch(
        checked = checked, onCheckedChange = onCheckedChange, enabled = enabled,
        colors = colors,
        modifier = Modifier.scale(46f / 52f))
}

/** 动作行：行本身不可点；右侧一颗小按钮执行动作，副标题放这件事的状态。
 *  [busy] 时按钮换转圈且不可点（检查更新/拉目录进行中）。 */
@Composable
internal fun ActionRow(title: String, subtitle: String?, action: String, onClick: () -> Unit,
    leading: ImageVector? = null, enabled: Boolean = true, busy: Boolean = false, inset: Boolean = false,
    onRowClick: (() -> Unit)? = null) {
    // [onRowClick]：按钮以外的整行也可点（如 adb 两行点开看命令详情）；按钮自己吃掉自己的点击
    RowShell(title, subtitle, leading, inset, true, null,
        if (onRowClick != null) Modifier.clickable(onClick = onRowClick) else Modifier) {
        LetoyActionButton(action, onClick, enabled = enabled, busy = busy)
    }
}

/** 信息行：纯展示，标题左、值右（单行省略），不可点。
 *  [onClick] 只给隐藏入口用（App 版本连点 7 下开开发者选项），不要拿它做看得见的功能。 */
@Composable
internal fun InfoRow(title: String, value: String, leading: ImageVector? = null, inset: Boolean = false,
    onClick: (() -> Unit)? = null) {
    Row((if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        .fillMaxWidth().padding(horizontal = 20.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) {
            Icon(leading, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface.copy(alpha = .87f))
            Spacer(Modifier.width(14.dp))
        } else if (inset) Spacer(Modifier.width(LeadingSlot))
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(16.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
    }
}

/** 状态小标签（如 Worker 列表里的「当前」）：不可点，和按钮样式区分开。 */
@Composable
internal fun StatusBadge(text: String) {
    PillBadge(text, bg = MaterialTheme.colorScheme.onSurface.copy(alpha = .07f),
        fg = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** 单选行：选中打勾（勾位恒占宽，选中切换时文字不左右挪） */
@Composable
internal fun ChoiceRow(title: String, subtitle: String?, selected: Boolean, enabled: Boolean = true,
    onClick: () -> Unit, extra: (@Composable RowScope.() -> Unit)? = null) {
    SettingsRow(title, subtitle, enabled = enabled, onClick = onClick) {
        extra?.invoke(this)
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            if (selected) Icon(LetoyIcons.Check, null, tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp))
        }
    }
}

/** 强度档显示名（'' = 默认），选择浮层、输入条胶囊、设置页共用。 */
@Composable
internal fun effortLabel(effort: String?) = when (effort) {
    "none" -> stringResource(R.string.effort_none)
    "minimal" -> stringResource(R.string.effort_minimal)
    "low" -> stringResource(R.string.effort_low)
    "medium" -> stringResource(R.string.effort_medium)
    "high" -> stringResource(R.string.effort_high)
    "xhigh" -> stringResource(R.string.effort_xhigh)
    "max" -> stringResource(R.string.effort_max)
    null, "" -> stringResource(R.string.effort_default)
    else -> effort.replaceFirstChar { it.uppercase() } // 新 Worker 自带的档位名原样显示
}

/** 接入层的显示名：Provider 名，或 CLI（0.46.115：四层摘要一律英文，与输入框胶囊同一套写法） */
internal fun accessLabel(meta: RuntimeMeta): String =
    if (meta.viaLogin || meta.name.isBlank()) "CLI" else meta.name

/** 四层摘要一行：「GLM · glm-5.3 · High」/「CLI · Default」。
 *  0.46.115：段名与强度档统一用英文——原来强度走 [effortLabel] 会出「高」「中」，
 *  和输入框胶囊的 [effortLabelEn]（High/Medium）两套写法并存，同一个 Worker 在两处看着不一样。
 *  [compact]：接入名只是模型名的前缀时省掉（「DeepSeek · deepseek-flash」→「deepseek-flash」）。
 *  抽屉每行宽度有限，省下的位置正好留给强度档，否则「· High」会被截掉看不到。 */
@Composable
internal fun runtimeSummary(meta: RuntimeMeta, compact: Boolean = false): String {
    val access = accessLabel(meta)
    val model = meta.model.ifBlank { "Default" }
    val head = access.takeIf { !compact || !model.startsWith(it, ignoreCase = true) }
    return buildList {
        head?.let(::add)
        add(model)
        if (meta.effort.isNotBlank()) add(effortLabelEn(meta.effort))
    }.joinToString(" · ")
}

/** 模型与强度摘要（Provider/登录行副标题用，不带接入名）：「Default · High」/「gpt-6.1-terra · High」 */
internal fun modelEffortSummary(meta: RuntimeMeta): String {
    val model = meta.model.ifBlank { "Default" }
    return buildList {
        add(model)
        if (meta.effort.isNotBlank()) add(effortLabelEn(meta.effort))
    }.joinToString(" · ")
}
