package com.letoy.agent.android.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.letoy.agent.android.R
import java.io.File
import com.letoy.agent.android.ui.LetoyField
import com.letoy.agent.android.ui.LetoyPrimaryButton

/**
 * 项目浮层（协议 12）：新会话选工作目录。列表来自 GET /projects
 * （root 下的一级子目录并上会话表出现过的其他 cwd），「主目录」= 不带 cwd；
 * 新建项目 POST /projects（服务端校验 [A-Za-z0-9._-]{1,64}）。
 *
 * 只在新会话时打开（TopBar 副标题入口）：会话 cwd 建会话时定死（resume 文件按
 * cwd 存），已有会话不能换。选择落在 ChatState.draftCwd，newSession() 保留。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProjectSheet(state: ChatState, onDismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var newName by remember { mutableStateOf("") }
    var newPath by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var createErr by remember { mutableStateOf<String?>(null) }
    fun create() {
        val name = newName.trim()
        val path = newPath.trim()
        if ((name.isEmpty() && path.isEmpty()) || creating) return
        creating = true; createErr = null
        state.createProject(name, path) { err, path ->
            creating = false
            if (err == null) {
                path?.let { state.draftCwd = it } // 建好直接选中新项目
                onDismiss()
            } else createErr = err
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, dragHandle = null,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SheetHeader(stringResource(R.string.chat_project_pick), back = false, onIcon = onDismiss)
            SheetGroup {
                SheetOption(stringResource(R.string.chat_project_home), null, state.draftCwd == null) {
                    state.draftCwd = null
                    onDismiss()
                }
            }
            if (state.projects.isNotEmpty()) SheetGroup {
                state.projects.forEachIndexed { i, p ->
                    if (i > 0) SheetRowDivider()
                    // 副标题：N 个会话 · git（目录里有 .git 才标）
                    val sub = listOf(stringResource(R.string.chat_project_sessions_fmt, p.sessions),
                        if (p.git) "git" else null).filterNotNull().joinToString(" · ")
                    SheetOption(p.name.ifBlank { File(p.path).name }, sub, state.draftCwd == p.path) {
                        state.draftCwd = p.path
                        onDismiss()
                    }
                }
            }
            SheetGroup {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                    LetoyField(newName, { newName = it; createErr = null },
                        label = stringResource(R.string.chat_project_new_hint),
                        singleLine = true, isError = createErr != null,
                        // 出错显示错误，否则常驻格式约束（0.46.117：约束不再挤进标签）
                        supportingText = { Text(createErr ?: stringResource(R.string.chat_project_new_note)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(10.dp))
                    LetoyField(newPath, { newPath = it; createErr = null },
                        label = stringResource(R.string.chat_project_path_hint),
                        placeholder = stringResource(R.string.chat_project_path_ph),
                        singleLine = true, isError = createErr != null,
                        supportingText = { Text(stringResource(R.string.chat_project_path_note)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { create() }),
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(10.dp))
                    LetoyPrimaryButton(stringResource(R.string.chat_project_new_btn),
                        onClick = { create() },
                        enabled = (newName.isNotBlank() || newPath.isNotBlank()) && !creating)
                }
            }
            SheetNote(stringResource(R.string.chat_project_note))
        }
    }
}
