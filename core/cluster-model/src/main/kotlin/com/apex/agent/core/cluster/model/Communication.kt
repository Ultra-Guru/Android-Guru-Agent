package com.apex.agent.core.cluster.model

import kotlinx.serialization.Serializable

/**
 * # 通信与共享状态（V3 终版 §6.3 / §9）
 *
 * [Envelope] 是信箱消息（Channel 背压）；[BlackboardEntry] 是版本化 CAS 小事实（≤2KB）；
 * [Artifact] 是不可变、版本递增、sha256 校验的可验证交付物。
 */

@Serializable
data class Envelope(
    val id: String,
    val from: AgentSlotId?,
    val to: AgentSlotId?,
    val kind: EnvelopeKind,
    val body: String,
    val refs: List<ArtifactId> = emptyList(),
    val correlationId: CorrelationId,
    val ttlMillis: Long,
    val createdAt: Long,
    val acknowledged: Boolean = false,
)

@Serializable
data class BlackboardEntry(
    val key: String,
    val value: String,
    val version: Long,
    val writer: AgentSlotId,
    val scope: String,
    val evidenceId: String? = null,
    val tainted: Boolean = false,
    val updatedAt: Long,
) {
    companion object {
        const val MAX_VALUE_BYTES = 2048
    }
}

@Serializable
data class Artifact(
    val id: ArtifactId,
    val taskId: ClusterTaskId,
    val producer: AgentSlotId,
    val version: Int,
    val uri: String,
    val sha256: String,
    val mime: String,
    val pathGlobs: List<String> = emptyList(),
    val verifiedBy: List<AgentSlotId> = emptyList(),
    val createdAt: Long,
)

/**
 * 集群工具授权（§6.3 ToolGrant）：允许集/风险上限/路径/角色/nonce/过期。
 * 与 `ClusterRolePolicy`（角色默认允许集）构成双开关，任一未授权则工具整行隐藏。
 */
@Serializable
data class ToolGrant(
    val id: ToolGrantId,
    val slotId: AgentSlotId,
    val allowTools: Set<String> = emptySet(),
    val denyTools: Set<String> = emptySet(),
    val riskCeiling: RiskLevel = RiskLevel.CONFIRM_REQUIRED,
    val pathGlobs: List<String> = emptyList(),
    val roleScope: String,
    val issuedBy: AgentSlotId? = null,
    val expiresAt: Long,
    val nonce: String,
    val audit: Boolean = true,
    val usedNonce: Boolean = false,
) {
    fun isExpired(now: Long): Boolean = now >= expiresAt

    fun permits(toolId: String, risk: RiskLevel): Boolean {
        if (toolId in denyTools) return false
        if (toolId !in allowTools) return false
        return risk.ordinal <= riskCeiling.ordinal
    }
}

/** 工作区租约（§14.1）：worktree + tmux session + 端口块 + TTL，与授权同时签发回收。 */
@Serializable
data class WorkspaceLease(
    val leaseId: String,
    val taskId: ClusterTaskId,
    val slotId: AgentSlotId,
    val worktree: WorktreeSpec?,
    val tmuxSession: String?,
    val tmuxWindow: String? = null,
    val portBlockStart: Int,
    val portBlockSize: Int,
    val databaseNamespace: String,
    val ttlMillis: Long,
    val issuedAt: Long,
) {
    fun isExpired(now: Long): Boolean = now >= issuedAt + ttlMillis

    /** 端口块内分配：index 从 0 起，越界返回 null。 */
    fun portAt(index: Int): Int? =
        if (index in 0 until portBlockSize) portBlockStart + index else null
}

/** 审计事件（§6.3）：写审计失败进 BLOCKED_AUDIT，不静默完成。 */
@Serializable
data class AuditEvent(
    val seq: Long,
    val correlationId: CorrelationId,
    val taskId: ClusterTaskId,
    val slotId: AgentSlotId?,
    val action: String,
    val toolId: String? = null,
    val argsDigest: String,
    val decision: String,
    val nonce: String? = null,
    val policyVersion: PolicyVersion,
    val at: Long,
)

/** 检查点（§8.5）：每相出口 / 每 artifact 提交 / 每 30s 三时机写。 */
@Serializable
data class Checkpoint(
    val id: String,
    val taskId: ClusterTaskId,
    val phase: CognitionPhase,
    val graphSnapshot: String,
    val blackboardVersion: Long,
    val artifactRefs: List<ArtifactId> = emptyList(),
    val runtimeHandles: Map<String, String> = emptyMap(),
    val createdAt: Long,
)
