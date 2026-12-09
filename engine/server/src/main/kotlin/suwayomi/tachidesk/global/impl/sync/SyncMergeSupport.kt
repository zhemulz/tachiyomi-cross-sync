package suwayomi.tachidesk.global.impl.sync

/**
 * Suwayomi 侧的三方合并支持 —— 与 Android 端 `eu.kanade.tachiyomi.data.sync.ThreeWayMerger` 同构。
 *
 * 为什么两端各有一份实现而不是共享库：
 *   - Android 是 Gradle app 模块，Suwayomi 是独立 Gradle 工程，无法直接跨工程引用
 *   - 但两端的**协议契约**（SyncContract 的字段、身份、tie-break）必须逐字一致
 *   - 一致性由共享测试向量保证：两端都跑 `shared-vectors.json` 对应的用例
 *
 * 本实现直接操作 Suwayomi 现有的 BackupManga / BackupChapter 模型，
 * 复用 backup 数据层，不引入新的序列化格式。
 */

import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga

object SyncMergeSupport {

    /** 协议版本 —— 必须与 Android 端 SyncContract.PROTOCOL_VERSION 相同。 */
    const val PROTOCOL_VERSION: Int = 2

    /** 漫画记录身份：source|url。两端必须完全一致。 */
    fun mangaKey(source: Long, url: String): String = "$source|$url"

    /** 章节记录身份。 */
    fun chapterKey(source: Long, mangaUrl: String, chapterUrl: String): String =
        "$source|$mangaUrl|$chapterUrl"

    /** 平局规则 —— 与 Android 端 SyncContract.tieBreakFor 一致。 */
    enum class TieBreak { FAVORITE_REMOVAL_WINS, READ_UNREAD_WINS, PAGE_LOWER_WINS, CATEGORY_JOIN_WINS }

    fun tieBreakFor(field: String): TieBreak = when (field) {
        "favorite" -> TieBreak.FAVORITE_REMOVAL_WINS
        "chapter.read" -> TieBreak.READ_UNREAD_WINS
        "chapter.lastPageRead" -> TieBreak.PAGE_LOWER_WINS
        "categories" -> TieBreak.CATEGORY_JOIN_WINS
        else -> TieBreak.READ_UNREAD_WINS
    }

    /**
     * 三方合并一整批漫画。
     *
     * @param base   上次"确认落地"的仓库快照（null = 首次同步，退化为两方）
     * @param remote 仓库当前状态
     * @param local  服务端本地当前状态
     */
    fun merge(
        base: List<BackupManga>?,
        remote: List<BackupManga>,
        local: List<BackupManga>,
    ): MergeOutput {
        val conflicts = mutableListOf<String>()

        val baseMap = base?.associateBy { mangaKey(it.source, it.url) } ?: emptyMap()
        val remoteMap = remote.associateBy { mangaKey(it.source, it.url) }
        val localMap = local.associateBy { mangaKey(it.source, it.url) }
        val allKeys = LinkedHashSet<String>().apply {
            addAll(baseMap.keys); addAll(remoteMap.keys); addAll(localMap.keys)
        }

        val out = mutableListOf<BackupManga>()
        for (key in allKeys) {
            val b = baseMap[key]
            val r = remoteMap[key]
            val l = localMap[key]
            when {
                l == null && r == null -> Unit
                l == null -> out += r!!
                r == null -> out += l
                else -> out += mergeManga(b, l, r, conflicts)
            }
        }
        return MergeOutput(out, conflicts)
    }

    data class MergeOutput(val manga: List<BackupManga>, val conflicts: List<String>)

    private fun mergeManga(
        b: BackupManga?,
        l: BackupManga,
        r: BackupManga,
        conflicts: MutableList<String>,
    ): BackupManga {
        val key = mangaKey(l.source, l.url)

        // ---- favorite：三方 + lastModifiedAt----
        val fav = decideBoolean(
            field = "favorite",
            base = b?.favorite,
            local = l.favorite,
            remote = r.favorite,
            baseTime = 0,
            localTime = l.lastModifiedAt,
            remoteTime = r.lastModifiedAt,
            key = key,
            conflicts = conflicts,
        )

        // ---- categories：逐个分类三方判定（不是永久并集）----
        val cats = mergeCategorySet(b?.categories, l.categories, r.categories, key, conflicts)

        // ---- chapters：按 url 合并 ----
        val baseCh = b?.chapters?.associateBy { it.url } ?: emptyMap()
        val remoteCh = r.chapters.associateBy { it.url }
        val localCh = l.chapters.associateBy { it.url }
        val urls = LinkedHashSet<String>().apply {
            addAll(baseCh.keys); addAll(remoteCh.keys); addAll(localCh.keys)
        }
        val chapters = urls.mapNotNull { url ->
            val bc = baseCh[url]; val rc = remoteCh[url]; val lc = localCh[url]
            when {
                lc == null && rc == null -> null
                lc == null -> rc
                rc == null -> lc
                else -> mergeChapter(bc, lc, rc, l, conflicts)
            }
        }

        // 复用远端对象做模板，逐字段覆盖，保留其余未同步字段
        val merged = r.copy(
            favorite = fav,
            categories = cats,
            chapters = chapters,
            history = listOfNotNull(
                (l.history + r.history).filter { it.lastRead > 0 }
                    .maxWithOrNull(compareBy({ it.lastRead }, { it.url })),
            ),
            lastModifiedAt = maxOf(l.lastModifiedAt, r.lastModifiedAt),
            version = maxOf(l.version, r.version),
        )
        return merged
    }

    private fun mergeChapter(
        b: BackupChapter?,
        l: BackupChapter,
        r: BackupChapter,
        manga: BackupManga,
        conflicts: MutableList<String>,
    ): BackupChapter {
        val key = chapterKey(manga.source, manga.url, l.url)

        val read = decideBoolean(
            field = "chapter.read",
            base = b?.read,
            local = l.read,
            remote = r.read,
            baseTime = 0,
            localTime = l.lastModifiedAt,
            remoteTime = r.lastModifiedAt,
            key = key,
            conflicts = conflicts,
        )

        val page = decideLong(
            field = "chapter.lastPageRead",
            base = b?.lastPageRead?.toLong(),
            local = l.lastPageRead.toLong(),
            remote = r.lastPageRead.toLong(),
            baseTime = 0,
            localTime = l.lastModifiedAt,
            remoteTime = r.lastModifiedAt,
            key = key,
            conflicts = conflicts,
        )

        return r.copy(
            read = read,
            bookmark = when (b?.bookmark) {
                null -> l.bookmark || r.bookmark
                l.bookmark -> r.bookmark
                else -> l.bookmark
            },
            lastPageRead = page.toInt(),
            lastModifiedAt = maxOf(l.lastModifiedAt, r.lastModifiedAt),
            version = maxOf(l.version, r.version),
        )
    }

    /** 分类集合三方合并：移出能生效，平局加入优先。 */
    private fun mergeCategorySet(
        baseCats: List<Int>?,
        localCats: List<Int>,
        remoteCats: List<Int>,
        key: String,
        conflicts: MutableList<String>,
    ): List<Int> {
        val b = baseCats?.toSet() ?: emptySet()
        val l = localCats.toSet()
        val r = remoteCats.toSet()
        val all = LinkedHashSet<Int>().apply { addAll(b); addAll(l); addAll(r) }
        val out = mutableListOf<Int>()

        for (id in all) {
            val wasIn = id in b
            val inL = id in l
            val inR = id in r
            val lChanged = inL != wasIn
            val rChanged = inR != wasIn
            val keep = when {
                !lChanged && rChanged -> inR
                lChanged && !rChanged -> inL        // 移出最后一个分类能生效
                !lChanged && !rChanged -> inL
                else -> inL || inR                  // 真并发：加入优先
            }
            if (keep) out += id
            if (lChanged && rChanged && inL != inR) {
                conflicts += "$key cat $id: local=$inL remote=$inR"
            }
        }
        return out.sorted()
    }

    private fun decideBoolean(
        field: String,
        base: Boolean?,
        local: Boolean,
        remote: Boolean,
        baseTime: Long,
        localTime: Long,
        remoteTime: Long,
        key: String,
        conflicts: MutableList<String>,
    ): Boolean {
        val localChanged = local != base
        val remoteChanged = remote != base
        return when {
            !localChanged && remoteChanged -> remote
            localChanged && !remoteChanged -> local
            !localChanged && !remoteChanged -> local
            local == remote -> local
            localTime != remoteTime -> {
                val pickLocal = localTime > remoteTime
                conflicts += "$key $field: $local@$localTime vs $remote@$remoteTime -> ${if (pickLocal) "local" else "remote"}"
                if (pickLocal) local else remote
            }
            else -> {
                conflicts += "$key $field: tie-break"
                when (tieBreakFor(field)) {
                    TieBreak.FAVORITE_REMOVAL_WINS -> false      // 取消优先
                    TieBreak.READ_UNREAD_WINS -> false           // 未读优先
                    else -> local
                }
            }
        }
    }

    private fun decideLong(
        field: String,
        base: Long?,
        local: Long,
        remote: Long,
        baseTime: Long,
        localTime: Long,
        remoteTime: Long,
        key: String,
        conflicts: MutableList<String>,
    ): Long {
        val localChanged = local != base
        val remoteChanged = remote != base
        return when {
            !localChanged && remoteChanged -> remote
            localChanged && !remoteChanged -> local     // 页码回退能生效
            !localChanged && !remoteChanged -> local
            local == remote -> local
            localTime != remoteTime -> {
                val pickLocal = localTime > remoteTime
                conflicts += "$key $field: $local@$localTime vs $remote@$remoteTime -> ${if (pickLocal) "local" else "remote"}"
                if (pickLocal) local else remote
            }
            else -> {
                conflicts += "$key $field: tie-break lower"
                minOf(local, remote)
            }
        }
    }
}
