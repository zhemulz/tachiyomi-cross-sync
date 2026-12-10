package eu.kanade.presentation.more.settings.screen.data

import android.content.Intent
import android.net.Uri

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.data.sync.SyncYomiWorker
import eu.kanade.tachiyomi.data.sync.github.GitHubExtensionInventory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 同步设置界面 —— 支持两种后端。
 *
 * 界面口径：
 *   - 用"同步方式"二选一，不让用户理解"后端/传输层"这类概念
 *   - 令牌一律 PasswordVisualTransformation，保存后不再回显
 *   - 状态只显示脱敏后的结果（不含 token、不含完整错误堆栈）
 */
@Composable
internal fun syncYomiPreference(): Preference.PreferenceItem.TextPreference {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    val status by remember(context) { SyncYomiWorker.observeStatus(context) }
        .collectAsState(initial = SyncYomiWorker.status(context))
    val stage by SyncYomiWorker.syncProgress.collectAsState()
    val queued by remember(context) { SyncYomiWorker.observeQueuedSync(context) }
        .collectAsState(initial = false)
    val currentProgress = stage ?: "同步已排队，等待执行…".takeIf { queued }
    val subtitle = currentProgress ?: status

    if (open) {
        // "syncyomi" | "github"
        var mode by remember {
            mutableStateOf(
                if (SyncYomiWorker.backend(context) == "github") "github" else "syncyomi",
            )
        }
        var host by remember { mutableStateOf(SyncYomiWorker.host(context)) }
        var ghRepo by remember { mutableStateOf(SyncYomiWorker.githubRepo(context)) }
        var ghBranch by remember { mutableStateOf(SyncYomiWorker.githubBranch(context)) }
        var savedGitHubToken by remember { mutableStateOf(SyncYomiWorker.hasGitHubToken(context)) }
        var replacingGitHubToken by remember { mutableStateOf(false) }
        var pendingExtensions by remember { mutableStateOf<GitHubExtensionInventory?>(null) }
        var token by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var resetConfirmation by remember { mutableStateOf(false) }
        var installConfirmation by remember { mutableStateOf(false) }
        var periodic by remember { mutableStateOf(SyncYomiWorker.periodicSyncEnabled(context)) }
        var notice by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(mode, status, stage == null) {
            if (mode == "github" && stage == null) {
                pendingExtensions = SyncYomiWorker.pendingGitHubExtensions(context)
            }
        }

        fun openGitHub(path: String) {
            try {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com$path"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (_: android.content.ActivityNotFoundException) {
                error = "无法打开 GitHub"
            }
        }

        fun save(close: Boolean = false, action: suspend () -> Unit) {
            scope.launch {
                busy = true
                error = null
                try {
                    action()
                    token = ""
                    savedGitHubToken = SyncYomiWorker.hasGitHubToken(context)
                    replacingGitHubToken = false
                    if (close) open = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message ?: "无法保存配置"
                } finally {
                    busy = false
                }
            }
        }

        if (resetConfirmation || installConfirmation) {
            val reset = resetConfirmation
            AlertDialog(
                onDismissRequest = { resetConfirmation = false; installConfirmation = false },
                title = { Text(if (reset) "清除本机同步缓存？" else "安装同步来的插件？") },
                text = {
                    Text(
                        if (reset) {
                            "仅重置本次配置在此设备上的合并记录和插件清单缓存。书架、进度、下载和 GitHub 数据保留。下次同步会重新合并。"
                        } else {
                            "仅安装已添加插件仓库中找到的插件。请确认来源可信，Android 可能逐个请求授权。"
                        },
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        resetConfirmation = false
                        installConfirmation = false
                        save {
                            if (reset) {
                                SyncYomiWorker.clearGitHubSyncCache(context)
                            } else {
                                val installed = SyncYomiWorker.installPendingGitHubExtensions(context)
                                notice = "已安装 ${installed} 个插件。其他插件可能需先添加仓库，或在当前设备不可用。"
                            }
                            pendingExtensions = SyncYomiWorker.pendingGitHubExtensions(context)
                        }
                    }) { Text("确认") }
                },
                dismissButton = {
                    TextButton(onClick = { resetConfirmation = false; installConfirmation = false }) { Text("取消") }
                },
            )
        }

        AlertDialog(
            onDismissRequest = { if (!busy) open = false },
            title = { Text("多端同步") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("同步收藏、所属分类、章节已读、书签和阅读页码。")
                    Text(subtitle, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (currentProgress != null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                    }

                    // ---- 方式选择 ----
                    TextButton(enabled = !busy, onClick = { mode = "syncyomi"; error = null }) {
                        Text(if (mode == "syncyomi") "● 本地服务器" else "○ 本地服务器")
                    }
                    TextButton(enabled = !busy, onClick = { mode = "github"; error = null }) {
                        Text(if (mode == "github") "● GitHub 私有仓库" else "○ GitHub 私有仓库")
                    }

                    if (mode == "syncyomi") {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it; error = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("服务器 HTTPS 地址") },
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = token,
                            onValueChange = { token = it; error = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("API 令牌") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                        )
                    } else {
                        TextButton(enabled = !busy, onClick = { openGitHub("/new") }) { Text("新建私有仓库") }
                        TextButton(enabled = !busy, onClick = { openGitHub("/settings/personal-access-tokens/new") }) {
                            Text("创建 GitHub 令牌")
                        }
                        OutlinedTextField(
                            value = ghRepo,
                            onValueChange = { ghRepo = it; error = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("私有仓库（owner/repo）") },
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = ghBranch,
                            onValueChange = { ghBranch = it; error = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("分支") },
                            singleLine = true,
                        )
                        if (savedGitHubToken && !replacingGitHubToken) {
                            Text("GitHub 令牌已保存")
                            TextButton(enabled = !busy, onClick = { replacingGitHubToken = true }) {
                                Text("更换令牌")
                            }
                        } else {
                            OutlinedTextField(
                                value = token,
                                onValueChange = { token = it; error = null },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("访问令牌（只存本机）") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                            )
                        }
                        pendingExtensions?.repositories()?.forEach { url ->
                            Text(url)
                            TextButton(enabled = !busy, onClick = {
                                save {
                                    SyncYomiWorker.importGitHubExtensionStore(context, url)
                                    pendingExtensions = SyncYomiWorker.pendingGitHubExtensions(context)
                                }
                            }) { Text("添加同步来的仓库") }
                        }
                        pendingExtensions?.packages()?.takeIf { it.isNotEmpty() }?.let { packages ->
                            Text("同步来的未安装插件：")
                            TextButton(enabled = !busy, onClick = { installConfirmation = true }) {
                                Text("安装可用插件")
                            }
                            TextButton(enabled = !busy, onClick = {
                                save {
                                    SyncYomiWorker.setGitHubExtensionExclusions(context, packages, true)
                                    pendingExtensions = SyncYomiWorker.pendingGitHubExtensions(context)
                                    notice = "已移除当前待安装插件"
                                }
                            }) { Text("全部移出同步清单") }
                            packages.forEach { name ->
                                Text(name)
                                TextButton(enabled = !busy, onClick = {
                                    save {
                                        SyncYomiWorker.setGitHubExtensionExclusions(context, listOf(name), true)
                                        pendingExtensions = SyncYomiWorker.pendingGitHubExtensions(context)
                                        notice = "已移出同步清单"
                                    }
                                }) { Text("移除此插件") }
                            }
                        }
                    }

                    if (mode == "github") {
                        pendingExtensions?.excludedPackages()?.takeIf { it.isNotEmpty() }?.let { names ->
                            TextButton(enabled = !busy, onClick = {
                                save {
                                    SyncYomiWorker.setGitHubExtensionExclusions(context, names, false)
                                    pendingExtensions = SyncYomiWorker.pendingGitHubExtensions(context)
                                    notice = "已恢复 ${names.size} 个插件"
                                }
                            }) { Text("恢复已移除的插件（${names.size}）") }
                        }
                    }
                    if (mode == "github" && SyncYomiWorker.backend(context) == "github") {
                        TextButton(enabled = !busy, onClick = {
                            periodic = !periodic
                            SyncYomiWorker.setPeriodicSync(context, periodic)
                        }) {
                            Text(if (periodic) "同步频率：启动时及每 12 小时" else "同步频率：仅启动时")
                        }
                        TextButton(enabled = !busy && currentProgress == null, onClick = { resetConfirmation = true }) {
                            Text("清除本机同步缓存")
                        }
                    }
                    notice?.let { Text(it) }
                    error?.let { Text(it) }

                    if (SyncYomiWorker.isConfigured(context)) {
                        TextButton(enabled = !busy && currentProgress == null, onClick = {
                            SyncYomiWorker.syncNow(context, replacePending = true)
                        }) { Text("立即同步") }
                    }
                }
            },
            confirmButton = {
                val ready = when (mode) {
                    "syncyomi" -> host.isNotBlank() && token.isNotBlank()
                    else -> ghRepo.split('/').let { it.size == 2 && it.none(String::isBlank) } &&
                        (token.isNotBlank() || savedGitHubToken && !replacingGitHubToken &&
                            ghRepo.trim().equals(SyncYomiWorker.githubRepo(context), ignoreCase = true) &&
                            ghBranch.trim().ifBlank { "main" } == SyncYomiWorker.githubBranch(context))
                }
                TextButton(
                    enabled = !busy && ready,
                    onClick = {
                        save {
                            if (mode == "syncyomi") {
                                SyncYomiWorker.configure(context, host, token)
                            } else {
                                val parts = ghRepo.split('/')
                                SyncYomiWorker.configureGitHub(
                                    context,
                                    owner = parts[0].trim(),
                                    repo = parts[1].trim(),
                                    branch = ghBranch.ifBlank { "main" },
                                    token = token,
                                )
                            }
                        }
                    },
                ) { Text("保存并同步") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { save(close = true) { SyncYomiWorker.disable(context) } }) {
                    Text("停用同步")
                }
            },
        )
    }

    return Preference.PreferenceItem.TextPreference(
        title = "多端同步",
        subtitle = subtitle,
        onClick = {
            open = true
        },
    )
}
