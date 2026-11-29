package com.apex.agent.core.cluster.model

import kotlinx.serialization.Serializable

/**
 * # 流式事件与证据包（V3 终版 §6.4 / §14.3）
 *
 * [ClusterStreamEvent] 对齐 AG-UI：seq 全局单调为断线重放锚点；`subagentRunId`（本仓即
 * slotId）标识产生事件的 slot，缺省事件归 lead；usage 放该消息最后一个事件（last-write-wins）。
 */

@Serializable
data class ClusterStreamEvent(
    val seq: Long,
    val threadId: String,
    val runId: String,
    val parentRunId: String? = null,
    val subagentRunId: String? = null,
    val slotId: AgentSlotId? = null,
    val kind: EventKind,
    val text: String,
    val toolId: String? = null,
    val argsDigest: String? = null,
    val phase: CognitionPhase? = null,
    val visibility: StreamVisibility,
    val correlationId: CorrelationId,
    val usage: Usage? = null,
    val stepName: String? = null,
    val ts: Long,
) {
    /** 派生流投影键：稳定 key 是列表不重组风暴的前提（§12.3）。 */
    fun itemKey(): String = when (kind) {
        EventKind.FINAL_ANSWER -> "final:${correlationId.v}"
        EventKind.ARTIFACT_VERSIONED -> "artifact:${toolId ?: text}:$seq"
        else -> "ev:$seq"
    }
}

@Serializable
data class Usage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val totalTokens: Long = 0,
    val mWh: Long = 0,
) {
    /** 计量口径：input+output+cacheRead*0.1+cacheWrite*0.25（§7.4，权重设置可调）。 */
    fun billable(cacheReadWeight: Float = 0.1f, cacheWriteWeight: Float = 0.25f): Long =
        inputTokens + outputTokens +
            (cacheReadTokens * cacheReadWeight).toLong() + (cacheWriteTokens * cacheWriteWeight).toLong()

    fun plus(other: Usage): Usage = Usage(
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
        cacheReadTokens = cacheReadTokens + other.cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens + other.cacheWriteTokens,
        totalTokens = totalTokens + other.totalTokens,
        mWh = mWh + other.mWh,
    )
}

/** 证据包（§14.3）。缺任一 requiredEvidenceKinds 即 BLOCKED_AUDIT，禁止 SYNTHESIZE。 */
@Serializable
data class EvidenceBundle(
    val taskId: ClusterTaskId,
    val artifactId: ArtifactId,
    val artifactVersion: Int,
    val producerSlot: AgentSlotId,
    val reviewerSlot: AgentSlotId,
    val reviewerProfileId: ModelProfileId,
    val gateCommands: List<String> = emptyList(),
    val exitCodes: List<Int> = emptyList(),
    val testCounts: Map<String, Int> = emptyMap(),
    val diffStat: String? = null,
    val fileOwnershipCheck: Boolean = true,
    val exclusionProofHash: String? = null,
    val screenshots: List<String> = emptyList(),
    val traceRef: String? = null,
    val mWh: Long = 0,
    val kinds: Set<EvidenceKind> = emptySet(),
    val outcome: GateOutcome = GateOutcome.FAIL,
    val reasons: List<String> = emptyList(),
    val createdAt: Long,
    val signature: String? = null,
)

/** 证据门结果（§5.7 EvidenceGate.evaluate 的产物）。 */
@Serializable
data class GateResult(
    val outcome: GateOutcome,
    val reasons: List<String> = emptyList(),
    val missingKinds: Set<EvidenceKind> = emptySet(),
) {
    companion object {
        fun pass(): GateResult = GateResult(GateOutcome.PASS)
        fun fail(reason: String): GateResult = GateResult(GateOutcome.FAIL, reasons = listOf(reason))
        fun blocked(reason: String): GateResult = GateResult(GateOutcome.BLOCKED_AUDIT, reasons = listOf(reason))
    }
}

/** 确认请求（AskUser 三级路由：slot 级 / 任务级 / 安全级，§8.3）。 */
@Serializable
data class ConfirmRequest(
    val nonce: String,
    val scope: ConfirmScope,
    val slotId: AgentSlotId? = null,
    val title: String,
    val detailLines: List<String> = emptyList(),
    val createdAt: Long,
    val allowLabel: String = "允许",
    val denyLabel: String = "拒绝",
) {
    companion object {
        /** 主流确认卡折叠阈值：超 5 行折叠 + Show all。 */
        const val FOLD_LINES = 5
    }
}

enum class ConfirmScope { SLOT, TASK, SAFETY }
