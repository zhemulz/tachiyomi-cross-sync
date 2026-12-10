package eu.kanade.tachiyomi.data.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.create.creators.CategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.core.common.extensions.JsonObjectEmptyBytes
import org.json.JSONObject
import tachiyomi.data.Database
import tachiyomi.data.manga.MangaMapper
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/** A SyncYomi snapshot contains library state only, excluding settings, accounts, and device-local files. */
@OptIn(ExperimentalSerializationApi::class)
internal class SyncYomiLibrary(
    private val database: Database = Injekt.get(),
    private val categoriesBackupCreator: CategoriesBackupCreator = CategoriesBackupCreator(),
    private val mangaBackupCreator: MangaBackupCreator = MangaBackupCreator(),
    private val protoBuf: ProtoBuf = Injekt.get(),
) {
    suspend fun snapshot(includeRecentReading: Boolean = false): Snapshot = database.transactionWithResult {
        val entries = database.mangasQueries.getSyncLibraryMangas(MangaMapper::mapManga)
            .awaitAsList()
        val backup = SyncYomiBackup(
            manga = mangaBackupCreator(entries, OPTIONS.copy(history = includeRecentReading)).onEach { manga ->
                manga.categories = manga.categories.sorted()
                manga.chapters = manga.chapters.sortedBy { it.url }.onEach { it.memo = JsonObjectEmptyBytes }
                manga.excludedScanlators = emptyList()
                manga.notes = ""
                manga.memo = JsonObjectEmptyBytes
                manga.history = listOfNotNull(
                    manga.history.filter { it.lastRead > 0 }
                        .maxWithOrNull(compareBy({ it.lastRead }, { it.url }))
                        ?.copy(readDuration = 0),
                )
            },
            categories = categoriesBackupCreator(),
        )
        val hashes = JSONObject()
        val digest = MessageDigest.getInstance("SHA-256")
        val base64 = Base64.getEncoder()
        backup.manga.forEach {
            val bytes = protoBuf.encodeToByteArray(BackupManga.serializer(), it)
            hashes.put(it.syncKey, base64.encodeToString(digest.digest(bytes)))
        }
        Snapshot(backup, hashes)
    }

    fun payload(snapshot: Snapshot, previous: JSONObject, full: Boolean): ByteArray {
        val backup = if (full) {
            snapshot.backup
        } else {
            snapshot.backup.copy(manga = snapshot.backup.manga.filter {
                snapshot.hashes.getString(it.syncKey) != previous.optString(it.syncKey)
            })
        }
        return encode(backup)
    }

    private fun encode(backup: SyncYomiBackup): ByteArray = protoBuf.encodeToByteArray(SyncYomiBackup.serializer(), backup)

    fun decode(bytes: ByteArray): SyncYomiBackup = protoBuf.decodeFromByteArray(SyncYomiBackup.serializer(), bytes)

    suspend fun apply(sentSnapshot: Snapshot, response: SyncYomiBackup): Snapshot {
        // This preview handles normal favorite removal via favorite=false. Structural tombstones
        // require stable identities on both sides; stop without advancing the cursor until supported.
        require(response.deletions.none { it.kind in LIBRARY_DELETIONS }) { "Unsupported library deletion" }
        return database.transactionWithResult {
            if (!encode(snapshot().backup).contentEquals(encode(sentSnapshot.backup))) {
                throw IOException("Library changed during sync")
            }
            CategoriesRestorer()(
                response.categories.filter { it.name.isNotBlank() },
                updateDisplaySettings = false,
            )
            val restorer = MangaRestorer(applySyncedLibrary = true)
            response.manga.filter { it.source != 0L }.forEach { manga ->
                restorer.restore(manga, response.categories)
            }
            database.mangasQueries.resetIsSyncing()
            database.chaptersQueries.resetIsSyncing()
            snapshot()
        }
    }

    /**
     * GitHub 后端用的编码：把合并后的 backup 重新序列化成 protobuf。
     * 与 SyncYomi 的 payload() 输出格式完全一致，保证两端可互操作。
     */
    fun normalizeGitHubCategories(backup: SyncYomiBackup, names: List<String>): SyncYomiBackup {
        val positions = names.withIndex().associate { (index, name) -> name to index.toLong() }
        val oldNames = backup.categories.associate { it.order to it.name }
        val clone = decode(encode(backup))
        clone.manga.forEach { manga ->
            manga.categories = manga.categories.mapNotNull { oldNames[it]?.let(positions::get) }.distinct().sorted()
            if (manga.favorite && manga.dateAdded <= 0) manga.dateAdded = 1_000L
        }
        return clone.copy(categories = names.mapIndexed { index, name ->
            BackupCategory(name = name, order = index.toLong())
        })
    }
    fun encodeForTransport(backup: SyncYomiBackup): ByteArray = encode(backup)

    /**
     * GitHub 后端用的应用路径：把合并结果写进本地库，返回"已落地"的快照。
     *
     * 与 SyncYomi 的 apply() 语义一致：
     *   - 先确认本地在同步期间没被改动（乐观检查）
     *   - 写入分类与漫画
     *   - 返回新快照，供上层保存为下次的 base
     */
    suspend fun applyForTransport(sentSnapshot: Snapshot, merged: SyncYomiBackup): ByteArray {
        require(merged.deletions.none { it.kind in LIBRARY_DELETIONS }) { "Unsupported library deletion" }
        return database.transactionWithResult {
            if (!encode(snapshot(includeRecentReading = true).backup).contentEquals(encode(sentSnapshot.backup))) {
                throw IOException("Library changed during sync")
            }
            CategoriesRestorer()(
                merged.categories.filter { it.name.isNotBlank() },
                updateDisplaySettings = false,
            )
            val restorer = MangaRestorer(
                applySyncedLibrary = true,
                applySyncedBookmarks = true,
                applySyncedRecentReading = true,
            )
            merged.manga.filter { it.source != 0L }.forEach { manga ->
                restorer.restore(manga, merged.categories)
            }
            database.mangasQueries.resetIsSyncing()
            database.chaptersQueries.resetIsSyncing()
            // 落地快照 = 本次合并结果编码后的字节，作为下次三方合并的 base
            encode(merged)
        }
    }

    internal data class Snapshot(val backup: SyncYomiBackup, val hashes: JSONObject)

    private val BackupManga.syncKey: String get() = "$source|$url"

    private companion object {
        val LIBRARY_DELETIONS = setOf("manga", "chapter", "category")
        val OPTIONS = BackupOptions(
            tracking = false,
            history = false,
            readEntries = false,
            appSettings = false,
            extensionStores = false,
            sourceSettings = false,
        )
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class SyncYomiBackup(
    @ProtoNumber(1) val manga: List<BackupManga> = emptyList(),
    @ProtoNumber(2) val categories: List<BackupCategory> = emptyList(),
    @ProtoNumber(11000) val deletions: List<SyncYomiDeletion> = emptyList(),
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class SyncYomiDeletion(
    @ProtoNumber(1) val kind: String,
    @ProtoNumber(2) val key: String,
    @ProtoNumber(3) val sequence: Long = 0,
    @ProtoNumber(4) val timestamp: Long = 0,
)
