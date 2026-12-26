package com.letoy.agent.android.worker

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letoy.agent.android.runtime.RuntimeService
import com.letoy.agent.android.ui.theme.LetoyTheme
import com.letoy.agent.android.LetoyActivity
import com.letoy.agent.android.R
import com.letoy.agent.android.setup.LoginActivity
import com.letoy.agent.android.terminal.TerminalActivity

/** 单个 Worker 的设置页（入口：设置 → Worker 类目下的 Worker 列表）。
 *  Worker 由 workerd 注册表决定，这里不再只认 claude/codex。 */
class WorkerDetailActivity : LetoyActivity() {
    private val repo by lazy { WorkerRepo(this) }
    private var worker: String = "claude"
    /** 目录拉取中（模型类目底部转圈 + 行禁点；repo 串行队列保证不会并发拉） */
    private var fetching by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        worker = intent.getStringExtra("worker")?.takeIf { it.isNotBlank() } ?: "claude"
        enableEdgeToEdge()
        setContent {
            LetoyTheme {
                val info = repo.workers.find { it.id == worker }
                WorkerDetailPage(info, repo.providers.filter { it.worker == worker },
                    repo.loading, repo.error, { repo.load() }, repo::mutate,
                    { body -> repo.select(worker, body) },
                    ::openTerminal, ::finish,
                    workerId = worker, label = WorkerInfo.labelOf(worker, repo.workers),
                    workersLoaded = repo.workers.isNotEmpty(),
                    fetching = fetching, onFetchModels = ::fetchModels,
                    onLogin = ::openLogin)
            }
        }
        if (!RuntimeService.isRunning()) Toast.makeText(this, getString(R.string.providers_need_runtime), Toast.LENGTH_SHORT).show()
    }

    /** 拉模型清单（手动点行 / 保存 Provider 后自动）：转圈期间行禁点。
     *  providerId == null 表示当前激活的是内置 CLI 登录 Provider。 */
    private fun fetchModels(providerId: String?) {
        if (fetching) return
        fetching = true
        if (providerId == null) repo.fetchLoginModels(worker) { fetching = false }
        else repo.fetchModels(providerId) { fetching = false }
    }

    override fun onResume() {
        super.onResume()
        repo.load() // 失败态给重试，不因 isRunning=false 跳过
    }

    override fun onDestroy() {
        repo.close()
        super.onDestroy()
    }

    /** CLI 登录引导：跳终端并自动执行登录命令。 */
    private fun openTerminal(cmd: String) {
        startActivity(Intent(this, TerminalActivity::class.java).putExtra("cmd", cmd))
    }

    /** 原生登录页。settings 入口默认「仅登录、不切走当前 Provider」；
     *  已登录时传 force=true，点「重新登录」才能真正重新授权/换号。 */
    private fun openLogin() {
        val already = repo.workers.find { it.id == worker }?.auth?.loginReady == true
        startActivity(Intent(this, LoginActivity::class.java)
            .putExtra("worker", worker).putExtra("from", "settings")
            .putExtra("useAfterLogin", false)
            .putExtra("force", already))
    }
}
