package eu.kanade.tachiyomi.data.sync.github

/**
 * 三方合并的纯 JVM 版本 —— 与 github-sync/transport/merge.js 语义逐条对齐。
 *
 * 为什么单独抽一个纯 JVM 版本：
 *   1. 可以脱离 Android 编译与测试（用 kotlinc + JUnit，不需要 SDK）
 *   2. Android 侧的 GitHubTransport 直接调用它，保证"验证过的逻辑 == 上线的逻辑"
 *   3. Node 版只作参照，不作为交付物（用户明确要求）
 *
 * 合并规则（与 Node 版一致，逐字段）：
 *   1. local == base → 本地没改 → 用 remote
 *   2. remote == base → 对端没改 → 用 local
 *   3. 两边都改且不同 → 真并发，用记录级时间戳/版本决胜；时间戳相同用确定性 tie-break
 *   4. 两边相同 → 采用
 */

/** 参与合并的漫画字段快照。用值类型避免可变共享。 */
data class MangaState(
    val source: Long,
    val url: String,
    val title: String,
    val favorite: Boolean,
    val favoriteModifiedAt: Long,
    val categories: Set<Long>,
    val lastModifiedAt: Long,
    val version: Long,
    val chapters: List<ChapterState>,
) {
    val key: String get() = "$source|$url"
}

data class ChapterState(
    val url: String,
    val name: String,
    val read: Boolean,
    val lastPageRead: Long,
    val dateFetch: Long,
    val dateUpload: Long,
    val lastModifiedAt: Long,
    val version: Long,
)

data class CategoryState(val name: String, val order: Long)

data class LibraryState(
    val manga: List<MangaState> = emptyList(),
    val categories: List<CategoryState> = emptyList(),
)

/** 冲突记录，供 UI 展示。 */
data class MergeConflict(
    val kind: String,
    val key: String,
    val resolution: String,
    val detail: String,
)

data class MergeResult(
    val state: LibraryState,
    val conflicts: List<MergeConflict>,
)

object ThreeWayMerger {

    fun merge(base: LibraryState?, local: LibraryState, remote: LibraryState): MergeResult {
        val conflicts = mutableListOf<MergeConflict>()

        val baseMap = base?.manga?.associateBy { it.key } ?: emptyMap()
        val localMap = local.manga.associateBy { it.key }
        val remoteMap = remote.manga.associateBy { it.key }
        val allKeys = LinkedHashSet<String>().apply {
            addAll(baseMap.keys); addAll(localMap.keys); addAll(remoteMap.keys)
        }

        val mergedManga = mutableListOf<MangaState>()
        for (key in allKeys) {
            val b = baseMap[key]
            val l = localMap[key]
            val r = remoteMap[key]
            when {
                l == null && r == null -> Unit                       // 两边都没了
                l == null -> mergedManga += r!!                      // 本地没有 → 取远端
                r == null -> mergedManga += l                        // 远端没有 → 取本地
                else -> mergedManga += mergeManga(b, l, r, conflicts)
            }
        }

        return MergeResult(
            state = LibraryState(
                manga = mergedManga,
                categories = mergeCategories(base?.categories, local.categories, remote.categories),
            ),
            conflicts = conflicts,
        )
    }

    private fun mergeManga(
        b: MangaState?,
        l: MangaState,
        r: MangaState,
        conflicts: MutableList<MergeConflict>,
    ): MangaState {
        val fav = mergeFavorite(b, l, r, conflicts)
        val cats = mergeCategorySet(b?.categories, l.categories, r.categories, l.key, conflicts)

        val baseCh = b?.chapters?.associateBy { it.url } ?: emptyMap()
        val localCh = l.chapters.associateBy { it.url }
        val remoteCh = r.chapters.associateBy { it.url }
        val urls = LinkedHashSet<String>().apply {
            addAll(baseCh.keys); addAll(localCh.keys); addAll(remoteCh.keys)
        }
        val chapters = urls.mapNotNull { url ->
            val bc = baseCh[url]; val lc = localCh[url]; val rc = remoteCh[url]
            when {
                lc == null && rc == null -> null
                lc == null -> rc
                rc == null -> lc
                else -> mergeChapter(bc, lc, rc, l, conflicts)
            }
        }.sortedBy { it.url }

        return MangaState(
            source = l.source,
            url = l.url,
            title = l.title.ifEmpty { r.title.ifEmpty { b?.title ?: "" } },
            favorite = fav,
            favoriteModifiedAt = maxOf(l.favoriteModifiedAt, r.favoriteModifiedAt),
            categories = cats,
            lastModifiedAt = maxOf(l.lastModifiedAt, r.lastModifiedAt),
            version = maxOf(l.version, r.version) + 1,
            chapters = chapters,
        )
    }

    private fun mergeFavorite(
        b: MangaState?,
        l: MangaState,
        r: MangaState,
        conflicts: MutableList<MergeConflict>,
    ): Boolean {
        val wasFav = b?.favorite
        val lChanged = l.favorite != wasFav
        val rChanged = r.favorite != wasFav
        return when {
            !lChanged && rChanged -> r.favorite
            lChanged && !rChanged -> l.favorite          // 取消收藏 / 重新收藏 都能生效
            !lChanged && !rChanged -> l.favorite
            l.favorite == r.favorite -> l.favorite
            else -> {
                val lm = l.favoriteModifiedAt
                val rm = r.favoriteModifiedAt
                if (lm != rm) {
                    conflicts += MergeConflict(
                        "favorite", l.key,
                        if (lm > rm) "local-newer" else "remote-newer",
                        "local=${l.favorite}@$lm remote=${r.favorite}@$rm",
                    )
                    if (lm > rm) l.favorite else r.favorite
                } else {
                    // 时间戳无法区分 → 取消优先（删除是显式意图，更保守）
                    conflicts += MergeConflict("favorite", l.key, "tie-break-removal", "timestamps equal; removal wins")
                    false
                }
            }
        }
    }

    private fun mergeCategorySet(
        baseCats: Set<Long>?,
        localCats: Set<Long>,
        remoteCats: Set<Long>,
        key: String,
        conflicts: MutableList<MergeConflict>,
    ): Set<Long> {
        val b = baseCats ?: emptySet()
        val all = LinkedHashSet<Long>().apply { addAll(b); addAll(localCats); addAll(remoteCats) }
        val out = mutableSetOf<Long>()

        for (id in all) {
            val wasIn = id in b
            val inL = id in localCats
            val inR = id in remoteCats
            val lChanged = inL != wasIn
            val rChanged = inR != wasIn

            val keep = when {
                !lChanged && rChanged -> inR
                lChanged && !rChanged -> inL      // 移出最后一个分类能生效
                !lChanged && !rChanged -> inL
                else -> inL || inR                // 真并发：加入优先，不丢数据
            }
            if (keep) out += id

            if (lChanged && rChanged && inL != inR) {
                conflicts += MergeConflict(
                    "category", key,
                    if (keep) "joined" else "removed",
                    "cat $id: local=$inL remote=$inR",
                )
            }
        }
        return out
    }

    private fun mergeChapter(
        b: ChapterState?,
        l: ChapterState,
        r: ChapterState,
        manga: MangaState,
        conflicts: MutableList<MergeConflict>,
    ): ChapterState {
        val key = "${manga.key}|${l.url}"

        val read = mergeRead(b, l, r, key, conflicts)
        val page = mergeLastPage(b, l, r, key, conflicts)

        return ChapterState(
            url = l.url,
            name = l.name.ifEmpty { r.name.ifEmpty { b?.name ?: "" } },
            read = read,
            lastPageRead = page,
            dateFetch = maxOf(l.dateFetch, r.dateFetch),
            dateUpload = maxOf(l.dateUpload, r.dateUpload),
            lastModifiedAt = maxOf(l.lastModifiedAt, r.lastModifiedAt),
            version = maxOf(l.version, r.version) + 1,
        )
    }

    private fun mergeRead(
        b: ChapterState?,
        l: ChapterState,
        r: ChapterState,
        key: String,
        conflicts: MutableList<MergeConflict>,
    ): Boolean {
        val wasRead = b?.read
        val lChanged = l.read != wasRead
        val rChanged = r.read != wasRead
        return when {
            !lChanged && rChanged -> r.read
            lChanged && !rChanged -> l.read       // 读 → 未读 能生效
            !lChanged && !rChanged -> l.read
            l.read == r.read -> l.read
            else -> {
                val lm = l.lastModifiedAt
                val rm = r.lastModifiedAt
                if (lm != rm) {
                    conflicts += MergeConflict("read", key, if (lm > rm) "local-newer" else "remote-newer",
                        "local=${l.read}@$lm remote=${r.read}@$rm")
                    if (lm > rm) l.read else r.read
                } else {
                    // 平局：未读优先（避免把未读误标已读导致漏看）
                    conflicts += MergeConflict("read", key, "tie-break-unread", "timestamps equal; unread wins")
                    false
                }
            }
        }
    }

    private fun mergeLastPage(
        b: ChapterState?,
        l: ChapterState,
        r: ChapterState,
        key: String,
        conflicts: MutableList<MergeConflict>,
    ): Long {
        val wasPage = b?.lastPageRead
        val lChanged = l.lastPageRead != wasPage
        val rChanged = r.lastPageRead != wasPage
        return when {
            !lChanged && rChanged -> r.lastPageRead
            lChanged && !rChanged -> l.lastPageRead   // 页码回退能生效
            !lChanged && !rChanged -> l.lastPageRead
            l.lastPageRead == r.lastPageRead -> l.lastPageRead
            else -> {
                val lm = l.lastModifiedAt
                val rm = r.lastModifiedAt
                if (lm != rm) {
                    conflicts += MergeConflict("lastPageRead", key, if (lm > rm) "local-newer" else "remote-newer",
                        "${l.lastPageRead}@$lm vs ${r.lastPageRead}@$rm")
                    if (lm > rm) l.lastPageRead else r.lastPageRead
                } else {
                    // 平局：取较小页码（重读比漏看安全）
                    conflicts += MergeConflict("lastPageRead", key, "tie-break-lower", "timestamps equal; lower page wins")
                    minOf(l.lastPageRead, r.lastPageRead)
                }
            }
        }
    }

    private fun mergeCategories(
        baseCats: List<CategoryState>?,
        localCats: List<CategoryState>,
        remoteCats: List<CategoryState>,
    ): List<CategoryState> {
        val b = baseCats?.associateBy { it.name } ?: emptyMap()
        val l = localCats.associateBy { it.name }
        val r = remoteCats.associateBy { it.name }
        val names = LinkedHashSet<String>().apply {
            addAll(b.keys); addAll(l.keys); addAll(r.keys)
        }
        val out = mutableListOf<CategoryState>()
        for (name in names) {
            val wasIn = b.containsKey(name)
            val inL = l.containsKey(name)
            val inR = r.containsKey(name)
            val lChanged = inL != wasIn
            val rChanged = inR != wasIn
            val keep = when {
                !lChanged && rChanged -> inR
                lChanged && !rChanged -> inL
                !lChanged && !rChanged -> inL
                else -> inL || inR
            }
            if (keep) out += (r[name] ?: l[name] ?: b[name])!!
        }
        return out
    }
}
