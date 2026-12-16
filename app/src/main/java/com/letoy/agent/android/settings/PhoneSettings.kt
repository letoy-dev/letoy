package com.letoy.agent.android.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.letoy.agent.android.R
import com.letoy.agent.android.phone.PhoneA11yService
import com.letoy.agent.android.phone.PhoneControl
import kotlinx.coroutines.delay
import com.letoy.agent.android.ui.SettingsCard
import com.letoy.agent.android.ui.ActionRow
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.SettingsDivider
import com.letoy.agent.android.ui.SettingsRow
import com.letoy.agent.android.ui.SettingsSection
import com.letoy.agent.android.ui.SwitchRow

/** 打开系统无障碍设置，顺手提示要开哪一项（系统页面没法直接定位到某个服务） */
internal fun openAccessibilitySettings(context: Context) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    Toast.makeText(context, R.string.phone_a11y_hint, Toast.LENGTH_LONG).show()
}

/**
 * 设置 →「手机控制」（见 docs/phone-ctrl.md）：总开关、无障碍服务状态、自动执行、当前任务与停止。
 * 状态都在 [PhoneControl.status] / [PhoneA11yService.host]，这里只读和转发，不另存。
 */
@Composable
internal fun PhoneSettingsSection() {
    val context = LocalContext.current
    val status by PhoneControl.status.collectAsState()
    val host by PhoneA11yService.host.collectAsState()
    var inSettings by remember { mutableStateOf(PhoneA11yService.enabledInSettings(context)) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // 从系统设置回来、任务计时：两秒刷一次就够
    LaunchedEffect(Unit) {
        while (true) {
            inSettings = PhoneA11yService.enabledInSettings(context)
            now = System.currentTimeMillis()
            delay(2000)
        }
    }
    SettingsSection(stringResource(R.string.settings_section_phone))
    SettingsCard(padded = false) {
        SwitchRow(stringResource(R.string.phone_enable_row), stringResource(R.string.phone_enable_sub), status.enabled, { on ->
            PhoneControl.setEnabled(on)
            if (on && host == null) openAccessibilitySettings(context)
        }, leading = LetoyIcons.Phone)
        SettingsDivider(start = 54)
        SettingsRow(stringResource(R.string.phone_a11y_row),
            stringResource(when {
                host != null -> R.string.phone_a11y_on
                inSettings -> R.string.phone_a11y_pending
                else -> R.string.phone_a11y_off
            }),
            leading = LetoyIcons.Shield, chevron = host == null,
            onClick = if (host == null) ({ openAccessibilitySettings(context) }) else null)
        SettingsDivider(start = 54)
        SwitchRow(stringResource(R.string.phone_auto_row),
            stringResource(if (status.autoMode) R.string.phone_auto_sub_on else R.string.phone_auto_sub_off),
            status.autoMode, PhoneControl::setAutoMode, leading = LetoyIcons.Zap, enabled = status.enabled)
        if (status.taskId != null && status.phase != "REGISTERED") {
            SettingsDivider(start = 54)
            val secs = if (status.startedAt > 0) ((now - status.startedAt) / 1000).toInt().coerceAtLeast(0) else 0
            ActionRow(stringResource(R.string.phone_task_row),
                stringResource(R.string.phone_task_fmt, status.worker.orEmpty(), status.phase, secs),
                stringResource(R.string.phone_stop_task), { PhoneControl.stop() }, leading = LetoyIcons.Stop)
        }
        if (status.cooldownUntil > now) {
            SettingsDivider(start = 54)
            ActionRow(stringResource(R.string.phone_cooldown_row), null,
                stringResource(R.string.phone_cooldown_resume), { PhoneControl.resumeControl() }, leading = LetoyIcons.Info)
        }
    }
}

/**
 * 设置 →「边缘面板」（docs/edge-float.md）：开关 + 无障碍服务没连上时的引导。
 * 面板和手机控制共用同一个无障碍服务（[PhoneA11yService]），授权一次两边都能用；
 * 面板本身只显示把手和入口，不读屏，「看屏幕提问」只在用户点的那一下截图。
 */
@Composable
internal fun EdgePanelSettingsSection() {
    val context = LocalContext.current
    val enabled by com.letoy.agent.android.edge.EdgePanel.enabledFlow(context).collectAsState()
    val host by PhoneA11yService.host.collectAsState()
    SettingsSection(stringResource(R.string.settings_section_edge))
    SettingsCard(padded = false) {
        SwitchRow(stringResource(R.string.edge_enable_row), stringResource(R.string.edge_enable_sub), enabled == true, { on ->
            com.letoy.agent.android.edge.EdgePanel.setEnabled(context, on)
            if (on && host == null) openAccessibilitySettings(context)
        }, leading = LetoyIcons.PanelRight)
        if (enabled == true && host == null) {
            SettingsDivider(start = 54)
            SettingsRow(stringResource(R.string.phone_a11y_row), stringResource(R.string.edge_need_a11y),
                leading = LetoyIcons.Shield, chevron = true, onClick = { openAccessibilitySettings(context) })
        }
    }
}
