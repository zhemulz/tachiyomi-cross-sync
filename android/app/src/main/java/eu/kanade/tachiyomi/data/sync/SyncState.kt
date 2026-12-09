package eu.kanade.tachiyomi.data.sync

/**
 * 同步状态持久化契约 —— 两端共用同一套 key 语义。
 *
 * 用户要求的核心不变式：
 *   - base 必须是"上次确认落地"的版本，不是"上次读到的版本"
 *   - 只有本地变更成功应用后，才推进 cursor / 更新 base
 *   - GitHub sha 只作版本前置条件，不能当时间戳
 */
data class SyncState(
    /** 已成功应用到本地的仓库版本游标。0 = 从未同步。 */
    val appliedCursor: Long = 0,

    /** 上次确认落地的仓库快照（三方合并的 base）。null = 首次同步，退化为两方。 */
    val baseSnapshot: ByteArray? = null,

    /** 上次成功上传时本地记录的逐记录哈希，用于增量判断。 */
    val uploadedHashes: Map<String, String> = emptyMap(),

    /** 设备标识，绑定到具体设备而不是账号。 */
    val deviceId: String = "",

    /** 仓库是否要求全量重传（服务端检测到格式/代数变化时置位）。 */
    val fullRequested: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SyncState) return false
        return appliedCursor == other.appliedCursor &&
            (baseSnapshot?.contentEquals(other.baseSnapshot ?: ByteArray(0)) ?: (other.baseSnapshot == null)) &&
            uploadedHashes == other.uploadedHashes &&
            deviceId == other.deviceId &&
            fullRequested == other.fullRequested
    }

    override fun hashCode(): Int {
        var result = appliedCursor.hashCode()
        result = 31 * result + (baseSnapshot?.contentHashCode() ?: 0)
        result = 31 * result + uploadedHashes.hashCode()
        result = 31 * result + deviceId.hashCode()
        result = 31 * result + fullRequested.hashCode()
        return result
    }
}

/** 一次同步尝试的结果。调用方根据 outcome 决定是否推进状态。 */
data class SyncOutcome(
    val applied: Boolean,
    val newCursor: Long,
    val conflicts: List<String>,
    val message: String,
) {
    companion object {
        fun noChange(cursor: Long) = SyncOutcome(false, cursor, emptyList(), "无变化")

        fun appliedOk(cursor: Long, conflicts: List<String>) =
            SyncOutcome(true, cursor, conflicts, if (conflicts.isEmpty()) "已应用" else "已应用（有 ${conflicts.size} 处并发修改）")

        fun failed(cursor: Long, msg: String) = SyncOutcome(false, cursor, emptyList(), msg)
    }
}

/**
 * 同步执行的核心不变量 —— 抽出来供两端调用，避免各写一套导致语义漂移。
 */
object SyncInvariants {

    /**
     * 是否应该推进游标。
     *
     * 规则：只有"本地变更已成功应用"才推进。传输失败、合并失败、应用失败都不推进。
     * 这保证重试时会用同一个 base 重新合并，不会丢数据。
     */
    fun shouldAdvanceCursor(outcome: SyncOutcome, applySucceeded: Boolean): Boolean =
        outcome.applied && applySucceeded

    /**
     * 冲突时是否应保持原 base。
     *
     * 规则：CAS 冲突（远端被别人改了）→ 重读远端，但 **base 保持不变**，
     * 因为本地还没成功应用任何新版本。只有应用成功后 base 才更新。
     */
    fun shouldKeepBaseOnConflict(outcome: SyncOutcome): Boolean = !outcome.applied

    /**
     * 是否应把状态回写为新的 base + cursor。
     * 必须同时满足：已应用且应用过程未抛异常。
     */
    fun nextState(current: SyncState, outcome: SyncOutcome, applySucceeded: Boolean, newBase: ByteArray?): SyncState {
        if (!shouldAdvanceCursor(outcome, applySucceeded)) return current
        return current.copy(
            appliedCursor = outcome.newCursor,
            baseSnapshot = newBase,
            fullRequested = false,
        )
    }
}
