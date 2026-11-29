package com.apex.agent.core.cluster.model

import kotlinx.serialization.Serializable

/**
 * # 任务、子任务与预算（V3 终版 §6.3）
 *
 * `ClusterTask` 持全局语义；`SubTask` 持委派语义（fork + 契约 + 排除证明 + 幂等键）。
 * 时间戳统一 epochMillis（Long），避免引 kotlinx-datetime 依赖。
 */

@Serializable
data class ClusterTask(
    val id: ClusterTaskId,
    val correlationId: CorrelationId,
    val goal: GoalContract,
    val topology: ClusterTopology = ClusterTopology.STAR,
    val slots: List<AgentSlot> = emptyList(),
    val graph: PlanGraph? = null,
    val budget: Budget,
    val policyVersion: PolicyVersion,
    val source: TaskSource = TaskSource.USER,
    val originCodingTaskId: String? = null,
    val state: ClusterRunState = ClusterRunState.CREATED,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class SubTask(
    val id: SubTaskId,
    val parent: SubTaskId? = null,
    val assignee: AgentSlotId,
    val title: String,
    val input: ContextFork? = null,
    val contract: ContractBlock? = null,
    val exclusion: ExclusionProof? = null,
    val dependsOn: Set<String> = emptySet(),
    val artifacts: List<ArtifactId> = emptyList(),
    val state: SubTaskRunState = SubTaskRunState.CREATED,
    val budget: Budget,
    val leaseId: String? = null,
    val idempotencyKey: String,
    val failureClass: FailureClass? = null,
)

@Serializable
data class Budget(
    val id: BudgetId,
    val taskTokens: Long,
    val usedTokens: Long = 0,
    val perSlotTokens: Map<String, Long> = emptyMap(),
    val wallClockMillis: Long,
    val currencyMicros: Long? = null,
    val hardStop: Boolean = true,
) {
    /** 剩余比例 0..1。 */
    fun headroom(): Float = if (taskTokens <= 0) 0f else ((taskTokens - usedTokens).coerceAtLeast(0).toFloat() / taskTokens)

    fun slotUsed(slotId: AgentSlotId): Long = perSlotTokens[slotId.v] ?: 0L

    fun withUsage(slotId: AgentSlotId, tokens: Long): Budget = copy(
        usedTokens = usedTokens + tokens,
        perSlotTokens = perSlotTokens + (slotId.v to (slotUsed(slotId) + tokens)),
    )

    fun isExhausted(): Boolean = hardStop && usedTokens >= taskTokens
}

/**
 * 上下文三件套之一：从 lead 检查点派生的只读快照（§9.3，schemaVersion 2）。
 * v1 快照读取时包装为 v2：confirmedFacts 为空、ExclusionProof 全 true。
 */
@Serializable
data class ContextFork(
    val schemaVersion: Int = CONTEXT_FORK_SCHEMA_VERSION,
    val fromCheckpointId: String?,
    val readFiles: List<ForkedFile> = emptyList(),
    val confirmedFacts: List<ConfirmedFact> = emptyList(),
    val toolResultDigest: String? = null,
    val artifactRefs: List<ArtifactId> = emptyList(),
    val tokenBudget: Long = 0,
) {
    companion object {
        const val CONTEXT_FORK_SCHEMA_VERSION = 2

        /** v1 快照升级包装。 */
        fun fromLegacyV1(checkpointId: String?, readFiles: List<ForkedFile>, tokenBudget: Long): ContextFork =
            ContextFork(
                fromCheckpointId = checkpointId,
                readFiles = readFiles,
                tokenBudget = tokenBudget,
            )
    }
}

@Serializable
data class ForkedFile(
    val path: String,
    val sha256: String,
    val revision: String? = null,
)

@Serializable
data class ConfirmedFact(
    val key: String,
    val value: String,
    val evidenceId: String,
)

/**
 * 共享约定块（§9.3）：`fileOwnership` 是 disjoint audit 唯一真源。
 * 重叠即在 CONTRACT 相拒绝并行，不等合并期才发现冲突。
 */
@Serializable
data class ContractBlock(
    val interfaces: List<String> = emptyList(),
    val naming: List<String> = emptyList(),
    val fileOwnership: Map<String, List<String>> = emptyMap(),
    val acceptance: List<AcceptanceCriterion> = emptyList(),
    val outputSchema: String? = null,
) {
    /** 返回重叠的 (路径, 拥有者集合)；无重叠返回空。 */
    fun ownershipOverlaps(): Map<String, Set<String>> {
        val owners = LinkedHashMap<String, MutableSet<String>>()
        fileOwnership.forEach { (slotIdRaw, globs) ->
            globs.forEach { glob -> owners.getOrPut(glob) { LinkedHashSet() }.add(slotIdRaw) }
        }
        return owners.filterValues { it.size > 1 }
    }
}

/** 排除证明（schemaVersion 2）：证明注入上下文未夹带禁止内容。 */
@Serializable
data class ExclusionProof(
    val schemaVersion: Int = EXCLUSION_PROOF_SCHEMA_VERSION,
    val excludedFullParentHistory: Boolean = true,
    val excludedPeerRawThoughts: Boolean = true,
    val excludedSecrets: Boolean = true,
    val excludedUngrantedMemory: Boolean = true,
    val hashOfIncludedContext: String,
) {
    companion object {
        const val EXCLUSION_PROOF_SCHEMA_VERSION = 2
        val ALL_TRUE_EXCEPT_HASH = setOf(
            "excludedFullParentHistory", "excludedPeerRawThoughts", "excludedSecrets", "excludedUngrantedMemory",
        )
    }
}
