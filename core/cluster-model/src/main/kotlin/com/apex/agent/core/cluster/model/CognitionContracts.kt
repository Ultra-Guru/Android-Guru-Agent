package com.apex.agent.core.cluster.model

/**
 * # 认知层跨模块契约（V3 终版 §5.7）
 *
 * 这些类型被 cognition 产出、engine 消费、bus 持久化，故定义在 model 层；
 * 策略与相位机的行为实现住 `:core:cluster-cognition`。
 */

/** 认知预算：total/used/perSlot + 验证保留比例。 */
@kotlinx.serialization.Serializable
data class CognitionBudget(
    val totalTokens: Long,
    val usedTokens: Long = 0,
    val perSlotTokens: Map<String, Long> = emptyMap(),
    val wallClockMillis: Long,
    val currencyMicros: Long? = null,
    val reserveForVerify: Float = 0.15f,
) {
    /** 剩余可自由支配比例（已扣除验证保留）。 */
    fun headroom(): Float {
        if (totalTokens <= 0) return 0f
        val free = (totalTokens * (1f - reserveForVerify)) - usedTokens
        return (free / totalTokens).coerceIn(0f, 1f)
    }
}

/** 委派决策（DELEGATE 输出）：fork + 契约 + 授权 + 租约 + 钱包一次性签发。 */
@kotlinx.serialization.Serializable
data class DelegationDecision(
    val subTaskId: SubTaskId,
    val slotId: AgentSlotId,
    val policyId: String,
    val fork: ContextFork,
    val contract: ContractBlock,
    val grant: ToolGrant,
    val lease: WorkspaceLease,
    val wallet: Budget,
    val idempotencyKey: String,
    val expiresAt: Long,
    val failurePolicy: FailurePolicy = FailurePolicy(),
)

@kotlinx.serialization.Serializable
data class FailurePolicy(
    val maxRetries: Int = 2,
    val backoffBaseMillis: Long = 500,
    val onBuildFailure: OnBuildFailure = OnBuildFailure.RETURN_TO_EXECUTE,
    val onEvidenceMissing: OnEvidenceMissing = OnEvidenceMissing.RERUN_VERIFY,
)

enum class OnBuildFailure { RETURN_TO_EXECUTE, ARBITRATE }
enum class OnEvidenceMissing { RERUN_VERIFY, REQUEST_REVIEW }

/** 相位转移记录：每相入口写一条，全部进 DETAIL 与 AUDIT_ONLY 流。 */
@kotlinx.serialization.Serializable
data class PhaseTransition(
    val from: CognitionPhase?,
    val to: CognitionPhase,
    val reason: String,
    val policyVersion: PolicyVersion,
    val tokenBefore: Long,
    val tokenAfter: Long,
    val at: Long,
)

/** 认知追踪事件：相位、决策、耗时、证据 ID。 */
@kotlinx.serialization.Serializable
data class CognitionTraceEvent(
    val seq: Long,
    val correlationId: CorrelationId,
    val taskId: ClusterTaskId,
    val slotId: AgentSlotId?,
    val phase: CognitionPhase,
    val kind: TraceKind,
    val summary: String,
    val evidenceIds: List<String> = emptyList(),
    val usage: Usage? = null,
    val at: Long,
)

/** 策略决策输出：strategy + reason + policyVersion（不含任何 thinking level 字段）。 */
@kotlinx.serialization.Serializable
data class StrategyDecision(
    val strategy: ClusterStrategy,
    val reason: String,
    val policyVersion: PolicyVersion,
)

/** 仲裁结果：winner + 理由 + 异见；平票必须转人工或 Lead 裁决并标注。 */
@kotlinx.serialization.Serializable
data class ArbitrationResult(
    val conflictId: String,
    val winnerArtifactId: ArtifactId?,
    val rule: ArbitrationRule,
    val arbiterProfileId: ModelProfileId,
    val reason: String,
    val dissent: List<String> = emptyList(),
    val tied: Boolean = false,
    val decidedByHuman: Boolean = false,
    val decidedAt: Long,
)

/** 停止条件判定结果。 */
@kotlinx.serialization.Serializable
data class StopEvaluation(
    val shouldStop: Boolean,
    val matchedConditions: List<String> = emptyList(),
    val action: StopAction = StopAction.COMPLETE,
)

/**
 * 停止条件（§5.7）。以「判据种类 + 参数」数据化表达，策略层填充。
 * 六种：AllVerified / BudgetThreshold / ConsecutiveFailures / WallClock / UserAbort / NoProgress。
 */
@kotlinx.serialization.Serializable
sealed interface StopCondition {
    @kotlinx.serialization.Serializable
    data object AllVerified : StopCondition

    @kotlinx.serialization.Serializable
    data class BudgetThreshold(val remainingFraction: Float) : StopCondition

    @kotlinx.serialization.Serializable
    data class ConsecutiveFailures(val count: Int) : StopCondition

    @kotlinx.serialization.Serializable
    data class WallClock(val timeoutMillis: Long) : StopCondition

    @kotlinx.serialization.Serializable
    data class UserAbort(val token: String) : StopCondition

    @kotlinx.serialization.Serializable
    data class NoProgress(val phases: Int) : StopCondition
}
