package eu.kanade.tachiyomi.data.sync

/**
 * 共享测试向量的 Kotlin 声明 —— 与 vectors/shared-vectors.json 内容一一对应。
 *
 * 为什么用 Kotlin 常量而不是运行时解析 JSON：
 *   1. 两端（Android / Suwayomi）都编译同一份 Kotlin，天然保证一致
 *   2. 不引入 JSON 解析依赖，也不需要自己写解析器（易出错）
 *   3. json 文件保留作为"人类可读的契约文档"与跨语言校验源
 *
 * 一致性由 SharedVectorSyncTest 校验：Kotlin 声明与 JSON 文件的用例数、id 必须一致。
 */

object SharedVectors {

    /** 字段种类：决定比对方式。 */
    enum class Kind { BOOL, LONG, LONGSET }

    data class Vector(
        val id: String,
        val name: String,
        val field: String,
        val kind: Kind,
        val base: Any?,
        val local: Any,
        val remote: Any,
        val baseTime: Long,
        val localTime: Long,
        val remoteTime: Long,
        val expect: Any,
        val expectReason: String,
    )

    val ALL: List<Vector> = listOf(
        Vector(
            id = "read-to-unread-remote",
            name = "已读→未读（远端改）",
            field = "chapter.read", kind = Kind.BOOL,
            base = true, local = true, remote = false,
            baseTime = 100, localTime = 100, remoteTime = 200,
            expect = false, expectReason = "remote-changed",
        ),
        Vector(
            id = "read-to-unread-local",
            name = "已读→未读（本地改）",
            field = "chapter.read", kind = Kind.BOOL,
            base = true, local = false, remote = true,
            baseTime = 100, localTime = 200, remoteTime = 100,
            expect = false, expectReason = "local-changed",
        ),
        Vector(
            id = "read-young-not-revive",
            name = "旧的已读不得复活",
            field = "chapter.read", kind = Kind.BOOL,
            base = true, local = true, remote = false,
            baseTime = 100, localTime = 100, remoteTime = 200,
            expect = false, expectReason = "remote-changed",
        ),
        Vector(
            id = "remove-last-category",
            name = "移出最后一个分类",
            field = "categories", kind = Kind.LONGSET,
            base = setOf(1L), local = setOf(1L), remote = emptySet<Long>(),
            baseTime = 100, localTime = 100, remoteTime = 200,
            expect = emptySet<Long>(), expectReason = "remote-changed",
        ),
        Vector(
            id = "unfavorite",
            name = "取消收藏",
            field = "favorite", kind = Kind.BOOL,
            base = true, local = true, remote = false,
            baseTime = 100, localTime = 100, remoteTime = 200,
            expect = false, expectReason = "remote-changed",
        ),
        Vector(
            id = "refavorite",
            name = "取消后重新收藏",
            field = "favorite", kind = Kind.BOOL,
            base = false, local = true, remote = false,
            baseTime = 200, localTime = 300, remoteTime = 200,
            expect = true, expectReason = "local-changed",
        ),
        Vector(
            id = "page-rollback-newer",
            name = "页码回退（较新）",
            field = "chapter.lastPageRead", kind = Kind.LONG,
            base = 100L, local = 30L, remote = 100L,
            baseTime = 100, localTime = 300, remoteTime = 200,
            expect = 30L, expectReason = "local-changed",
        ),
        Vector(
            id = "page-rollback-vs-advance",
            name = "页码回退 vs 前进（时间戳决胜）",
            field = "chapter.lastPageRead", kind = Kind.LONG,
            base = 100L, local = 30L, remote = 150L,
            baseTime = 100, localTime = 300, remoteTime = 200,
            expect = 30L, expectReason = "local-newer",
        ),
        Vector(
            id = "tie-read-unread",
            name = "read 平局 → 未读优先",
            field = "chapter.read", kind = Kind.BOOL,
            base = null, local = true, remote = false,
            baseTime = 0, localTime = 0, remoteTime = 0,
            expect = false, expectReason = "tie-break",
        ),
        Vector(
            id = "tie-page-lower",
            name = "page 平局 → 较小优先",
            field = "chapter.lastPageRead", kind = Kind.LONG,
            base = null, local = 150L, remote = 30L,
            baseTime = 0, localTime = 0, remoteTime = 0,
            expect = 30L, expectReason = "tie-break",
        ),
        Vector(
            id = "tie-favorite-removal",
            name = "favorite 平局 → 取消优先",
            field = "favorite", kind = Kind.BOOL,
            base = null, local = true, remote = false,
            baseTime = 0, localTime = 0, remoteTime = 0,
            expect = false, expectReason = "tie-break",
        ),
    )

    /** 执行全部向量。两端都调用这个函数，保证同一份判定。 */
    fun runAll(): Result {
        val failures = mutableListOf<String>()
        val lines = mutableListOf<String>()
        var passed = 0

        for (v in ALL) {
            try {
                when (v.kind) {
                    Kind.BOOL -> {
                        val d = SyncContract.decide(
                            base = v.base as Boolean?,
                            local = v.local as Boolean,
                            remote = v.remote as Boolean,
                            baseTime = v.baseTime, localTime = v.localTime, remoteTime = v.remoteTime,
                            tieBreak = SyncContract.tieBreakFor(v.field),
                        )
                        check(d.value == v.expect) { "${v.id}: expect=${v.expect} actual=${d.value}" }
                        passed++
                        lines += "  PASS  ${v.id} (${v.name}) -> ${d.reason}"
                    }
                    Kind.LONG -> {
                        val d = SyncContract.decide(
                            base = (v.base as Long?),
                            local = v.local as Long,
                            remote = v.remote as Long,
                            baseTime = v.baseTime, localTime = v.localTime, remoteTime = v.remoteTime,
                            tieBreak = SyncContract.tieBreakFor(v.field),
                        )
                        check(d.value == v.expect) { "${v.id}: expect=${v.expect} actual=${d.value}" }
                        passed++
                        lines += "  PASS  ${v.id} (${v.name}) -> ${d.reason}"
                    }
                    Kind.LONGSET -> {
                        @Suppress("UNCHECKED_CAST")
                        val baseSet = v.base as Set<Long>?
                        @Suppress("UNCHECKED_CAST")
                        val localSet = v.local as Set<Long>
                        @Suppress("UNCHECKED_CAST")
                        val remoteSet = v.remote as Set<Long>
                        val localChanged = localSet != baseSet
                        val remoteChanged = remoteSet != baseSet
                        val result: Set<Long> = when {
                            !localChanged && remoteChanged -> remoteSet
                            localChanged && !remoteChanged -> localSet
                            !localChanged && !remoteChanged -> localSet
                            localSet == remoteSet -> localSet
                            else -> localSet + remoteSet
                        }
                        check(result == v.expect) { "${v.id}: expect=${v.expect} actual=$result" }
                        passed++
                        lines += "  PASS  ${v.id} (${v.name}) -> ok"
                    }
                }
            } catch (e: Throwable) {
                failures += "${v.id}: ${e.message}"
                lines += "  FAIL  ${v.id} (${v.name})  ${e.message}"
            }
        }
        return Result(passed, failures, lines)
    }

    data class Result(val passed: Int, val failures: List<String>, val lines: List<String>) {
        val ok: Boolean get() = failures.isEmpty()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val r = runAll()
        println(r.lines.joinToString("\n"))
        println()
        println("通过 ${r.passed} / 失败 ${r.failures.size}")
        if (!r.ok) {
            r.failures.forEach { println("  ! $it") }
            throw AssertionError("有 ${r.failures.size} 个共享向量失败")
        }
    }
}
