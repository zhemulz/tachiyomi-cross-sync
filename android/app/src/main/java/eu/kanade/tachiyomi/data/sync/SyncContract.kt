package eu.kanade.tachiyomi.data.sync

/**
 * 两端共享的同步协议契约 —— Android 与 Suwayomi 必须使用同一份。
 *
 * 这里只定义"身份"和"冲突规则"这些两端必须逐字一致的部分；
 * 传输层（SyncYomi / GitHub）各自实现，数据编解码各自沿用现有备份格式。
 *
 * 关键设计约束（用户要求）：
 *   1. 共同的记录身份：漫画 = sourceId|url，章节 = sourceId|url|chapterUrl
 *      —— 不能只用 title（会撞），也不能只用数据库主键（两端不一致）
 *   2. 相同冲突规则：三方合并，旧状态不得覆盖较新的对端变化
 *   3. 合并 base = 上次"确认落地"的版本（不是上次读到的版本）
 *   4. GitHub 的 sha 只作版本/前置条件，绝不当作时间戳
 */

object SyncContract {

    /** 协议版本。两端不一致时拒绝同步，避免互相破坏数据。 */
    const val PROTOCOL_VERSION: Int = 2

    /** 同步包含的字段（其余字段不同步，避免误覆盖设备本地状态）。 */
    val SYNCED_FIELDS: Set<String> = setOf(
        "favorite",          // 收藏 / 取消收藏
        "categories",        // 漫画所属分类
        "chapter.read",      // 章节已读 / 未读
        "chapter.lastPageRead", // 阅读页码（支持回退）
    )

    /** 漫画记录身份。两端必须用完全相同的拼接方式。 */
    fun mangaKey(sourceId: Long, url: String): String = "$sourceId|$url"

    /** 章节记录身份。 */
    fun chapterKey(sourceId: Long, mangaUrl: String, chapterUrl: String): String =
        "$sourceId|$mangaUrl|$chapterUrl"

    /**
     * 合并决策所需的版本信息。
     *
     * 注意：GitHub 的 blob/commit sha **不能** 用作时间戳 —— 它只表示"仓库内容版本"。
     * 时间戳必须来自数据本身（favoriteModifiedAt / chapter.lastModifiedAt / version）。
     */
    enum class VersionSource {
        /** 漫画收藏状态：BackupManga.favoriteModifiedAt（proto 107） */
        FAVORITE_MODIFIED_AT,

        /** 章节读/页码：BackupChapter.lastModifiedAt（proto 11） */
        CHAPTER_LAST_MODIFIED_AT,

        /** 兜底：记录自身 version 字段（proto 109 / 12） */
        RECORD_VERSION,
    }

    /**
     * 平局规则 —— 时间戳相同或缺失时的确定性决策。
     * 必须可复现：两端算出完全一样的结果。
     */
    enum class TieBreak {
        /** favorite 平局 → 取消优先（删除是显式意图） */
        FAVORITE_REMOVAL_WINS,

        /** read 平局 → 未读优先（避免漏看） */
        READ_UNREAD_WINS,

        /** lastPageRead 平局 → 较小页码优先（重读比漏看安全） */
        PAGE_LOWER_WINS,

        /** categories 平局 → 加入优先（不丢用户数据） */
        CATEGORY_JOIN_WINS,
    }

    fun tieBreakFor(field: String): TieBreak = when (field) {
        "favorite" -> TieBreak.FAVORITE_REMOVAL_WINS
        "chapter.read" -> TieBreak.READ_UNREAD_WINS
        "chapter.lastPageRead" -> TieBreak.PAGE_LOWER_WINS
        "categories" -> TieBreak.CATEGORY_JOIN_WINS
        else -> TieBreak.READ_UNREAD_WINS
    }

    /**
     * 三方合并的单字段决策 —— 两端必须完全一致。
     *
     * @param base    上次确认落地的值（可为 null = 该字段首次同步）
     * @param local   本地当前值
     * @param remote  仓库当前值
     * @param baseTime / localTime / remoteTime 对应字段的时间戳（无则 0）
     * @return Pair(采用的值, 决策说明)
     */
    fun <T> decide(
        base: T?,
        local: T,
        remote: T,
        baseTime: Long,
        localTime: Long,
        remoteTime: Long,
        tieBreak: TieBreak,
    ): Decision<T> {
        val localChanged = local != base
        val remoteChanged = remote != base

        return when {
            // 本地没改 → 跟随远端
            !localChanged && remoteChanged ->
                Decision(remote, "remote-changed")

            // 对端没改 → 用本地（取消收藏 / 读→未读 / 页码回退 都能生效）
            localChanged && !remoteChanged ->
                Decision(local, "local-changed")

            // 都没改 → 保持
            !localChanged && !remoteChanged ->
                Decision(local, "unchanged")

            // 两边改成一样的 → 一致
            local == remote ->
                Decision(local, "same-change")

            // 真并发 → 按时间戳决胜
            localTime != remoteTime ->
                Decision(
                    if (localTime > remoteTime) local else remote,
                    if (localTime > remoteTime) "local-newer" else "remote-newer",
                )

            // 时间戳无法区分 → 确定性 tie-break
            else -> Decision(applyTieBreak(local, remote, tieBreak), "tie-break")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> applyTieBreak(local: T, remote: T, tieBreak: TieBreak): T = when (tieBreak) {
        // 取消优先：任一方为 false 就取 false（返回"值"，不是返回"是否发生了取消"）
        TieBreak.FAVORITE_REMOVAL_WINS ->
            (if (local == false || remote == false) false else true) as T

        // 未读优先：任一方为 false 就取 false
        TieBreak.READ_UNREAD_WINS ->
            (if (local == true && remote == true) true else false) as T

        // 页码：较小者
        TieBreak.PAGE_LOWER_WINS -> minOf(local as Long, remote as Long) as T

        // 分类：加入优先（取并集由调用方处理，这里取 local）
        TieBreak.CATEGORY_JOIN_WINS -> local
    }

    data class Decision<T>(val value: T, val reason: String)
}
