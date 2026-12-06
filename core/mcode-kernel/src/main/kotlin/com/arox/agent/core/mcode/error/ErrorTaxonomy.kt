package com.arox.agent.core.mcode.error

import com.arox.agent.core.mcode.verdict.ReasonCode

/**
 * 统一错误分类表（Spec 2.2 修订 R-错误分类 / 卷02 §11.1 / 卷03 §11）。
 *
 * 现状有五套互不相通的词汇：`on_failure`（ToolDescriptor）、`ToolErrorCode`（tool-registry）、
 * MCP JSON-RPC error code、provider 错误（LlmErrorText / ModelRuntimeException）、journal status
 * （TaskStatus / StepStatus / OperationStatus）、外加 legacy `FailureClass`。`fallbackToolId` 的触发
 * 条件与失败分解必须基于**一张表**，否则装配层的降级规则无法实现。
 *
 * 本表是那张表：任何来源的错误先映射成 [CauseCode]，再由 [CauseCode.recovery] 与
 * [CauseCode.fallbackEligible] 决定处置。映射不削表（A3-2），不改 `final_reason_code`。
 */
enum class FailureCategory { CODE, INFRA, ENV, PERCEPTION, CAPABILITY, SCHEMA, ASSEMBLY, CONSENT, SLOT, CHECKPOINT, BUDGET, ALIGNMENT, IPC, LIFECYCLE }

/** 失败后的确定性处置路线（卷02 §11.1「恢复动作」列的枚举化）。 */
enum class RecoveryRoute {
    /** 回 S2 重新生成 PlanDelta（允许一次反思）。 */
    REGENERATE_PLAN,
    /** 重跑该验证器一次。 */
    RERUN_VALIDATOR,
    /** 交设备轴记录，终态 INCOMPLETE。 */
    INCOMPLETE_ENV,
    /** 重新 Ground，不换工具名再试。 */
    REGROUND,
    /** 整表原子重装配。 */
    REASSEMBLE,
    /** ACA `FIX_ARGS` 一次（S-11）。 */
    FIX_ARGS_ONCE,
    /** 确定性拒绝，不重试。 */
    REJECT_NO_RETRY,
    /** 走 AskUser 桥：NEEDS_CLARIFICATION。 */
    CLARIFY,
    /** 越权 / 渠道不允许：OUT_OF_SCOPE。 */
    OUT_OF_SCOPE,
    /** 装配作废、重生成。 */
    INVALIDATE_ASSEMBLY,
    /** 必须用户确认，不静默续跑。 */
    AWAIT_USER,
    /** 终态 INCOMPLETE。 */
    INCOMPLETE_BUDGET,
    /** 三种 ACA 纠正之一或终态。 */
    ACA_CORRECT_OR_TERMINAL,
    /** 回退到 StateGraph 锚点。 */
    BACKTRACK_ANCHOR,
}

/**
 * 统一 `cause_code`。枚举成员顺序与整型码固定，随 `protocolVersion` 版本化。
 */
enum class CauseCode(
    val code: Int,
    val category: FailureCategory,
    val recovery: RecoveryRoute,
    /** 该类失败是否允许触发 `fallbackToolId`（必须是确定性条件，不由模型判断）。 */
    val fallbackEligible: Boolean = false,
    /** 整个 run 至多一次的有界反思是否适用（ADR-41）。 */
    val reflectable: Boolean = false,
    /** 对应的内核终态原因码（One cause → one reason）。 */
    val reasonCode: ReasonCode,
) {
    CODE_ERROR(1, FailureCategory.CODE, RecoveryRoute.REGENERATE_PLAN, reflectable = true, reasonCode = ReasonCode.VALIDATOR_FAILED),
    TEST_INFRA_ERROR(2, FailureCategory.INFRA, RecoveryRoute.RERUN_VALIDATOR, reasonCode = ReasonCode.VALIDATOR_FAILED),
    ENV_ANOMALY(3, FailureCategory.ENV, RecoveryRoute.INCOMPLETE_ENV, reasonCode = ReasonCode.ENV_ANOMALY),
    SELECTOR_STALE(4, FailureCategory.PERCEPTION, RecoveryRoute.REGROUND, reflectable = true, reasonCode = ReasonCode.NAVIGATION_NOT_ARRIVED),
    CAPABILITY_LOST(5, FailureCategory.CAPABILITY, RecoveryRoute.REASSEMBLE, fallbackEligible = true, reasonCode = ReasonCode.CAPABILITY_LOST),
    SCHEMA_REJECTED(6, FailureCategory.SCHEMA, RecoveryRoute.FIX_ARGS_ONCE, reasonCode = ReasonCode.ALIGNMENT_REJECTED),
    NOT_ASSEMBLED(7, FailureCategory.ASSEMBLY, RecoveryRoute.REJECT_NO_RETRY, reasonCode = ReasonCode.ALIGNMENT_REJECTED),
    CONSENT_REQUIRED(8, FailureCategory.CONSENT, RecoveryRoute.CLARIFY, reasonCode = ReasonCode.CONSENT_REQUIRED),
    CONSENT_DENIED(9, FailureCategory.CONSENT, RecoveryRoute.OUT_OF_SCOPE, reasonCode = ReasonCode.CONSENT_DENIED),
    SLOT_STALE(10, FailureCategory.SLOT, RecoveryRoute.INVALIDATE_ASSEMBLY, reasonCode = ReasonCode.SLOT_STALE),
    STALE_CHECKPOINT(11, FailureCategory.CHECKPOINT, RecoveryRoute.AWAIT_USER, reasonCode = ReasonCode.STALE_CHECKPOINT_AWAITING_USER),
    BUDGET_EXHAUSTED(12, FailureCategory.BUDGET, RecoveryRoute.INCOMPLETE_BUDGET, reasonCode = ReasonCode.BUDGET_EXHAUSTED),
    ALIGNMENT_REJECTED(13, FailureCategory.ALIGNMENT, RecoveryRoute.ACA_CORRECT_OR_TERMINAL, reasonCode = ReasonCode.ALIGNMENT_REJECTED),
    CHANNEL_REJECTED(14, FailureCategory.CAPABILITY, RecoveryRoute.OUT_OF_SCOPE, fallbackEligible = true, reasonCode = ReasonCode.OUT_OF_ALLOWLIST),
    IPC_PARTIAL(15, FailureCategory.IPC, RecoveryRoute.AWAIT_USER, reasonCode = ReasonCode.ENV_ANOMALY),
    EXECUTOR_DEAD(16, FailureCategory.LIFECYCLE, RecoveryRoute.REASSEMBLE, reasonCode = ReasonCode.CAPABILITY_LOST),
    GROUND_STALE(17, FailureCategory.PERCEPTION, RecoveryRoute.REGROUND, reasonCode = ReasonCode.ENV_ANOMALY),
    BELIEF_INCONSISTENT(18, FailureCategory.PERCEPTION, RecoveryRoute.REGROUND, reflectable = true, reasonCode = ReasonCode.AMBIGUOUS_ASSERTION),
    GOAL_DRIFT(19, FailureCategory.CODE, RecoveryRoute.BACKTRACK_ANCHOR, reflectable = true, reasonCode = ReasonCode.VALIDATOR_FAILED),
    ;

    companion object {
        fun fromCode(code: Int): CauseCode? = entries.firstOrNull { it.code == code }

        fun fromName(name: String): CauseCode? = entries.firstOrNull { it.name == name }
    }
}

/** 五套错误词汇的来源标识（映射表的键之一）。 */
enum class ErrorVocabulary {
    /** ToolDescriptor.on_failure */
    ON_FAILURE,
    /** tool-registry `ToolErrorCode` slug */
    TOOL_ERROR_CODE,
    /** MCP JSON-RPC error code（数值字符串） */
    JSON_RPC,
    /** provider 错误（LlmErrorText slug 或 ModelRuntimeException 类名） */
    PROVIDER,
    /** journal status（TaskStatus / StepStatus / OperationStatus） */
    JOURNAL_STATUS,
    /** legacy `FailureClass` */
    FAILURE_CLASS,
    /** DCP 结构化意图错误码 */
    DCP,
    /** 已经是 CauseCode 名 */
    CAUSE_CODE,
}

/** 统一错误：来源 + 原始码 + 归并后的 cause + 可选 fallback 工具。 */
data class UnifiedError(
    val vocabulary: ErrorVocabulary,
    val rawCode: String,
    val cause: CauseCode,
    val fallbackToolId: String? = null,
    val detail: String? = null,
) {
    val reasonCode: ReasonCode get() = cause.reasonCode
}

/**
 * 映射表本体。每个来源一张 `Map<String, CauseCode>`，查不到一律落到 [CauseCode.CODE_ERROR]
 * 并保留原始码（不丢信息、不臆造分类）。
 */
object ErrorTaxonomy {

    val ON_FAILURE: Map<String, CauseCode> = mapOf(
        "CAPABILITY_LOST" to CauseCode.CAPABILITY_LOST,
        "RETRYABLE" to CauseCode.IPC_PARTIAL,
        "SCHEMA_REJECTED" to CauseCode.SCHEMA_REJECTED,
        "NOT_ASSEMBLED" to CauseCode.NOT_ASSEMBLED,
        "CONSENT_REQUIRED" to CauseCode.CONSENT_REQUIRED,
        "CHANNEL_REJECTED" to CauseCode.CHANNEL_REJECTED,
        "SLOT_STALE" to CauseCode.SLOT_STALE,
        "TIMEOUT" to CauseCode.IPC_PARTIAL,
    )

    val TOOL_ERROR_CODE: Map<String, CauseCode> = mapOf(
        "invalid_json" to CauseCode.SCHEMA_REJECTED,
        "missing_argument" to CauseCode.SCHEMA_REJECTED,
        "invalid_argument" to CauseCode.SCHEMA_REJECTED,
        "not_found" to CauseCode.SELECTOR_STALE,
        "permission_denied" to CauseCode.CONSENT_REQUIRED,
        "sandbox_violation" to CauseCode.CHANNEL_REJECTED,
        "timeout" to CauseCode.IPC_PARTIAL,
        "execution_failed" to CauseCode.CODE_ERROR,
        "cancelled" to CauseCode.BUDGET_EXHAUSTED,
    )

    val JSON_RPC: Map<String, CauseCode> = mapOf(
        "-32700" to CauseCode.SCHEMA_REJECTED,
        "-32600" to CauseCode.SCHEMA_REJECTED,
        "-32601" to CauseCode.NOT_ASSEMBLED,
        "-32602" to CauseCode.SCHEMA_REJECTED,
        "-32000" to CauseCode.CODE_ERROR,
        "-32001" to CauseCode.CONSENT_REQUIRED,
        "-32002" to CauseCode.CONSENT_DENIED,
    )

    val PROVIDER: Map<String, CauseCode> = mapOf(
        "auth_failed" to CauseCode.CONSENT_DENIED,
        "rate_limited" to CauseCode.IPC_PARTIAL,
        "network_failed" to CauseCode.IPC_PARTIAL,
        "service_unavailable" to CauseCode.IPC_PARTIAL,
        "request_rejected" to CauseCode.SCHEMA_REJECTED,
        "response_invalid" to CauseCode.CODE_ERROR,
        "response_too_large" to CauseCode.BUDGET_EXHAUSTED,
        "response_truncated" to CauseCode.CODE_ERROR,
        "content_filtered" to CauseCode.CHANNEL_REJECTED,
        "no_first_token" to CauseCode.IPC_PARTIAL,
        "stream_stalled" to CauseCode.IPC_PARTIAL,
        "config_invalid" to CauseCode.ENV_ANOMALY,
        "capability_mismatch" to CauseCode.CAPABILITY_LOST,
        "fallback_exhausted" to CauseCode.BUDGET_EXHAUSTED,
        "ModelConfigurationError" to CauseCode.ENV_ANOMALY,
        "ProviderConfigurationError" to CauseCode.ENV_ANOMALY,
        "ModelCapabilityMismatch" to CauseCode.CAPABILITY_LOST,
        "ModelUnavailable" to CauseCode.IPC_PARTIAL,
        "ModelRateLimited" to CauseCode.IPC_PARTIAL,
        "ModelTimeout" to CauseCode.IPC_PARTIAL,
        "ModelAuthenticationFailed" to CauseCode.CONSENT_DENIED,
        "ModelRequestRejected" to CauseCode.SCHEMA_REJECTED,
        "ModelResponseInvalid" to CauseCode.CODE_ERROR,
        "ModelFallbackExhausted" to CauseCode.BUDGET_EXHAUSTED,
    )

    val JOURNAL_STATUS: Map<String, CauseCode> = mapOf(
        "WAITING_USER" to CauseCode.CONSENT_REQUIRED,
        "PAUSED" to CauseCode.STALE_CHECKPOINT,
        "CANCELLING" to CauseCode.BUDGET_EXHAUSTED,
        "RECOVERING" to CauseCode.STALE_CHECKPOINT,
        "RETRYING" to CauseCode.CODE_ERROR,
        "FAILED" to CauseCode.CODE_ERROR,
        "CANCELLED" to CauseCode.BUDGET_EXHAUSTED,
        "UNKNOWN" to CauseCode.ENV_ANOMALY,
    )

    val FAILURE_CLASS: Map<String, CauseCode> = mapOf(
        "TRANSIENT" to CauseCode.IPC_PARTIAL,
        "TIMEOUT" to CauseCode.IPC_PARTIAL,
        "PERMISSION" to CauseCode.CONSENT_REQUIRED,
        "FATAL" to CauseCode.CODE_ERROR,
    )

    val DCP: Map<String, CauseCode> = mapOf(
        "UNKNOWN_INTENT" to CauseCode.NOT_ASSEMBLED,
        "DEVICE_PERMISSION_REQUIRED" to CauseCode.CAPABILITY_LOST,
        "INVALID_PARAMS" to CauseCode.SCHEMA_REJECTED,
        "PATH_DENIED" to CauseCode.CHANNEL_REJECTED,
        "GUARD_REJECTED" to CauseCode.CHANNEL_REJECTED,
        "STALE_CONFIRM_TOKEN" to CauseCode.STALE_CHECKPOINT,
        "CONFIRM_TOKEN_REQUIRED" to CauseCode.CONSENT_REQUIRED,
        "DENIED_BY_USER" to CauseCode.CONSENT_DENIED,
        "EXEC_FAILED" to CauseCode.CODE_ERROR,
        "VERIFY_FAILED" to CauseCode.CODE_ERROR,
        "DCP_DISABLED" to CauseCode.CHANNEL_REJECTED,
    )

    private fun tableFor(vocabulary: ErrorVocabulary): Map<String, CauseCode> = when (vocabulary) {
        ErrorVocabulary.ON_FAILURE -> ON_FAILURE
        ErrorVocabulary.TOOL_ERROR_CODE -> TOOL_ERROR_CODE
        ErrorVocabulary.JSON_RPC -> JSON_RPC
        ErrorVocabulary.PROVIDER -> PROVIDER
        ErrorVocabulary.JOURNAL_STATUS -> JOURNAL_STATUS
        ErrorVocabulary.FAILURE_CLASS -> FAILURE_CLASS
        ErrorVocabulary.DCP -> DCP
        ErrorVocabulary.CAUSE_CODE -> emptyMap()
    }

    /**
     * 把任一来源的错误码归并成 [UnifiedError]。大小写不敏感；查不到落到 CODE_ERROR 并保留原码。
     * [fallbackToolId] 只在 `cause.fallbackEligible` 时保留——其它一律置空，防止降级规则被滥用。
     */
    fun map(vocabulary: ErrorVocabulary, rawCode: String, fallbackToolId: String? = null, detail: String? = null): UnifiedError {
        val normalized = rawCode.trim()
        val cause = if (vocabulary == ErrorVocabulary.CAUSE_CODE) {
            CauseCode.fromName(normalized.uppercase())
        } else {
            tableFor(vocabulary).entries.firstOrNull { it.key.equals(normalized, ignoreCase = true) }?.value
        } ?: CauseCode.CODE_ERROR
        return UnifiedError(
            vocabulary = vocabulary,
            rawCode = rawCode,
            cause = cause,
            fallbackToolId = if (cause.fallbackEligible) fallbackToolId else null,
            detail = detail,
        )
    }

    /** 执行器 `final_reason_code` → 一个主 cause（取映射表的第一个）。 */
    fun fromExecutorReason(code: ReasonCode, detail: String? = null): UnifiedError =
        UnifiedError(
            vocabulary = ErrorVocabulary.CAUSE_CODE,
            rawCode = code.name,
            cause = ReasonCode.executorToCause(code).firstOrNull() ?: CauseCode.CODE_ERROR,
            fallbackToolId = null,
            detail = detail,
        )
}
