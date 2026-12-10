package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import eu.kanade.tachiyomi.data.sync.github.GitHubSyncTransport
import eu.kanade.tachiyomi.data.sync.github.GitHubExtensionInventory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupCategory
import suwayomi.tachidesk.manga.impl.extension.Extension
import suwayomi.tachidesk.manga.impl.extension.ExtensionStoreService
import suwayomi.tachidesk.manga.impl.extension.ExtensionsList
import suwayomi.tachidesk.manga.model.table.ExtensionStoreTable
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URI
import kotlin.time.Instant

@OptIn(ExperimentalSerializationApi::class)
internal object GitHubSyncService {
    internal class Config(val owner: String, val repo: String, val branch: String, val token: String) {
        val identity: String get() = "$owner/$repo@$branch"
    }

    fun isConfigured(): Boolean =
        !System.getenv("MIHON_GITHUB_REPOSITORY").isNullOrBlank() ||
            !System.getenv("MIHON_GITHUB_TOKEN").isNullOrBlank()

    fun config(): Config? {
        val repository = System.getenv("MIHON_GITHUB_REPOSITORY")?.trim().orEmpty()
        val token = System.getenv("MIHON_GITHUB_TOKEN").orEmpty()
        if (repository.isEmpty() && token.isEmpty()) return null
        val parts = repository.split('/')
        require(parts.size == 2 && parts.none(String::isBlank) && token.isNotBlank()) {
            "GitHub sync requires MIHON_GITHUB_REPOSITORY (owner/repo) and MIHON_GITHUB_TOKEN"
        }
        return Config(parts[0], parts[1], System.getenv("MIHON_GITHUB_BRANCH").orEmpty().ifBlank { "main" }, token)
    }

    internal data class Result(val backup: Backup, val bytes: ByteArray)

    @Volatile
    private var extensionInventory: GitHubExtensionInventory? = null
    private val extensionPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("github_synced_extensions", Context.MODE_PRIVATE)
    }

    fun pendingExtensions(): GitHubExtensionInventory? {
        val inventory = extensionInventory ?: return null
        val local = localExtensions()
        val installedStores = local.repositories().mapTo(hashSetOf(), ::storeIdentity)
        return GitHubExtensionInventory(
            inventory.repositories().filter { storeIdentity(it) !in installedStores },
            inventory.packages() - local.packages().toSet(),
            inventory.excludedPackages(),
        )
    }

    private fun localExtensions() = transaction {
        GitHubExtensionInventory(
            ExtensionStoreTable.select(ExtensionStoreTable.indexUrl).map { it[ExtensionStoreTable.indexUrl] },
            ExtensionTable.select(ExtensionTable.pkgName).where { ExtensionTable.isInstalled eq true }.map { it[ExtensionTable.pkgName] },
        )
    }

    suspend fun syncExtensions(config: Config, deviceId: String): Boolean = withContext(Dispatchers.IO) {
        val transport = GitHubSyncTransport(config.owner, config.repo, config.branch, config.token, deviceId)
        val local = localExtensions()
        val inventory = transport.syncExtensions(local)
        extensionInventory = inventory
        true
    }

    suspend fun setExtensionExclusions(names: List<String>, excluded: Boolean): Boolean = withContext(Dispatchers.IO) {
        val config = config() ?: return@withContext false
        val transport = GitHubSyncTransport(config.owner, config.repo, config.branch, config.token, "desktop-extension-list")
        extensionInventory = transport.setExtensionExclusions(names, excluded)
        true
    }

    fun clearExtensionInventory() {
        extensionInventory = null
    }

    suspend fun installPendingExtensions(): Boolean = withContext(Dispatchers.IO) {
        val config = config() ?: return@withContext false
        val inventory = extensionInventory ?: return@withContext false
        applyExtensions(config.identity, localExtensions(), inventory)
    }

    private fun storeIdentity(url: String): String {
        return rawGitHubUrl(url).trimEnd('/')
            .removeSuffix("/repo.json")
            .removeSuffix("/index.pb")
            .removeSuffix("/index.min.json")
    }

    private fun rawGitHubUrl(url: String): String {
        val uri = URI.create(url)
        val parts = uri.rawPath.split('/').filter(String::isNotEmpty)
        return if (uri.host.equals("github.com", ignoreCase = true) && parts.size >= 5 && parts[2] == "raw") {
            "https://raw.githubusercontent.com/${parts[0]}/${parts[1]}/${parts.drop(3).joinToString("/")}"
        } else {
            url
        }
    }

    private suspend fun applyExtensions(
        identity: String,
        local: GitHubExtensionInventory,
        inventory: GitHubExtensionInventory,
    ): Boolean {
        val storesKey = "$identity:stores"
        val packagesKey = "$identity:packages"
        val knownStores = local.repositories().map(::storeIdentity).toMutableSet()
        val knownPackages = local.packages().toMutableSet()

        var complete = true
        val addedStores = inventory.repositories().distinctBy(::storeIdentity).filter { storeIdentity(it) !in knownStores }
        for (url in addedStores) {
            val resolved = rawGitHubUrl(url)
            if (tryExtensionStep {
                    val store = try {
                        ExtensionStoreService.fetch(resolved)
                    } catch (e: Exception) {
                        if (e is CancellationException || !resolved.endsWith("/index.pb")) throw e
                        ExtensionStoreService.fetch(resolved.removeSuffix("/index.pb") + "/repo.json")
                    }
                    ExtensionStoreService.upsert(store)
                    ExtensionStoreService.syncDbToPrefs()
                }
            ) {
                knownStores += storeIdentity(url)
            } else {
                complete = false
            }
        }

        val missingPackages = inventory.packages().filterNot(knownPackages::contains)
        if (missingPackages.isNotEmpty() && tryExtensionStep { ExtensionsList.fetchExtensions() }) {
            val available = ExtensionsList.extensionTableAsDataClass()
                .filter { !it.installed && !it.obsolete && it.repo != null }
                .mapTo(hashSetOf()) { it.pkgName }
            for (name in missingPackages) {
                if (name in available && tryExtensionStep { Extension.installExtension(name) }) {
                    knownPackages += name
                } else {
                    complete = false
                }
            }
        } else if (missingPackages.isNotEmpty()) {
            complete = false
        }
        extensionPreferences.edit()
            .putString(storesKey, knownStores.sorted().joinToString("\n"))
            .putString(packagesKey, knownPackages.sorted().joinToString("\n"))
            .apply()
        return complete
    }

    private suspend fun tryExtensionStep(action: suspend () -> Unit): Boolean =
        try {
            action()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    suspend fun sync(
        config: Config,
        deviceId: String,
        local: Backup,
        baseBytes: ByteArray?,
        startInstant: Instant,
        onProgress: (SyncManager.SyncState) -> Unit,
    ): Result =
        withContext(Dispatchers.IO) {
            val transport = GitHubSyncTransport(config.owner, config.repo, config.branch, config.token, deviceId)
            val base = baseBytes?.let(::decode) ?: Backup()
            repeat(3) {
                onProgress(SyncManager.SyncState.Downloading(startInstant))
                val remote = transport.readRemote()
                onProgress(SyncManager.SyncState.Merging(startInstant))
                val previous = if (remote.exists()) decode(remote.backup()) else Backup()
                val names = (local.backupCategories + previous.backupCategories + base.backupCategories)
                    .map { it.name }.filter { it.isNotBlank() }.distinct().sorted()
                val localWire = normalize(local, names)
                val remoteWire = normalize(previous, names)
                val baseWire = normalize(base, names)
                val outcome = SyncMergeSupport.merge(baseWire.backupManga, remoteWire.backupManga, localWire.backupManga)
                val merged = remoteWire.copy(backupManga = outcome.manga)
                val bytes = encode(merged)
                try {
                    if (!bytes.contentEquals(encode(remoteWire)) || names != previous.backupCategories.map { it.name }) {
                        onProgress(SyncManager.SyncState.Uploading(startInstant))
                        transport.writeState(bytes, remote.cursor() + 1, remote.stateSha())
                    }
                    return@withContext Result(merged, bytes)
                } catch (_: GitHubSyncTransport.SyncConflictException) {
                    // Re-read the remote snapshot before retrying against the same acknowledged base.
                }
            }
            throw IOException("GitHub sync conflicted on three writes; retry later")
        }

    private fun normalize(backup: Backup, names: List<String>): Backup {
        val positions = names.withIndex().associate { (index, name) -> name to index }
        val oldNames = backup.backupCategories.associate { it.order to it.name }
        return Backup(
            backupManga = backup.backupManga.filter { it.source != 0L }.map { manga ->
                manga.copy(
                    categories = manga.categories.mapNotNull { oldNames[it]?.let(positions::get) }.distinct().sorted(),
                    dateAdded = if (manga.favorite && manga.dateAdded <= 0) 1_000L else manga.dateAdded,
                    tracking = emptyList(),
                    history = listOfNotNull(
                        manga.history.filter { it.lastRead > 0 }
                            .maxWithOrNull(compareBy({ it.lastRead }, { it.url })),
                    ),
                    meta = emptyMap(),
                )
            },
            backupCategories = names.mapIndexed { index, name -> BackupCategory(name = name, order = index) },
        )
    }

    private fun decode(bytes: ByteArray): Backup = ProtoBuf.decodeFromByteArray(Backup.serializer(), bytes)

    private fun encode(backup: Backup): ByteArray = ProtoBuf.encodeToByteArray(Backup.serializer(), backup)
}
