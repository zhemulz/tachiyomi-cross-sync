package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.graphql.types.StartSyncResult
import suwayomi.tachidesk.manga.impl.Category
import suwayomi.tachidesk.manga.impl.Library.handleMangaThumbnail
import suwayomi.tachidesk.manga.impl.backup.BackupFlags
import suwayomi.tachidesk.manga.impl.backup.proto.ProtoBackupImport
import suwayomi.tachidesk.manga.impl.backup.proto.SyncRestoreMode
import suwayomi.tachidesk.manga.impl.backup.proto.handlers.BackupCategoryHandler
import suwayomi.tachidesk.manga.impl.backup.proto.handlers.BackupMangaHandler
import suwayomi.tachidesk.manga.impl.backup.proto.handlers.BackupSourceHandler
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupCategory
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.model.dataclass.ChapterDataClass
import suwayomi.tachidesk.manga.model.dataclass.MangaDataClass
import suwayomi.tachidesk.manga.model.table.CategoryMangaTable
import suwayomi.tachidesk.manga.model.table.CategoryTable
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.toDataClass
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.util.HAScheduler
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.Base64
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.measureTime

@Serializable
data class SyncData(
    val backup: Backup? = null,
)

object SyncManager {
    private const val PREF_LAST_PUSHED_AT = "last_pushed_at"

    // bump to force one full converging sync after a change to how versions are maintained
    private const val PREF_SYNC_SCHEMA = "sync_schema"
    private const val SYNC_SCHEMA = 1

    private val syncPreferences = Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE)
    private val logger = KotlinLogging.logger {}

    private var currentTaskId: String? = null
    private val syncMutex = Mutex()

    private val _lastSyncState: MutableStateFlow<SyncState?> = MutableStateFlow(null)
    val lastSyncState: StateFlow<SyncState?> = _lastSyncState.asStateFlow()

    @OptIn(DelicateCoroutinesApi::class)
    fun scheduleSyncTask() {
        if (java.lang.Boolean.getBoolean("tsumiru.managedSuwayomi")) return
        serverConfig.subscribeTo(
            combine(
                serverConfig.syncYomiEnabled,
                serverConfig.syncInterval,
            ) { enabled, interval -> Pair(enabled, interval) },
            { (enabled, configuredInterval) ->
                val githubEnabled = GitHubSyncService.isConfigured()
                val interval = if (githubEnabled && configuredInterval == 0.seconds) 900.seconds else configuredInterval
                currentTaskId?.let { HAScheduler.deschedule(it) }

                currentTaskId =
                    if ((enabled || githubEnabled) && interval > 0.seconds) {
                        val lastSyncDate =
                            syncPreferences
                                .getLong("last_scheduled_sync", 0L)
                                .takeIf { it != 0L }
                                ?.let { Instant.fromEpochMilliseconds(it) }

                        if (lastSyncDate == null) {
                            syncPreferences
                                .edit()
                                .putLong("last_scheduled_sync", Clock.System.now().toEpochMilliseconds())
                                .apply()
                        }

                        val delay =
                            if (lastSyncDate != null) {
                                ((interval) - (Clock.System.now() - lastSyncDate)).coerceAtLeast(0.seconds)
                            } else {
                                interval
                            }

                        HAScheduler.schedule(
                            {
                                startSync(periodic = true)

                                syncPreferences
                                    .edit()
                                    .putLong("last_scheduled_sync", Clock.System.now().toEpochMilliseconds())
                                    .apply()
                            },
                            interval = interval.inWholeMilliseconds,
                            delay = delay.inWholeMilliseconds,
                            name = "sync",
                        )
                    } else {
                        syncPreferences
                            .edit()
                            .remove("last_scheduled_sync")
                            .apply()
                        null
                    }
            },
            ignoreInitialValue = false,
        )
    }

    fun clearGitHubSyncCache(): Boolean {
        val config = GitHubSyncService.config() ?: return false
        if (!syncMutex.tryLock()) return false
        try {
            if (!syncPreferences.edit().remove("github_base:${config.identity}").commit()) return false
            GitHubSyncService.clearExtensionInventory()
            return true
        } finally {
            syncMutex.unlock()
        }
    }

    suspend fun setGitHubExtensionExclusions(names: List<String>, excluded: Boolean): Boolean {
        if (!syncMutex.tryLock()) return false
        try {
            return GitHubSyncService.setExtensionExclusions(names, excluded)
        } finally {
            syncMutex.unlock()
        }
    }

    suspend fun installPendingGitHubExtensions(): Boolean {
        if (!syncMutex.tryLock()) return false
        try {
            return GitHubSyncService.installPendingExtensions()
        } finally {
            syncMutex.unlock()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun startSync(periodic: Boolean = false): StartSyncResult {
        if (!serverConfig.syncYomiEnabled.value && !GitHubSyncService.isConfigured()) {
            return StartSyncResult.SYNC_DISABLED
        }

        if (!syncMutex.tryLock()) {
            return StartSyncResult.SYNC_IN_PROGRESS
        }

        val startInstant = Clock.System.now()
        _lastSyncState.value = SyncState.Started(startInstant)
        GlobalScope.launch {
            try {
                syncData(periodic, startInstant)
            } finally {
                syncMutex.unlock()
            }
        }

        return StartSyncResult.SUCCESS
    }

    suspend fun ensureSync() {
        if (!serverConfig.syncYomiEnabled.value && !GitHubSyncService.isConfigured()) {
            return
        }

        if (syncMutex.tryLock()) {
            // there is no ongoing sync, so start one
            try {
                syncData()
            } finally {
                syncMutex.unlock()
            }
        } else {
            // wait for the ongoing sync to finish
            syncMutex.withLock {}
        }
    }

    private suspend fun syncData(periodic: Boolean = false, startInstant: Instant = Clock.System.now()) {
        _lastSyncState.value = SyncState.Started(startInstant)

        try {
            logger.info {
                if (periodic) {
                    "Starting periodic sync"
                } else {
                    "Starting manual sync"
                }
            }

            transaction {
                MangaTable.update({ MangaTable.isSyncing eq true }) {
                    it[isSyncing] = false
                }
                ChapterTable.update({ ChapterTable.isSyncing eq true }) {
                    it[isSyncing] = false
                }
                CategoryTable.update({ CategoryTable.isSyncing eq true }) {
                    it[isSyncing] = false
                }
            }

            val github = GitHubSyncService.config()
            val backupFlags =
                BackupFlags(
                    includeManga = github != null || serverConfig.syncDataManga.value,
                    includeCategories = github != null || serverConfig.syncDataCategories.value,
                    includeChapters = github != null || serverConfig.syncDataChapters.value,
                    includeTracking = github == null && serverConfig.syncDataTracking.value,
                    includeHistory = github != null || serverConfig.syncDataHistory.value,
                    includeClientData = false,
                    includeServerSettings = false,
                )

            _lastSyncState.value = SyncState.CreatingBackup(startInstant)
            val converge = syncPreferences.getInt(PREF_SYNC_SCHEMA, 0) < SYNC_SCHEMA
            val syncMode = if (converge) SyncRestoreMode.CONVERGE else SyncRestoreMode.ADOPT
            val full = github != null || converge || SyncYomiSyncService.needsFullSync()
            if (github == null && converge) {
                logger.info { "Full converging sync: adopting server versions" }
            }
            val since = if (full) null else lastPushedAt()
            val backupMangas =
                BackupMangaHandler
                    .backup(backupFlags, since, includeRemovedFavorites = github != null || SyncYomiSyncService.supportsV2())
                    .let { if (since == null) it else changedSince(it, since) }
            val backupCategories =
                BackupCategoryHandler.backup(backupFlags).filter { it.name != Category.DEFAULT_CATEGORY_NAME }
            toWireCategoryOrders(backupCategories, backupMangas)
            val backup =
                Backup(
                    backupMangas,
                    backupCategories,
                    BackupSourceHandler.backup(backupMangas, backupFlags),
                    emptyMap(),
                    null,
                )

            if (github != null) {
                val baseKey = "github_base:${github.identity}"
                val base = syncPreferences.getString(baseKey, null)?.let { Base64.getDecoder().decode(it) }
                val deviceId = syncPreferences.getString("github_device", null) ?: UUID.randomUUID().toString().also {
                    syncPreferences.edit().putString("github_device", it).apply()
                }
                val result = GitHubSyncService.sync(github, deviceId, backup, base, startInstant) {
                    _lastSyncState.value = it
                }
                val restoreId = ProtoBackupImport.restore(result.backup, backupFlags, SyncRestoreMode.GITHUB)
                _lastSyncState.value = SyncState.Restoring(startInstant, restoreId)
                ProtoBackupImport.notifyFlow.onSubscription { emit(Unit) }.first {
                    when (ProtoBackupImport.getRestoreState(restoreId)) {
                        ProtoBackupImport.BackupRestoreState.Success, ProtoBackupImport.BackupRestoreState.Failure -> true
                        else -> false
                    }
                }
                if (ProtoBackupImport.getRestoreState(restoreId) != ProtoBackupImport.BackupRestoreState.Success) {
                    throw IOException("Cannot apply GitHub sync snapshot")
                }
                syncPreferences.edit().putString(baseKey, Base64.getEncoder().encodeToString(result.bytes)).apply()
                _lastSyncState.value = SyncState.SyncingExtensions(startInstant)
                val extensionRetry = try {
                    !GitHubSyncService.syncExtensions(github, deviceId)
                } catch (_: IOException) {
                    logger.warn { "GitHub extension inventory will retry on the next sync" }
                    true
                }
                finishWithSuccess(
                    startInstant,
                    periodic,
                    warning = if (extensionRetry) "GitHub extension inventory will retry" else null,
                )
                return
            }

            val syncData =
                SyncData(
                    backup = backup,
                )

            val result =
                SyncYomiSyncService.doSync(syncData, full, startInstant) {
                    _lastSyncState.value = it
                }
            val remoteBackup = result.backup

            if (remoteBackup == null) {
                logger.debug { "Skip restore due to network issues" }
                finishWithError(startInstant, "Network error", periodic)
                return
            }

            if (!result.changed) {
                logger.debug { "Skip restore, nothing new on the server" }
                markSyncSchema(converge)
                finishWithSuccess(startInstant, periodic, pushedAt = startInstant)
                return
            }

            if (!result.protocolV2) {
                // Stop the sync early if the remote backup is null or empty
                if (remoteBackup.backupManga.isEmpty() && remoteBackup.backupCategories.isEmpty() && remoteBackup.backupSources.isEmpty()) {
                    logger.error { "No data found on remote server." }
                    finishWithError(startInstant, "No data found on remote server.", periodic)
                    return
                }

                val isLibraryEmpty =
                    transaction {
                        MangaTable
                            .selectAll()
                            .where { MangaTable.inLibrary eq true }
                            .empty()
                    }

                // Check if it's first sync based on lastSyncTimestamp
                if (syncPreferences.getLong("last_sync_timestamp", 0) == 0L && !isLibraryEmpty) {
                    // It's first sync no need to restore data. (just update remote data)
                    finishWithSuccess(startInstant, periodic, pushedAt = startInstant)
                    return
                }
            }

            val (filteredFavorites, nonFavorites) = filterFavoritesAndNonFavorites(remoteBackup, restoreAll = converge)
            updateNonFavorites(nonFavorites)

            val newSyncData =
                backup.copy(
                    backupManga = filteredFavorites,
                    backupCategories = remoteBackup.backupCategories,
                    // a v2 delta only carries changed sources
                    backupSources = remoteBackup.backupSources.ifEmpty { backup.backupSources },
                )

            val hasMangaChanges = filteredFavorites.isNotEmpty()
            val hasCategoryChanges = remoteBackup.backupCategories != backup.backupCategories
            val hasSourceChanges = remoteBackup.backupSources != backup.backupSources

            if (!hasMangaChanges && !hasCategoryChanges && !hasSourceChanges) {
                // update the sync timestamp
                markSyncSchema(converge)
                finishWithSuccess(startInstant, periodic, pushedAt = startInstant)
                return
            }

            if (serverConfig.syncDataCategories.value) {
                val mergedUids = newSyncData.backupCategories.map { it.uid }.toSet()
                val mergedNames = newSyncData.backupCategories.map { it.name }.toSet()
                val localCategories = Category.getCategoryList().filterNot { it.default } // Exclude system category
                val categoriesToDelete =
                    localCategories.filter {
                        it.uid !in mergedUids && it.name !in mergedNames
                    }
                if (categoriesToDelete.isNotEmpty()) {
                    transaction {
                        // the cascade delete of the category links must not bump the manga versions
                        val categoryIds = categoriesToDelete.map { it.id }
                        val mangaIds =
                            CategoryMangaTable
                                .select(CategoryMangaTable.manga)
                                .where { CategoryMangaTable.category inList categoryIds }
                                .map { it[CategoryMangaTable.manga].value }
                        MangaTable.update({ MangaTable.id inList mangaIds }) {
                            it[isSyncing] = true
                        }
                        // normalizeCategories rewrites sort_order; the survivors must not out-version the server
                        CategoryTable.update {
                            it[isSyncing] = true
                        }
                        categoriesToDelete.forEach {
                            Category.removeCategory(it.id)
                        }
                    }
                }
            }

            val restoreId =
                ProtoBackupImport.restore(
                    backup = newSyncData,
                    flags = backupFlags,
                    syncMode = syncMode,
                )
            _lastSyncState.value = SyncState.Restoring(startInstant, restoreId)

            ProtoBackupImport.notifyFlow.first {
                val restoreState = ProtoBackupImport.getRestoreState(restoreId)

                restoreState == ProtoBackupImport.BackupRestoreState.Success ||
                    restoreState == ProtoBackupImport.BackupRestoreState.Failure
            }

            if (ProtoBackupImport.getRestoreState(restoreId) == ProtoBackupImport.BackupRestoreState.Success) {
                markSyncSchema(converge)
            }

            // update the sync timestamp
            finishWithSuccess(startInstant, periodic, pushedAt = startInstant)
        } catch (e: Throwable) {
            logger.error { "Error syncing: ${e.message}" }
            finishWithError(startInstant, "${e::class.qualifiedName}: ${e.message}", periodic)
        }
    }

    /**
     * Rebase the payload to the 0-based wire convention (Mihon/SY): categories get their
     * 0-based rank and manga category refs (order values) are remapped to match. Refs to
     * unknown orders are dropped so they can't alias whichever category now sits at 0.
     */
    internal fun toWireCategoryOrders(
        categories: List<BackupCategory>,
        mangas: List<BackupManga>,
    ) {
        val sorted = categories.sortedBy { it.order }
        val rankByOrder = sorted.withIndex().associate { (index, category) -> category.order to index }
        sorted.forEachIndexed { index, category -> category.order = index }
        mangas.forEach { manga ->
            manga.categories = manga.categories.mapNotNull { rankByOrder[it] }
        }
    }

    private fun finishWithSuccess(
        startInstant: Instant,
        periodic: Boolean,
        pushedAt: Instant? = null,
        warning: String? = null,
    ) {
        syncPreferences
            .edit()
            .putLong("last_sync_timestamp", Clock.System.now().toEpochMilliseconds())
            .apply {
                // everything modified before this instant reached the server; the next delta starts here
                if (pushedAt != null) putLong(PREF_LAST_PUSHED_AT, pushedAt.epochSeconds)
            }.apply()
        _lastSyncState.value = SyncState.Success(startInstant, warning = warning)

        logger.info {
            if (periodic) {
                "Periodic sync completed successfully"
            } else {
                "Manual sync completed successfully"
            }
        }
    }

    private fun finishWithError(
        startInstant: Instant,
        message: String,
        periodic: Boolean,
    ) {
        _lastSyncState.value = SyncState.Error(startInstant, message)

        logger.info {
            if (periodic) {
                "Periodic sync failed: $message"
            } else {
                "Manual sync failed: $message"
            }
        }
    }

    private fun lastPushedAt(): Long = syncPreferences.getLong(PREF_LAST_PUSHED_AT, 0L)

    private fun markSyncSchema(converge: Boolean) {
        if (converge) {
            syncPreferences.edit().putInt(PREF_SYNC_SCHEMA, SYNC_SCHEMA).apply()
        }
    }

    private fun isMangaDifferent(
        localManga: MangaDataClass,
        remoteManga: BackupManga,
    ): Boolean {
        if (localManga.version != remoteManga.version) {
            return true
        }

        val localChapters =
            transaction {
                ChapterTable
                    .selectAll()
                    .where { ChapterTable.manga eq localManga.id }
                    .map { ChapterTable.toDataClass(it) }
            }

        if (areChaptersDifferent(localChapters, remoteManga.chapters)) {
            return true
        }

        val localCategories =
            transaction {
                CategoryMangaTable
                    .innerJoin(CategoryTable)
                    .selectAll()
                    .where { CategoryMangaTable.manga eq localManga.id }
                    .map { it[CategoryTable.order] }
            }

        return localCategories.toSet() != remoteManga.categories.toSet()
    }

    private fun areChaptersDifferent(
        localChapters: List<ChapterDataClass>,
        remoteChapters: List<BackupChapter>,
    ): Boolean {
        val localChapterMap = localChapters.associateBy { it.url }
        val remoteChapterMap = remoteChapters.associateBy { it.url }

        if (localChapterMap.size != remoteChapterMap.size) {
            return true
        }

        for ((url, localChapter) in localChapterMap) {
            val remoteChapter = remoteChapterMap[url]

            // If a matching remote chapter doesn't exist, or the version numbers are different, consider them different
            if (remoteChapter == null || localChapter.version != remoteChapter.version) {
                return true
            }
        }

        return false
    }

    private fun filterFavoritesAndNonFavorites(
        backup: Backup,
        restoreAll: Boolean = false,
    ): Pair<List<BackupManga>, List<BackupManga>> {
        val favorites = mutableListOf<BackupManga>()
        val nonFavorites = mutableListOf<BackupManga>()

        val elapsedTime =
            measureTime {
                logger.debug { "Starting to filter favorites and non-favorites from backup data." }

                backup.backupManga.forEach { remoteManga ->
                    val localManga =
                        transaction {
                            MangaTable
                                .selectAll()
                                .where {
                                    (MangaTable.sourceReference eq remoteManga.source) and
                                        (MangaTable.url eq remoteManga.url)
                                }.limit(1)
                                .map { MangaTable.toDataClass(it) }
                                .firstOrNull()
                        }

                    when {
                        // Checks if the manga is in favorites and needs updating or adding
                        remoteManga.favorite -> {
                            if (restoreAll || localManga == null || isMangaDifferent(localManga, remoteManga)) {
                                logger.debug { "Adding to favorites: ${remoteManga.title}" }
                                favorites.add(remoteManga)
                            } else {
                                logger.debug { "Already up-to-date favorite: ${remoteManga.title}" }
                            }
                        }

                        // Handle non-favorites
                        !remoteManga.favorite -> {
                            logger.debug { "Adding to non-favorites: ${remoteManga.title}" }
                            nonFavorites.add(remoteManga)
                        }
                    }
                }
            }

        logger.debug {
            "Filtering completed in $elapsedTime. Favorites found: ${favorites.size}, Non-favorites found: ${nonFavorites.size}"
        }

        return Pair(favorites, nonFavorites)
    }

    private fun updateNonFavorites(nonFavorites: List<BackupManga>) {
        nonFavorites.forEach { nonFavorite ->
            val localManga =
                transaction {
                    MangaTable
                        .selectAll()
                        .where {
                            (MangaTable.sourceReference eq nonFavorite.source) and
                                (MangaTable.url eq nonFavorite.url)
                        }.limit(1)
                        .map { MangaTable.toDataClass(it) }
                        .firstOrNull()
                }

            if (localManga != null) {
                if (localManga.inLibrary != nonFavorite.favorite && nonFavorite.version >= localManga.version) {
                    transaction {
                        MangaTable.update({ MangaTable.id eq localManga.id }) {
                            it[inLibrary] = nonFavorite.favorite
                            it[version] = nonFavorite.version
                            it[lastModifiedAt] = nonFavorite.lastModifiedAt
                            it[isSyncing] = true
                        }
                    }.apply {
                        handleMangaThumbnail(localManga.id, nonFavorite.favorite)
                    }
                }
            }
        }
    }

    sealed class SyncState(
        open val startDate: Instant,
    ) {
        data class Started(
            override val startDate: Instant,
        ) : SyncState(startDate)

        data class CreatingBackup(
            override val startDate: Instant,
        ) : SyncState(startDate)

        data class Downloading(
            override val startDate: Instant,
        ) : SyncState(startDate)

        data class Merging(
            override val startDate: Instant,
        ) : SyncState(startDate)

        data class Uploading(
            override val startDate: Instant,
        ) : SyncState(startDate)

        data class Restoring(
            override val startDate: Instant,
            val restoreId: String,
        ) : SyncState(startDate)

        data class SyncingExtensions(
            override val startDate: Instant,
        ) : SyncState(startDate)

        data class Success(
            override val startDate: Instant,
            val endDate: Instant = Clock.System.now(),
            val warning: String? = null,
        ) : SyncState(startDate)

        data class Error(
            override val startDate: Instant,
            val message: String,
            val endDate: Instant = Clock.System.now(),
        ) : SyncState(startDate)
    }
}
