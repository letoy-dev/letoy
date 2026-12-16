package com.letoy.agent.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/**
 * 统一的设置行式文本输入框。
 *
 * 这个 App 的其余部分都是大圆角、无硬边框的语言（聊天输入卡 28dp、抽屉搜索框胶囊、
 * 卡片 24dp），而 Material3 默认的 OutlinedTextField 是 4dp 近直角 + 1dp 实心描边，
 * 嵌在白卡里就是「卡片里贴了个方框」。19 处表单/对话框都是那个样子，看着不搭。
 *
 * 这里改成：小标签在上、值在下、底部一条发丝线；聚焦线变品牌黄加粗、出错变红。
 * 没有容器、没有边框，跟搜索框/输入卡同源。
 *
 * 用 BasicTextField + decorationBox 自绘，不去和 Material 3 的 indicator/border 打架；
 * 多行、后缀、遮挡、右侧附加按钮、底部提示文字这些原有形态都保留。
 */
@Composable
internal fun LetoyField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    singleLine: Boolean = false,
    minLines: Int = 1,
    enabled: Boolean = true,
    isError: Boolean = false,
    supportingText: (@Composable () -> Unit)? = null,
    /** 值右侧的固定单位（CNY / %），不可编辑、不参与输入 */
    suffix: String? = null,
    /** 值右侧的附加动作（如登录页「粘贴」） */
    trailing: (@Composable () -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val scheme = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val lineColor = when {
        isError -> scheme.error
        focused -> scheme.primary
        else -> scheme.outline.copy(alpha = .28f)
    }
    Column(modifier.fillMaxWidth()) {
        label?.let {
            Text(it, style = MaterialTheme.typography.labelMedium,
                color = if (isError) scheme.error else scheme.onSurfaceVariant)
            Spacer(Modifier.height(5.dp))
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = singleLine,
            minLines = minLines,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = .5f)),
            cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            decorationBox = { inner ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty() && placeholder != null) {
                            Text(placeholder, style = MaterialTheme.typography.bodyLarge,
                                color = scheme.outline)
                        }
                        inner()
                    }
                    suffix?.let {
                        Text(it, style = MaterialTheme.typography.labelMedium,
                            color = scheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp))
                    }
                    trailing?.let {
                        Box(Modifier.padding(start = 4.dp)) { it() }
                    }
                }
            })
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth().height(if (focused || isError) 2.dp else 1.dp).background(lineColor))
        supportingText?.let {
            Box(Modifier.padding(top = 6.dp)) {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.material3.LocalContentColor provides
                        (if (isError) scheme.error else scheme.onSurfaceVariant)
                ) { it() }
            }
        }
    }
}
