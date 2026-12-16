// SPDX-License-Identifier: Apache-2.0
package com.letoy.agent.android.settings

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.letoy.agent.android.ui.*
import com.letoy.agent.android.ui.theme.LetoyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R

/**
 * 开源许可与第三方声明页（设置 → 关于 → 开源许可）。
 * 许可文本由构建期 syncLicenses 任务同步至 assets/licenses/，完全离线可读。
 */
class LicensesActivity : LetoyActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LetoyTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    LicensesScreen(onBack = ::finish)
                }
            }
        }
    }
}

private data class LicenseEntry(
    val title: String,
    val subtitle: String,
    val assetFiles: List<String>,
)

@Composable
private fun LicensesScreen(onBack: () -> Unit) {
    var active by remember { mutableStateOf<LicenseEntry?>(null) }

    BackHandler(enabled = active != null) { active = null }

    val entry = active
    if (entry != null) {
        LicenseDetailView(entry = entry, onBack = { active = null })
        return
    }

    val projectEntries = remember {
        listOf(
            LicenseEntry("letoy", "Apache-2.0", listOf("licenses/LICENSE")),
            LicenseEntry("NOTICE", "Copyright 2026 letoy-dev", listOf("licenses/NOTICE")),
        )
    }
    val summaryTitle = stringResource(R.string.licenses_summary_title)
    val summarySub = stringResource(R.string.licenses_summary_sub)
    val thirdPartyEntries = remember(summaryTitle, summarySub) {
        listOf(
            LicenseEntry(summaryTitle, summarySub, listOf("licenses/THIRD-PARTY-NOTICES.md")),
            LicenseEntry("proot (5.1.107.102)", "GPL-2.0-or-later · termux/proot", listOf("licenses/GPL-2.0.txt")),
            LicenseEntry(
                "talloc (2.5.0)",
                "LGPL-3.0-or-later · samba.org",
                listOf("licenses/LGPL-3.0.txt", "licenses/GPL-3.0.txt"),
            ),
            LicenseEntry(
                "libandroid-shmem (0.7)",
                "BSD-3-Clause · termux/libandroid-shmem",
                listOf("licenses/libandroid-shmem-BSD-3-Clause.txt"),
            ),
            LicenseEntry("JetBrains Mono", "SIL OFL 1.1 · JetBrains", listOf("licenses/JetBrainsMono-OFL.txt")),
            LicenseEntry(
                "AndroidX, Jetpack Compose & Kotlin",
                "Apache-2.0",
                listOf("licenses/Apache-2.0.txt"),
            ),
            LicenseEntry("Lucide Icons", "ISC", listOf("licenses/Lucide-ISC.txt")),
        )
    }

    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .fadingEdges(topInset, 0.dp)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = topInset + 8.dp, bottom = 24.dp)
                .navigationBarsPadding(),
        ) {
            SettingsSection(stringResource(R.string.licenses_section_project), first = true)
            SettingsCard(padded = false) {
                projectEntries.forEachIndexed { idx, item ->
                    if (idx > 0) SettingsDivider()
                    SettingsRow(item.title, item.subtitle, chevron = true, onClick = { active = item })
                }
            }

            SettingsSection(stringResource(R.string.licenses_section_third_party))
            SettingsCard(padded = false) {
                thirdPartyEntries.forEachIndexed { idx, item ->
                    if (idx > 0) SettingsDivider()
                    SettingsRow(item.title, item.subtitle, chevron = true, onClick = { active = item })
                }
            }

            SettingsSection(stringResource(R.string.licenses_section_runtime))
            SettingsCard {
                Text(
                    stringResource(R.string.licenses_runtime_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        SettingsHeader(stringResource(R.string.licenses_title), onBack)
    }
}

@Composable
private fun LicenseDetailView(entry: LicenseEntry, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val loadFailed = stringResource(R.string.licenses_load_failed)
    var content by remember(entry) { mutableStateOf<String?>(null) }

    LaunchedEffect(entry) {
        content = withContext(Dispatchers.IO) {
            runCatching {
                entry.assetFiles.joinToString("\n\n" + "─".repeat(40) + "\n\n") { path ->
                    ctx.assets.open(path).bufferedReader().use { it.readText().trim() }
                }
            }.getOrElse { loadFailed }
        }
    }

    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopBarHeight
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .fadingEdges(topInset, 0.dp)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = topInset + 12.dp, bottom = 24.dp)
                .navigationBarsPadding(),
        ) {
            SelectionContainer {
                Text(
                    text = content ?: "…",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        SettingsHeader(entry.title, onBack)
    }
}
