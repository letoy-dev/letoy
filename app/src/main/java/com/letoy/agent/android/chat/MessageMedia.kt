package com.letoy.agent.android.chat

import android.content.ClipData
import android.graphics.Bitmap
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.letoy.agent.android.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import com.letoy.agent.android.ui.LetoyDialog
import com.letoy.agent.android.ui.LetoyIcons
import com.letoy.agent.android.ui.LetoyOutlinedButton
import com.letoy.agent.android.ui.LetoyTextButton
import com.letoy.agent.android.ui.runtimeSummary
import com.letoy.agent.android.ui.splitFencedCode
import com.letoy.agent.android.ui.splitTableCells

/** 消息图/待发图：后台线程解码 + LRU 缓存（主线程解码滚动时会卡帧）。
 *  [square] 给了就裁成正方形缩略图（输入框里的待发图）——原来按 64dp 宽限边、
 *  280dp 高限边等比缩，竖长图会把输入框撑到两百多 dp 高。
 *  [viewable]：点图全屏查看（可存到「下载」）——聊天气泡里的收发图都开。
 *  读不到（文件已清）：普通图整块不渲染；方形缩略图留占位。 */
@Composable
internal fun ChatImage(
    path: String,
    maxEdge: Dp = 220.dp,
    square: Dp? = null,
    viewable: Boolean = false,
    onDecodeFailed: (() -> Unit)? = null,
) {
    var bitmap by remember(path) { mutableStateOf<Bitmap?>(null) }
    var decoded by remember(path) { mutableStateOf(false) }
    var viewing by remember(path) { mutableStateOf(false) }
    LaunchedEffect(path) {
        decoded = false
        val bmp = withContext(Dispatchers.IO) { ImageAttach.decodeCached(path) }
        bitmap = bmp
        decoded = true
        if (bmp == null) onDecodeFailed?.invoke()
    }
    val bmp = bitmap
    if (square != null) {
        val shape = RoundedCornerShape(12.dp)
        if (bmp == null) {
            Box(Modifier.size(square).clip(shape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .08f)))
        } else {
            Image(bitmap = bmp.asImageBitmap(), contentDescription = if (viewable) stringResource(R.string.chat_image_desc) else null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(square).clip(shape)
                    .then(if (viewable) Modifier.clickable { viewing = true } else Modifier))
        }
        if (viewing) ImageViewer(path) { viewing = false }
        return
    }
    if (bmp == null) return
    val description = stringResource(R.string.chat_image_desc)
    Image(bitmap = bmp.asImageBitmap(), contentDescription = description,
        contentScale = ContentScale.Fit,
        modifier = Modifier.widthIn(max = maxEdge).heightIn(max = 300.dp)
            .clip(RoundedCornerShape(16.dp))
            .then(if (viewable) Modifier.clickable { viewing = true } else Modifier))
    if (viewing) ImageViewer(path) { viewing = false }
}

/** 全屏看图：沉浸式黑底（状态栏/导航栏一并隐藏，上下不再露一截系统栏），双指缩放/拖动、
 *  双击放大复原，单击关闭；底部「保存到下载」「分享」。
 *  全屏图按 2048 限边另解一份（气泡缩略图只有 720，放大会糊），不进 LRU。 */
@Composable
private fun ImageViewer(path: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember(path) { mutableStateOf(false) }
    var big by remember(path) { mutableStateOf<Bitmap?>(null) }
    var loaded by remember(path) { mutableStateOf(false) }
    LaunchedEffect(path) {
        loaded = false
        big = withContext(Dispatchers.IO) { ImageAttach.decodeSampled(path, 2048) ?: ImageAttach.decodeCached(path) }
        loaded = true
    }
    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        ImmersiveDialogWindow()
        Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {
            detectTapGestures(onTap = { onDismiss() })
        }) {
            val b = big
            when {
                b != null -> ZoomableImage(b, onTap = onDismiss)
                !loaded -> CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp),
                    color = Color.White, strokeWidth = 2.dp)
                else -> Text(stringResource(R.string.chat_image_missing), color = Color.White.copy(alpha = 0.72f),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.align(Alignment.Center))
            }
            Row(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 32.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ViewerAction(LetoyIcons.Download, stringResource(R.string.chat_image_save)) {
                    if (saving) return@ViewerAction
                    saving = true
                    scope.launch {
                        val msg = withContext(Dispatchers.IO) {
                            val f = java.io.File(path)
                            runCatching { com.letoy.agent.android.core.util.InboxTransfer.exportFile(context, f) }
                                .fold({ r ->
                                    if (r is com.letoy.agent.android.core.util.InboxTransfer.ExportResult.Saved)
                                        context.getString(R.string.chat_image_saved_fmt, r.displayName)
                                    else context.getString(R.string.chat_image_save_failed_fmt, "Android < 10")
                                }, { e -> context.getString(R.string.chat_image_save_failed_fmt, e.message ?: "?") })
                        }
                        saving = false
                        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                ViewerAction(LetoyIcons.Share, stringResource(R.string.chat_image_share)) {
                    scope.launch {
                        val err = withContext(Dispatchers.IO) {
                            runCatching { ImageAttach.share(context, path) }.exceptionOrNull()
                        }
                        if (err != null) {
                            android.widget.Toast.makeText(context,
                                context.getString(R.string.chat_image_share_failed_fmt, err.message ?: "?"),
                                android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }
}

/** Dialog 窗口铺满整屏并隐藏系统栏：Dialog 默认不画到状态栏/导航栏下面，黑底上下会露出
 *  两截系统栏（视觉割裂）。从边缘滑入可临时唤出系统栏。 */
@Composable
private fun ImmersiveDialogWindow() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            window.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
            WindowCompat.setDecorFitsSystemWindows(window, false)
            @Suppress("DEPRECATION")
            run {
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
            }
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= 30)
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            WindowCompat.getInsetsController(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {}
    }
}

/** 看大图的可缩放图层：双指缩放（1–5 倍，以双指中点为锚）、放大后单指拖动（不拖出图边）、
 *  双击在 1 倍与 2.5 倍间切换（以点按处为锚），单击 = [onTap]。 */
@Composable
private fun ZoomableImage(bitmap: Bitmap, onTap: () -> Unit) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    // 平移上限：等比铺满后的图在当前倍数下超出视口的那一半（没超出就不让动）
    fun clamp(o: Offset, s: Float): Offset {
        if (box.width == 0 || box.height == 0) return Offset.Zero
        val fit = minOf(box.width.toFloat() / bitmap.width, box.height.toFloat() / bitmap.height)
        val mx = maxOf(0f, (bitmap.width * fit * s - box.width) / 2f)
        val my = maxOf(0f, (bitmap.height * fit * s - box.height) / 2f)
        return Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
    }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Image(bitmap = image, contentDescription = stringResource(R.string.chat_image_desc),
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize()
            .onSizeChanged { box = it }
            .pointerInput(bitmap) {
                detectTapGestures(onTap = { onTap() }, onDoubleTap = { p ->
                    if (scale > 1.01f) { scale = 1f; offset = Offset.Zero }
                    else {
                        val ns = 2.5f
                        val c = Offset(box.width / 2f, box.height / 2f)
                        offset = clamp((p - c) * (1f - ns), ns)
                        scale = ns
                    }
                })
            }
            .pointerInput(bitmap) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val ns = (scale * zoom).coerceIn(1f, 5f)
                    val c = Offset(box.width / 2f, box.height / 2f)
                    // 双指中点下的那个图上的点缩放前后不动：p = c + (q-c)*s + off
                    val next = centroid - c - (centroid - c - offset) * (ns / scale) + pan
                    offset = clamp(next, ns)
                    scale = ns
                }
            }
            .graphicsLayer {
                scaleX = scale; scaleY = scale
                translationX = offset.x; translationY = offset.y
            })
}

@Composable
private fun ViewerAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(50), color = Color.White.copy(alpha = .16f)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(18.dp), tint = Color.White)
            Spacer(Modifier.width(8.dp))
            Text(label, color = Color.White, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** 回复里引用的一张图（Markdown 图片语法 / 正文提到的图片路径）：后台换算成本地文件
 *  （网图下载缓存、guest 路径映射宿主），到手后按消息图渲染、可点开全屏。
 *  [quietIfMissing]：正文顺口提到的路径找不到就不显示；Markdown 图片语法明确要给人看，
 *  找不到时留一行灰字说明（带说明文字/路径），不让图悄无声息地消失。 */
@Composable
internal fun RefImage(src: String, alt: String = "", quietIfMissing: Boolean = false) {
    val context = LocalContext.current
    // 未解析 = null；解析失败或解码非位图 = ""（区分「还在找」与「确实不可用」）
    var local by remember(src) { mutableStateOf<String?>(null) }
    LaunchedEffect(src) {
        local = withContext(Dispatchers.IO) { ImageAttach.resolveRef(context, src)?.absolutePath } ?: ""
    }
    when (val p = local) {
        null -> if (!quietIfMissing) Box(Modifier.size(width = 160.dp, height = 100.dp).clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .06f)))
        "" -> if (!quietIfMissing) Text(stringResource(R.string.chat_image_missing) + " · " + alt.ifBlank { src },
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        else -> ChatImage(p, maxEdge = 300.dp, viewable = true, onDecodeFailed = { local = "" })
    }
}

/** 正文提到的图片路径（`/root/out/chart.png`、`~/a.jpg`、https://…/x.png），去掉已用
 *  Markdown 图片语法渲染过的，最多 6 张，排在正文下方。 */
@Composable
internal fun ReferencedImages(text: String) {
    val refs = remember(text) { imageRefsIn(text) }
    if (refs.isEmpty()) return
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        refs.forEach { RefImage(it, quietIfMissing = true) }
    }
}

private val mdImageAny = Regex("!\\[[^\\]]*\\]\\(\\s*<?([^)\\s>]+)>?[^)]*\\)")
private val bareImageRef = Regex(
    "(?<![\\w/.~-])((?:https?://|~/|/)[^\\s`'\"()<>\\[\\]]+?\\.(?:png|jpe?g|webp|gif|bmp)(?:\\?[^\\s`'\"()<>\\[\\]]+)?)(?![\\w/])",
    RegexOption.IGNORE_CASE)

/** 正文里要随消息显示的图片引用：先剥离围栏代码块避免误抓示例命令里的 URL，
 *  再收段落内嵌 Markdown 图片 + 顺口提到的图片路径/带参链接（去重，最多 6 张）。 */
internal fun imageRefsIn(text: String): List<String> = splitFencedCode(text)
    .asSequence()
    .filter { (lang, _) -> lang == null }
    .flatMap { (_, body) -> body.lineSequence() }
    .filterNot { mdImageLine.matches(it.trimEnd()) }
    .flatMap { line ->
        mdImageAny.findAll(line).map { it.groupValues[1] } +
            bareImageRef.findAll(line.replace(mdImageAny, " ")).map { it.groupValues[1] }
    }
    .distinct().take(6).toList()

