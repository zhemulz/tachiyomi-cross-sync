package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import java.io.IOException

/**
 * 同步后端选择 —— Worker 通过它决定用 SyncYomi 还是 GitHub。
 *
 * 两端（Android / Suwayomi）都走同一个选择逻辑，保证协议与冲突规则一致。
 */
enum class SyncBackendKind {
    /** 现有 SyncYomi HTTP 服务端（保留，不破坏已验证的入口）。 */
    SYNCYOMI,

    /** GitHub 私有仓库（本轮新增）。 */
    GITHUB,
}

/** 后端配置。令牌只在内存中传递，不写入日志。 */
sealed class SyncBackendConfig {
    /** SyncYomi：仅允许 https（loopback 允许 http）。 */
    data class SyncYomi(val serverUrl: String, val token: String) : SyncBackendConfig()

    /** GitHub：owner/repo/branch + PAT。 */
    data class GitHub(
        val owner: String,
        val repo: String,
        val branch: String = "main",
        val token: String,
    ) : SyncBackendConfig()

    /** 日志/状态展示用，**绝不包含 token**。 */
    fun redactedDescription(): String = when (this) {
        is SyncYomi -> "SyncYomi: $serverUrl"
        is GitHub -> "GitHub: $owner/$repo@$branch"
    }
}

/** 一次同步尝试的统一结果。 */
data class SyncRunResult(
    val applied: Boolean,
    val conflicts: List<String>,
    val message: String,
    val conflictExhausted: Boolean = false,
)

/**
 * 统一同步引擎 —— 两端共用同一套不变式。
 *
 * 核心流程（保证 base 只在上次确认落地后更新）：
 *  1. 读远端当前状态
 *  2. 用 base 做三方合并（旧状态不会覆盖对端的新改动）
 *  3. 条件写入（CAS）；冲突则重读重试，**base 保持不变**
 *  4. 写入成功后，上层才 apply 到本地数据库
 *  5. apply 成功后才更新 cursor + base
 */
object SyncEngine {

    /** 合并单次结果。供测试与两端复用。 */
    data class MergeOutcome(
        val merged: List<BackupManga>,
        val conflicts: List<String>,
        val changed: Boolean,
    )

    /**
     * 三方合并：base / local / remote。
     * base 为 null 表示首次同步（退化为两方）。
     */
    fun mergeManga(
        base: List<BackupManga>?,
        local: List<BackupManga>,
        remote: List<BackupManga>,
    ): MergeOutcome {
        val baseMap = base?.associateBy { "${it.source}|${it.url}" } ?: emptyMap()
        val localMap = local.associateBy { "${it.source}|${it.url}" }
        val remoteMap = remote.associateBy { "${it.source}|${it.url}" }
        val keys = LinkedHashSet<String>().apply {
            addAll(baseMap.keys); addAll(localMap.keys); addAll(remoteMap.keys)
        }

        val conflicts = mutableListOf<String>()
        val merged = mutableListOf<BackupManga>()
        var changed = false

        for (key in keys) {
            val b = baseMap[key]
            val l = localMap[key]
            val r = remoteMap[key]
            when {
                l == null && r == null -> changed = true      // 两边都删了
                l == null -> { merged += r!!; changed = true }
                r == null -> { merged += l; changed = true }
                else -> {
                    val m = mergeOne(b, l, r, conflicts)
                    if (m != r) changed = true
                    merged += m
                }
            }
        }
        // 条数变化也算改动
        if (merged.size != remote.size) changed = true
        return MergeOutcome(merged, conflicts, changed)
    }

    /** 合并单本漫画。字段级三方判定，见 SyncContract.decide。 */
    private fun mergeOne(
        b: BackupManga?,
        l: BackupManga,
        r: BackupManga,
        conflicts: MutableList<String>,
    ): BackupManga {
        val key = "${l.source}|${l.url}"

        val favorite = SyncContract.decide(
            base = b?.favorite,
            local = l.favorite,
            remote = r.favorite,
            baseTime = 0,
            localTime = l.lastModifiedAt,
            remoteTime = r.lastModifiedAt,
            tieBreak = SyncContract.tieBreakFor("favorite"),
        ).also { if (it.reason.contains("tie") || it.reason.contains("newer")) conflicts += "$key favorite: ${it.reason}" }

        val categories = mergeCategories(b?.categories, l.categories, r.categories)

        val baseCh = b?.chapters?.associateBy { it.url } ?: emptyMap()
        val localCh = l.chapters.associateBy { it.url }
        val remoteCh = r.chapters.associateBy { it.url }
        val chUrls = LinkedHashSet<String>().apply {
            addAll(remoteCh.keys); addAll(localCh.keys); addAll(baseCh.keys)
        }
        val chapters = chUrls.mapNotNull { url ->
            val bc = baseCh[url]; val lc = localCh[url]; val rc = remoteCh[url]
            when {
                lc == null && rc == null -> null
                lc == null -> rc
                rc == null -> lc
                else -> {
                    val ck = "$key|$url"
                    val read = SyncContract.decide(
                        base = bc?.read, local = lc.read, remote = rc.read,
                        baseTime = 0, localTime = lc.lastModifiedAt, remoteTime = rc.lastModifiedAt,
                        tieBreak = SyncContract.tieBreakFor("chapter.read"),
                    ).also { if (it.reason.contains("tie") || it.reason.contains("newer")) conflicts += "$ck read: ${it.reason}" }

                    val page = SyncContract.decide(
                        base = bc?.lastPageRead, local = lc.lastPageRead, remote = rc.lastPageRead,
                        baseTime = 0, localTime = lc.lastModifiedAt, remoteTime = rc.lastModifiedAt,
                        tieBreak = SyncContract.tieBreakFor("chapter.lastPageRead"),
                    ).also { if (it.reason.contains("tie") || it.reason.contains("newer")) conflicts += "$ck page: ${it.reason}" }

                    rc.read = read.value
                    rc.bookmark = when (val previous = bc?.bookmark) {
                        null -> lc.bookmark || rc.bookmark
                        lc.bookmark -> rc.bookmark
                        else -> lc.bookmark
                    }
                    rc.lastPageRead = page.value
                    rc.lastModifiedAt = maxOf(lc.lastModifiedAt, rc.lastModifiedAt)
                    rc.version = maxOf(lc.version, rc.version)
                    rc
                }
            }
        }

        r.favorite = favorite.value
        r.categories = categories
        r.chapters = chapters
        r.history = listOfNotNull(
            (l.history + r.history).filter { it.lastRead > 0 }
                .maxWithOrNull(compareBy({ it.lastRead }, { it.url }))
                ?.copy(readDuration = 0),
        )
        r.lastModifiedAt = maxOf(l.lastModifiedAt, r.lastModifiedAt)
        r.version = maxOf(l.version, r.version)
        return r
    }

    /** 分类集合三方合并：移出能生效，平局加入优先。 */
    private fun mergeCategories(base: List<Long>?, local: List<Long>, remote: List<Long>): List<Long> {
        val b = base?.toSet() ?: emptySet()
        val l = local.toSet()
        val r = remote.toSet()
        val all = LinkedHashSet<Long>().apply { addAll(b); addAll(l); addAll(r) }
        val out = mutableListOf<Long>()
        for (id in all) {
            val wasIn = id in b
            val inL = id in l
            val inR = id in r
            val lChanged = inL != wasIn
            val rChanged = inR != wasIn
            val keep = when {
                !lChanged && rChanged -> inR
                lChanged && !rChanged -> inL
                !lChanged && !rChanged -> inL
                else -> inL || inR
            }
            if (keep) out += id
        }
        return out.sorted()
    }

    /**
     * 抛给 UI 的错误，消息里**不含** token。
     */
    class SyncException(message: String, cause: Throwable? = null) : IOException(message, cause)
}
