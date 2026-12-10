package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreJob
import eu.kanade.tachiyomi.data.sync.github.GitHubSyncTransport
import eu.kanade.tachiyomi.data.sync.github.GitHubExtensionInventory
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.domain.extension.repository.ExtensionStoreRepository
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 同步 Worker —— WorkManager 入口，支持两种后端。
 *
 * 选择：prefs.backend == "github" → GitHubSyncTransport；否则走现有 SyncYomi。
 *
 * 共享不变式（两后端一致）：
 *   - 三方合并，base = 上次确认落地的仓库快照
 *   - CAS 条件写入；冲突重读重试，base 保持不变
 *   - 只有本地 apply 成功后才推进 cursor 与 base
 *   - token 只存本地，不进日志、不进仓库
 */
class SyncYomiWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // Jobs persisted by a previous APK can run before its first foreground launch.
        if (ON_DEMAND !in tags && EVERY_12_HOURS !in tags) return@withContext Result.success()
        mutex.withLock {
            val prefs = preferences(applicationContext)
            if (EVERY_12_HOURS in tags && !periodicSyncEnabled(applicationContext)) return@withLock Result.success()
            val device = prefs.getString(DEVICE, null) ?: return@withLock Result.failure()
            val backend = prefs.getString(BACKEND, BACKEND_SYNCYOMI) ?: BACKEND_SYNCYOMI
            if (BackupRestoreJob.isRunning(applicationContext)) {
                prefs.edit().putString(STATUS, "正在恢复备份，完成后可手动同步").apply()
                return@withLock Result.failure()
            }
            progress.value = "正在整理本机书架…"

            try {
                if (backend == BACKEND_GITHUB) runGitHub(prefs, device) else runSyncYomi(prefs, device)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                val status = if (backend == BACKEND_GITHUB) {
                    when {
                        e.message?.endsWith("HTTP 401") == true -> "GitHub 未接受令牌，请更新令牌"
                        e.message?.endsWith("HTTP 403") == true -> "GitHub 拒绝访问，请检查令牌权限"
                        e.message?.endsWith("HTTP 404") == true -> "GitHub 找不到仓库、分支或授权"
                        e is java.net.UnknownHostException -> "无法连接 GitHub，请检查网络"
                        e is java.net.SocketTimeoutException -> "连接 GitHub 超时，可手动重试"
                        e is javax.net.ssl.SSLException -> "与 GitHub 的安全连接失败，可手动重试"
                        e.message?.contains("snapshot", ignoreCase = true) == true ->
                            "GitHub 书架数据读取失败，可手动重试"
                        else -> "同步暂未完成，可手动重试"
                    }
                } else {
                    "同步暂未完成，可手动重试"
                }
                if (prefs.getString(DEVICE, null) == device) {
                    prefs.edit().putString(STATUS, status).apply()
                }
                Result.failure()
            } catch (e: Exception) {
                if (prefs.getString(DEVICE, null) == device) {
                    prefs.edit().putString(STATUS, "同步失败：${sanitize(e.message)}").apply()
                }
                Result.failure()
            } finally {
                progress.value = null
            }
        }
    }

    // ---------- GitHub ----------

    private suspend fun runGitHub(prefs: android.content.SharedPreferences, device: String): Result {
        val owner = prefs.getString(GH_OWNER, null) ?: return Result.success()
        val repo = prefs.getString(GH_REPO, null) ?: return Result.success()
        val branch = prefs.getString(GH_BRANCH, "main") ?: "main"
        val token = prefs.getString(GH_TOKEN, null) ?: return Result.success()

        val library = SyncYomiLibrary()
        val snapshot = library.snapshot(includeRecentReading = true)
        val baseKey = "$BASE_SNAPSHOT:$owner/$repo@$branch"
        val baseBytes = prefs.getString(baseKey, null)?.let {
            android.util.Base64.decode(it, android.util.Base64.NO_WRAP)
        }
        val transport = GitHubSyncTransport(owner, repo, branch, token, device)

        repeat(MAX_ATTEMPTS) { attempt ->
            progress.value = if (attempt == 0) "正在读取 GitHub 书架…" else "检测到并发修改，正在重新读取 GitHub…"
            val remote = transport.readRemote()
            progress.value = "正在合并两端数据…"
            val remoteBackup = if (remote.exists() && remote.backup().isNotEmpty()) {
                library.decode(remote.backup())
            } else {
                SyncYomiBackup()
            }
            val baseState = baseBytes?.let(library::decode) ?: SyncYomiBackup()
            val names = (remoteBackup.categories + snapshot.backup.categories + baseState.categories)
                .map { it.name }.filter { it.isNotBlank() }.distinct().sorted()
            val localWire = library.normalizeGitHubCategories(snapshot.backup, names)
            val remoteWire = library.normalizeGitHubCategories(remoteBackup, names)
            val previous = library.encodeForTransport(remoteWire)
            val baseWire = library.normalizeGitHubCategories(baseState, names)
            val outcome = SyncEngine.mergeManga(
                base = baseWire.manga,
                local = localWire.manga,
                remote = remoteWire.manga,
            )
            val merged = remoteWire.copy(manga = outcome.merged)
            val encoded = library.encodeForTransport(merged)
            val needsUpload = !encoded.contentEquals(previous) || names != remoteBackup.categories.map { it.name }
            try {
                if (needsUpload) {
                    progress.value = "正在将变更上传到 GitHub…"
                    transport.writeState(encoded, remote.cursor() + 1, remote.stateSha())
                }
                progress.value = "正在更新本机书架…"
                val landed = library.applyForTransport(snapshot, merged)
                progress.value = "正在同步插件和仓库清单…"
                val inventory = try {
                    transport.syncExtensions(localExtensionInventory())
                } catch (_: IOException) {
                    null
                }
                val saved = prefs.edit()
                    .putString(baseKey, android.util.Base64.encodeToString(landed, android.util.Base64.NO_WRAP))
                    .putString(
                        STATUS,
                        when {
                            inventory == null -> "书架已同步，插件清单可手动重试"
                            outcome.conflicts.isEmpty() -> "上次同步成功"
                            else -> "已同步（${outcome.conflicts.size} 处并发修改已合并）"
                        },
                    )
                    .apply {
                        if (inventory != null) {
                            putString(
                                "$EXTENSIONS:$owner/$repo@$branch",
                                android.util.Base64.encodeToString(inventory.encode(), android.util.Base64.NO_WRAP),
                            )
                        }
                    }
                    .commit()
                if (!saved) prefs.edit().putString(STATUS, "同步状态保存失败，可手动重试").apply()
                return if (saved && inventory != null) Result.success() else Result.failure()
            } catch (_: GitHubSyncTransport.SyncConflictException) {
                // 冲突：base 不变，重新读取远端再合并
            }
        }

        prefs.edit().putString(STATUS, "并发冲突：连续 $MAX_ATTEMPTS 次被抢先，已停止以避免覆盖").apply()
        return Result.failure()
    }

    // ---------- SyncYomi（保留原路径） ----------

    private suspend fun runSyncYomi(prefs: android.content.SharedPreferences, device: String): Result {
        val host = prefs.getString(HOST, null) ?: return Result.success()
        val token = prefs.getString(TOKEN, null) ?: return Result.success()
        val cursor = prefs.getLong(CURSOR, 0)
        val full = cursor == 0L || prefs.getBoolean(FULL_REQUESTED, false)

        val library = SyncYomiLibrary()
        val snapshot = library.snapshot()
        val hashes = JSONObject(prefs.getString(UPLOADED_HASHES, "{}").orEmpty())

        // 旧入口保持原样：四参调用，合并逻辑仍由 SyncYomi 服务端负责。
        progress.value = "正在与本地服务器同步…"
        val merge = SyncYomiTransport(URI.create(host), token, device)
            .merge(library.payload(snapshot, hashes, full), cursor, full, emptyList())

        if (prefs.getString(DEVICE, null) != device) return Result.success()

        val applied = if (merge.changed()) {
            progress.value = "正在更新本机书架…"
            library.apply(snapshot, library.decode(merge.backup()))
        } else {
            snapshot
        }

        if (prefs.getString(DEVICE, null) == device) {
            val ok = prefs.edit()
                .putLong(CURSOR, merge.cursor())
                .putBoolean(FULL_REQUESTED, merge.fullRequested())
                .putString(UPLOADED_HASHES, applied.hashes.toString())
                .putString(STATUS, "上次同步成功")
                .commit()
            if (!ok) {
                prefs.edit().putString(STATUS, "同步状态保存失败，可手动重试").apply()
                return Result.failure()
            }
        }
        return Result.success()
    }

    private fun sanitize(msg: String?): String =
        (msg ?: "未知错误").replace(Regex("[A-Za-z0-9_]{30,}"), "***")

    internal companion object {
        private val mutex = Mutex()
        private val startupQueued = AtomicBoolean()
        private val progress = MutableStateFlow<String?>(null)
        val syncProgress = progress.asStateFlow()
        private const val MAX_ATTEMPTS = 3

        private const val BACKEND = "backend"
        private const val BACKEND_SYNCYOMI = "syncyomi"
        private const val BACKEND_GITHUB = "github"

        private const val HOST = "host"
        private const val TOKEN = "token"
        private const val DEVICE = "device"
        private const val CURSOR = "cursor"
        private const val FULL_REQUESTED = "full_requested"
        private const val UPLOADED_HASHES = "uploaded_hashes"
        private const val STATUS = "status"
        private const val BASE_SNAPSHOT = "base_snapshot"

        private const val GH_OWNER = "gh_owner"
        private const val GH_REPO = "gh_repo"
        private const val GH_BRANCH = "gh_branch"
        private const val GH_TOKEN = "gh_token"
        private const val EXTENSIONS = "github_extension_inventory"

        private const val LEGACY_PERIODIC = "mihon_syncyomi_periodic"
        private const val LEGACY_MANUAL = "mihon_syncyomi_manual"
        private const val ON_DEMAND = "mihon_syncyomi_on_demand"
        private const val EVERY_12_HOURS = "mihon_github_sync_every_12_hours"
        private const val PERIODIC_ENABLED = "sync_every_12_hours"
        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        private fun preferences(context: Context) =
            context.getSharedPreferences("syncyomi_private", Context.MODE_PRIVATE)

        fun backend(context: Context): String =
            preferences(context).getString(BACKEND, BACKEND_SYNCYOMI) ?: BACKEND_SYNCYOMI

        fun status(context: Context): String =
            preferences(context).getString(STATUS, "尚未配置").orEmpty().let {
                if (it == "同步中…") "等待下一次同步" else it.replace("，将自动重试", "，可手动重试")
            }

        fun observeQueuedSync(context: Context) = context.workManager.getWorkInfosForUniqueWorkFlow(ON_DEMAND)
            .map { work ->
                work.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 0 }
            }
            .distinctUntilChanged()

        fun observeStatus(context: Context) = callbackFlow {
            val prefs = preferences(context)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == STATUS || key == null) trySend(status(context))
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            trySend(status(context))
            awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }

        fun hasGitHubToken(context: Context): Boolean =
            !preferences(context).getString(GH_TOKEN, null).isNullOrBlank()

        fun host(context: Context): String = preferences(context).getString(HOST, "").orEmpty()

        fun isConfigured(context: Context): Boolean =
            if (backend(context) == BACKEND_GITHUB) githubRepo(context).isNotEmpty() else host(context).isNotEmpty()

        fun githubRepo(context: Context): String {
            val p = preferences(context)
            val o = p.getString(GH_OWNER, "").orEmpty()
            val r = p.getString(GH_REPO, "").orEmpty()
            return if (o.isBlank() || r.isBlank()) "" else "$o/$r"
        }

        fun githubBranch(context: Context): String = preferences(context).getString(GH_BRANCH, "main") ?: "main"

        private suspend fun localExtensionInventory() = GitHubExtensionInventory(
            Injekt.get<ExtensionStoreRepository>().getAll().map { it.indexUrl },
            Injekt.get<ExtensionManager>().installedPackageNames().toList(),
        )

        suspend fun pendingGitHubExtensions(context: Context): GitHubExtensionInventory? = withContext(Dispatchers.IO) {
            val key = "$EXTENSIONS:${githubRepo(context)}@${githubBranch(context)}"
            val raw = preferences(context).getString(key, null) ?: return@withContext null
            val remote = GitHubExtensionInventory.decode(android.util.Base64.decode(raw, android.util.Base64.NO_WRAP))
            val local = localExtensionInventory()
            GitHubExtensionInventory(
                remote.repositories() - local.repositories().toSet(),
                remote.packages().filterNot(Injekt.get<ExtensionManager>()::isExtensionInstalled),
                remote.excludedPackages(),
            )
        }

        suspend fun setGitHubExtensionExclusions(context: Context, names: List<String>, excluded: Boolean) =
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    val prefs = preferences(context)
                    require(backend(context) == BACKEND_GITHUB)
                    val owner = requireNotNull(prefs.getString(GH_OWNER, null))
                    val repo = requireNotNull(prefs.getString(GH_REPO, null))
                    val branch = githubBranch(context)
                    val token = requireNotNull(prefs.getString(GH_TOKEN, null))
                    val device = requireNotNull(prefs.getString(DEVICE, null))
                    val inventory = GitHubSyncTransport(owner, repo, branch, token, device)
                        .setExtensionExclusions(names, excluded)
                    check(
                        prefs.edit().putString(
                            "$EXTENSIONS:$owner/$repo@$branch",
                            android.util.Base64.encodeToString(inventory.encode(), android.util.Base64.NO_WRAP),
                        ).commit(),
                    )
                }
            }

        suspend fun importGitHubExtensionStore(context: Context, url: String) = withContext(Dispatchers.IO) {
            val pending = pendingGitHubExtensions(context)
            require(pending?.repositories()?.contains(url) == true) { "该插件仓库已添加或不在同步清单中" }
            Injekt.get<ExtensionStoreRepository>().insert(url).getOrThrow()
        }

        suspend fun configure(context: Context, server: String, token: String) = withContext(Dispatchers.IO) {
            mutex.withLock {
                val prefs = preferences(context)
                val host = server.trim().trimEnd('/')
                val key = token.trim()
                val device = prefs.getString(DEVICE, null) ?: UUID.randomUUID().toString()
                SyncYomiTransport(URI.create(host), key, device)
                prefs.edit().putString(BACKEND, BACKEND_SYNCYOMI).putString(HOST, host)
                    .putString(TOKEN, key).putString(DEVICE, device)
                    .putString(STATUS, "等待首次同步").commit()
                reconcilePeriodicSync(context)
                syncNow(context, replacePending = true)
            }
        }

        suspend fun configureGitHub(
            context: Context,
            owner: String,
            repo: String,
            branch: String,
            token: String,
        ) = withContext(Dispatchers.IO) {
            mutex.withLock {
                val prefs = preferences(context)
                val device = prefs.getString(DEVICE, null) ?: UUID.randomUUID().toString()
                val o = owner.trim(); val r = repo.trim()
                val b = branch.trim().ifBlank { "main" }
                val t = token.trim().ifBlank {
                    if ("$o/$r".equals(githubRepo(context), ignoreCase = true) && b == githubBranch(context)) {
                        prefs.getString(GH_TOKEN, "").orEmpty()
                    } else {
                        ""
                    }
                }
                require(o.isNotBlank() && r.isNotBlank() && t.isNotBlank()) { "owner/repo/token 不能为空" }
                GitHubSyncTransport(o, r, b, t, device)   // 只验证构造，不发网络请求
                check(
                    prefs.edit().putString(BACKEND, BACKEND_GITHUB)
                        .putString(GH_OWNER, o).putString(GH_REPO, r)
                        .putString(GH_BRANCH, b).putString(GH_TOKEN, t)
                        .putString(DEVICE, device)
                        .putString(STATUS, "等待首次同步").commit(),
                )
                reconcilePeriodicSync(context)
                syncNow(context, replacePending = true)
            }
        }

        suspend fun installPendingGitHubExtensions(
            context: Context,
            onProgress: (String) -> Unit,
        ): String {
            val pending = pendingGitHubExtensions(context)?.packages().orEmpty()
            if (pending.isEmpty()) return "没有待安装的同步插件"
            val manager = Injekt.get<ExtensionManager>()
            onProgress("正在读取已添加的插件仓库…")
            val available = manager.refreshAvailableExtensions().associateBy { it.pkgName }
            if (available.isEmpty()) return "未读到任何插件，请确认已添加插件仓库，并检查网络"
            val matched = pending.filter(available::containsKey)
            if (matched.isEmpty()) return "已添加的仓库中找不到这些插件，请检查来源"
            val result = installSyncedExtensionBatch(
                names = matched,
                onProgress = { current, total, name ->
                    onProgress("正在安装 $current/$total · ${available.getValue(name).name}")
                },
                install = { manager.installExtension(available.getValue(it)) },
                isInstalled = { name -> withContext(Dispatchers.IO) { manager.isExtensionInstalled(name) } },
                cancel = { manager.cancelInstallUpdateExtension(available.getValue(it)) },
            )
            return buildList {
                add("已安装 ${result.installed} 个")
                if (result.skipped > 0) add("已跳过 ${result.skipped} 个")
                if (result.failed > 0) add("安装失败 ${result.failed} 个")
                if (pending.size > matched.size) add("仓库中找不到 ${pending.size - matched.size} 个")
                if (result.unfinished > 0) add("${result.unfinished} 个因等待系统确认超时未完成，可再次安装")
            }.joinToString("，")
        }

        fun periodicSyncEnabled(context: Context): Boolean =
            preferences(context).getBoolean(PERIODIC_ENABLED, false)

        fun setPeriodicSync(context: Context, enabled: Boolean) {
            preferences(context).edit().putBoolean(PERIODIC_ENABLED, enabled).apply()
            reconcilePeriodicSync(context)
        }

        private fun reconcilePeriodicSync(context: Context) {
            if (periodicSyncEnabled(context) && isConfigured(context) && backend(context) == BACKEND_GITHUB) {
                context.workManager.enqueueUniquePeriodicWork(
                    EVERY_12_HOURS,
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<SyncYomiWorker>(12, TimeUnit.HOURS)
                        .addTag(EVERY_12_HOURS)
                        .setInitialDelay(12, TimeUnit.HOURS)
                        .setConstraints(network)
                        .build(),
                )
            } else {
                context.workManager.cancelUniqueWork(EVERY_12_HOURS)
            }
        }

        suspend fun clearGitHubSyncCache(context: Context) = withContext(Dispatchers.IO) {
            mutex.withLock {
                require(backend(context) == BACKEND_GITHUB && githubRepo(context).isNotBlank())
                val identity = "${githubRepo(context)}@${githubBranch(context)}"
                check(
                    preferences(context).edit()
                        .remove("$BASE_SNAPSHOT:$identity")
                        .remove("$EXTENSIONS:$identity")
                        .putString(STATUS, "本机同步缓存已清除")
                        .commit(),
                )
            }
        }

        fun syncOnStartup(context: Context) {
            if (!startupQueued.compareAndSet(false, true)) return
            context.workManager.cancelUniqueWork(LEGACY_PERIODIC)
            context.workManager.cancelUniqueWork(LEGACY_MANUAL)
            reconcilePeriodicSync(context)
            if (isConfigured(context)) syncNow(context, startDelayMillis = 1_500)
        }

        suspend fun disable(context: Context) = withContext(Dispatchers.IO) {
            mutex.withLock {
                check(preferences(context).edit().clear().commit())
                context.workManager.cancelUniqueWork(LEGACY_PERIODIC)
                context.workManager.cancelUniqueWork(LEGACY_MANUAL)
                context.workManager.cancelUniqueWork(ON_DEMAND)
                context.workManager.cancelUniqueWork(EVERY_12_HOURS)
            }
        }

        fun syncNow(
            context: Context,
            replacePending: Boolean = false,
            startDelayMillis: Long = 0,
        ) {
            context.workManager.enqueueUniqueWork(
                ON_DEMAND,
                if (replacePending) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncYomiWorker>()
                    .addTag(ON_DEMAND)
                    .setConstraints(network)
                    .setInitialDelay(startDelayMillis, TimeUnit.MILLISECONDS)
                    .build(),
            )
        }
    }
}
