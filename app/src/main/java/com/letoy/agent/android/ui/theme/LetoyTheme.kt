package com.letoy.agent.android.ui.theme

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.letoy.agent.android.R

// letoy 固定品牌色板（不走 Material You 动态取色，保持品牌黄）
private val LightScheme = lightColorScheme(
    // 0.46.119：补齐 Material3 的 color role。原来只传了 15 个，没传的会回退到
    // Material 基线调色板（紫系）——FilterChip 选中态、FilledTonalButton 会变成淡紫，
    // 和品牌黄 + 中性灰的整体语言完全打架。这里把组件会用到的 role 全部显式给值：
    // 次级容器用品牌浅黄（和用户气泡同色），文字强调色 tertiary 用深琥珀（黄当文字对比度不够）。
    primary = Color(0xFFF5C518),          // 品牌黄：点缀、选中、发送键
    onPrimary = Color(0xFF1A2330),
    primaryContainer = Color(0xFFFBEFC5), // 用户气泡底 / chip 选中底
    onPrimaryContainer = Color(0xFF4A3F14),
    secondary = Color(0xFF5F6B7A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFBEFC5), // 品牌浅黄（原来是基线淡紫）
    onSecondaryContainer = Color(0xFF4A3F14),
    tertiary = Color(0xFF8A6D00),           // 深琥珀：文字按钮 / 链接（白底 4.9:1）
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFF3CC),
    onTertiaryContainer = Color(0xFF3D3000),
    background = Color(0xFFFAFAFA),
    onBackground = Color(0xFF1B1F24),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1B1F24),
    surfaceVariant = Color(0xFFF0F1F3),
    onSurfaceVariant = Color(0xFF5F6B7A),
    surfaceTint = Color(0xFFFFFFFF),        // 关掉 tonal elevation 的紫色叠加（改用阴影表达层级）
    inverseSurface = Color(0xFF2E3A47),
    inverseOnSurface = Color(0xFFF0F1F3),
    inversePrimary = Color(0xFFF5C518),
    error = Color(0xFFD93025),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE8E6),
    onErrorContainer = Color(0xFF8C1D18),
    outline = Color(0xFF9AA3AF),
    outlineVariant = Color(0xFFE5E7EA),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFE8EAED),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFAFB),
    surfaceContainer = Color(0xFFF0F1F3),
    surfaceContainerHigh = Color(0xFFEBECEE),
    surfaceContainerHighest = Color(0xFFE5E7EA),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFFF5C518),
    onPrimary = Color(0xFF1A2330),
    primaryContainer = Color(0xFF4A3F14),   // 0.46.123：原 #3A3524 偏灰，深色下 chip 选中发浑浊
    onPrimaryContainer = Color(0xFFF3E5B8),
    secondary = Color(0xFF98A4B6),
    onSecondary = Color(0xFF10161F),
    secondaryContainer = Color(0xFF4A3F14),
    onSecondaryContainer = Color(0xFFF3E5B8),
    tertiary = Color(0xFFE0B84C),           // 深底上的琥珀要提亮，保证对比度
    onTertiary = Color(0xFF2A2200),
    tertiaryContainer = Color(0xFF4A3E12),
    onTertiaryContainer = Color(0xFFF5E6B0),
    background = Color(0xFF0F141C),
    onBackground = Color(0xFFE8ECF2),
    surface = Color(0xFF1C2532),
    onSurface = Color(0xFFE8ECF2),
    surfaceVariant = Color(0xFF222C3B),
    onSurfaceVariant = Color(0xFF98A4B6),
    surfaceTint = Color(0xFF1C2532),
    inverseSurface = Color(0xFFE8ECF2),
    inverseOnSurface = Color(0xFF1C2532),
    inversePrimary = Color(0xFF6B5300),
    error = Color(0xFFF28B82),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
    outline = Color(0xFF6E7A8C),
    outlineVariant = Color(0xFF2E3A47),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF2A3543),
    surfaceDim = Color(0xFF0B0F16),
    surfaceContainerLowest = Color(0xFF141B24),
    surfaceContainerLow = Color(0xFF1A222D),
    surfaceContainer = Color(0xFF222C3B),
    surfaceContainerHigh = Color(0xFF28333F),
    surfaceContainerHighest = Color(0xFF2E3A47),
)


/**
 * 应用字号表。
 *
 * 之前主题没定义 Typography，全用 Material 3 默认；业务代码又散着 12 种硬编码字号
 * （11/12/13/14/15/17/18/19/20/22/24/26），相邻档只差 1sp，且同一个「页面标题」
 * 角色在抽屉是 28、设置页是 16、弹窗是 24——层级看不出来。
 *
 * 这里收成 6 档，相邻至少差 2sp：
 *   headlineLarge  26  品牌标（抽屉顶部「letoy」）
 *   headlineMedium 22  页面标题（设置/Worker/Caps/Quota 等内页）
 *   headlineSmall  20  弹窗标题
 *   titleMedium    16  卡片标题 / 列表行标题 / 聊天气泡顶部
 *   bodyLarge      16  UI 正文（列表项、说明段）
 *   bodySmall      13  次要说明（时间、meta、步骤明细）
 *   labelSmall     11  极小标签
 * 聊天正文单独用 ChatFontSize = 15（阅读区，比 UI 正文小一档，0.38 起就是这个口径）。
 */
private val LetoyTypography = Typography(
    headlineLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 26.sp, lineHeight = 32.sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
    headlineSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 22.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 19.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.Normal, fontSize = 11.sp, lineHeight = 14.sp),
)

private val LocalDarkTheme = androidx.compose.runtime.compositionLocalOf { false }

/** 浮在内容上的按钮/输入卡底色：浅色纯白，深色比背景亮一档（感知 forceDark）。 */
@Composable
fun floatingColor() = MaterialTheme.colorScheme.let {
    if (LocalDarkTheme.current || isSystemInDarkTheme()) it.surfaceContainerHigh else it.surface
}

@Composable
fun LetoyTheme(forceDark: Boolean = false, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = forceDark || isSystemInDarkTheme()
    // 安全链接打开器：畸形 URL 或无可用浏览器时不崩，自动复制并提示
    val safeUriHandler = remember(ctx) {
        object : UriHandler {
            override fun openUri(uri: String) {
                val ok = runCatching {
                    val parsed = Uri.parse(uri)
                    val scheme = parsed.scheme?.lowercase()
                    require(scheme == "http" || scheme == "https") { "unsupported scheme" }
                    require(!parsed.host.isNullOrBlank()) { "empty host" }
                    val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(intent)
                }.isSuccess
                if (!ok) {
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("url", uri))
                    }
                    runCatching {
                        Toast.makeText(ctx, ctx.getString(R.string.login_no_browser_copied), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
    MaterialTheme(
        colorScheme = if (dark) DarkScheme else LightScheme,
        typography = LetoyTypography,
    ) {
        CompositionLocalProvider(
            LocalDarkTheme provides dark,
            LocalUriHandler provides safeUriHandler,
            content = content,
        )
    }
}
