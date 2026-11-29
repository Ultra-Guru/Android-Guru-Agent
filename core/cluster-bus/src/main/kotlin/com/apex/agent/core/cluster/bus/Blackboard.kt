package com.apex.agent.core.cluster.bus

import com.apex.agent.core.cluster.model.AgentSlotId
import com.apex.agent.core.cluster.model.BlackboardEntry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * # 黑板（V3 终版 §9.2）
 *
 * 版本化 CAS：`publish(key, expectedVersion, value)` 冲突返回 [CasResult.Conflict] 并附当前值，
 * 由 cognition 决定重试或交 Arbiter。黑板只放「小事实」（≤ 2 KB），大内容一律 Artifact 引用。
 */
interface Blackboard {
    /** CAS 发布：expectedVersion 不匹配返回 [CasResult.Conflict]。 */
    suspend fun publish(
        key: String,
        value: String,
        expectedVersion: Long,
        writer: AgentSlotId,
        scope: String,
        evidenceId: String? = null,
    ): CasResult

    suspend fun read(key: String, scope: String): BlackboardEntry?

    suspend fun entries(scope: String): List<BlackboardEntry>

    /** 跨 agent 污染隔离：taint 该 writer 在 scope 内发布的事实（§15 Quarantine）。 */
    suspend fun taintByWriter(writer: AgentSlotId, scope: String): Int
}

sealed interface CasResult {
    data class Published(val entry: BlackboardEntry) : CasResult
    data class Conflict(val current: BlackboardEntry) : CasResult
    data class Rejected(val reason: String) : CasResult
}

/** 内存黑板（纯 JVM 可测）。 */
class InMemoryBlackboard(
    private val clock: () -> Long = System::currentTimeMillis,
) : Blackboard {
    private val entries = LinkedHashMap<String, BlackboardEntry>()
    private val mutex = Mutex()

    private fun keyOf(key: String, scope: String) = "$scope::$key"

    override suspend fun publish(
        key: String,
        value: String,
        expectedVersion: Long,
        writer: AgentSlotId,
        scope: String,
        evidenceId: String?,
    ): CasResult = mutex.withLock {
        val k = keyOf(key, scope)
        val current = entries[k]
        val currentVersion = current?.version ?: 0L
        if (currentVersion != expectedVersion) {
            return CasResult.Conflict(
                current ?: BlackboardEntry(key, "", 0, writer, scope, null, false, clock()),
            )
        }
        if (value.toByteArray(Charsets.UTF_8).size > BlackboardEntry.MAX_VALUE_BYTES) {
            return CasResult.Rejected("blackboard value exceeds ${BlackboardEntry.MAX_VALUE_BYTES} bytes")
        }
        val next = BlackboardEntry(
            key = key, value = value, version = currentVersion + 1,
            writer = writer, scope = scope, evidenceId = evidenceId, updatedAt = clock(),
        )
        entries[k] = next
        CasResult.Published(next)
    }

    override suspend fun read(key: String, scope: String): BlackboardEntry? =
        mutex.withLock { entries[keyOf(key, scope)] }

    override suspend fun entries(scope: String): List<BlackboardEntry> =
        mutex.withLock { entries.values.filter { it.scope == scope } }

    override suspend fun taintByWriter(writer: AgentSlotId, scope: String): Int = mutex.withLock {
        var count = 0
        entries.entries.toList().forEach { (k, e) ->
            if (e.scope == scope && e.writer == writer && !e.tainted) {
                entries[k] = e.copy(tainted = true)
                count++
            }
        }
        count
    }
}
