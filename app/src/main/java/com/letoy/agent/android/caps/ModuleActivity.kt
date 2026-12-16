package com.letoy.agent.android.caps

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyTextButton
import androidx.compose.material3.Text
import androidx.compose.ui.res.stringResource
import com.letoy.agent.android.ui.theme.LetoyTheme
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.IntOffset
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R

/** 模块库：列表 → 详情 → 编辑/新建。管理模块定义与启用状态，材料只读。 */
class ModuleActivity : LetoyActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val startNew = intent?.getBooleanExtra(EXTRA_NEW, false) == true
        setContent {
            LetoyTheme {
                Surface(color = MaterialTheme.colorScheme.background) { ModuleHost(startNew, ::finish) }
            }
        }
    }

    companion object {
        /** 从聊天页「+」进来时直接打开新建模块页 */
        const val EXTRA_NEW = "new_module"
    }
}

private sealed interface Route {
    data object List : Route
    data class Detail(val id: String) : Route
    data class Edit(val id: String?) : Route
}

@Composable
private fun ModuleHost(startNew: Boolean, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var route by remember { mutableStateOf<Route>(if (startNew) Route.Edit(null) else Route.List) }
    @Suppress("UNUSED_VARIABLE") val rev = ModulesRepo.revision
    LaunchedEffect(Unit) { ModulesRepo.reload(ctx) }
    BackHandler {
        when (route) {
            Route.List -> onClose()
            is Route.Detail -> route = Route.List
            is Route.Edit -> route = (route as Route.Edit).id?.let { Route.Detail(it) } ?: Route.List
        }
    }
    val mods = ModulesRepo.modules
    var gate by remember { mutableStateOf<Pair<ModuleInfo, List<MissingMaterial>>?>(null) }
    var gateErr by remember { mutableStateOf<String?>(null) }
    var togglingIds by remember { mutableStateOf(setOf<String>()) }
    fun toggleModule(m: ModuleInfo, on: Boolean) {
        if (m.id in togglingIds) return
        if (!on) { ModulesRepo.setEnabled(ctx, m.id, false); return }
        togglingIds = togglingIds + m.id
        ModulesRepo.enableChecked(ctx, m.id, true, null) { r ->
            togglingIds = togglingIds - m.id
            when {
                r.ok -> {}
                r.error == "missing_materials" -> gate = m to r.missing
                r.error == "verify_failed" -> gateErr = ctx.getString(R.string.module_gate_verify_failed_fmt, r.output.take(300))
                else -> gateErr = r.error ?: ctx.getString(R.string.module_gate_enable_failed)
            }
        }
    }
    // 页面左右滑动：列表(0) → 详情(1) → 编辑(2)，返回时反向
    fun depth(r: Route) = when (r) {
        Route.List -> 0
        is Route.Detail -> 1
        is Route.Edit -> 2
    }
    AnimatedContent(targetState = route, transitionSpec = {
        val forward = depth(targetState) >= depth(initialState)
        val slide = tween<IntOffset>(300, easing = FastOutSlowInEasing)
        (slideInHorizontally(slide) { if (forward) it else -it / 3 } + fadeIn(tween(200)))
            .togetherWith(slideOutHorizontally(slide) { if (forward) -it / 3 else it } + fadeOut(tween(150)))
            .using(SizeTransform(clip = true) { _, _ -> tween(300) })
    }, label = "moduleNav") { r ->
    when (r) {
        Route.List -> ModuleLibraryPage(
            modules = mods, materials = ModulesRepo.materials, loading = !ModulesRepo.loaded && ModulesRepo.loadError == null,
            loadError = if (!ModulesRepo.loaded) ModulesRepo.loadError else null,
            onRetry = { ModulesRepo.reload(ctx) },
            onBack = onClose,
            onOpen = { route = Route.Detail(it.id) },
            onToggle = { m, on -> toggleModule(m, on) },
            onCreate = { route = Route.Edit(null) })
        is Route.Detail -> {
            val m = mods.firstOrNull { it.id == r.id }
            if (m == null) LaunchedEffect(Unit) { route = Route.List }
            else ModuleDetailPage(
                module = m, materialsIn = ModulesRepo.materials, onBack = { route = Route.List },
                onToggle = { on -> toggleModule(m, on) },
                onEdit = { route = Route.Edit(m.id) })
        }
        is Route.Edit -> ModuleEditorPage(
            existing = mods.firstOrNull { it.id == r.id },
            materials = ModulesRepo.materials,
            onBack = { route = r.id?.let { Route.Detail(it) } ?: Route.List },
            onSave = { name, tagline, prompt, requires, perms, verify, done ->
                if (r.id == null) ModulesRepo.create(ctx, name, tagline, prompt, requires, perms, verify) { err ->
                    done(err); if (err == null) route = Route.List
                } else ModulesRepo.update(ctx, r.id, name, tagline, prompt, requires, perms, verify) { err ->
                    done(err); if (err == null) route = Route.Detail(r.id)
                }
            },
            onDelete = { done ->
                val id = r.id ?: return@ModuleEditorPage
                ModulesRepo.remove(ctx, id) { err -> done(err); if (err == null) route = Route.List }
            })
    }
    }
    // 弹窗放在 AnimatedContent 外面：路由过渡动画期间不会同时渲染双份对话框
    gate?.let { (m, miss) ->
        EnableGateDialog(m, miss, null, onDismiss = { gate = null }, onDone = { gate = null })
    }
    gateErr?.let { msg ->
        LetoyDialog(onDismissRequest = { gateErr = null },
            text = { Text(msg) },
            confirmButton = { LetoyTextButton(onClick = { gateErr = null }) {
                Text(stringResource(android.R.string.ok)) } })
    }
}
