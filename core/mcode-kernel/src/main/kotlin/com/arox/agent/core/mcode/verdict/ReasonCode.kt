package com.arox.agent.core.mcode.verdict

import com.arox.agent.core.mcode.error.CauseCode
import kotlinx.serialization.Serializable

/**
 * `ReasonCode` 封闭枚举（卷02 §13.5 / A3-2）—— 内核与执行器统一的终态原因码。
 *
 * - 内核 12 个 + 执行器 6 个原子码，整型码随 AIDL `protocolVersion` 一起版本化；新增码必须走 ADR 变更。
 * - 一条 Observation 有且仅有一个 `author = EXECUTOR` 的 `final_reason_code`；
 *   内核的 `intent_consistency_hint` 是并列的 trace 字段，不改码、不触发重试（单一裁决点 A2-2）。
 * - 这不是安全仪表盘：枚举不得汇聚成任何「安全分数」（INV-02）。
 */
@Serializable
enum class ReasonCode(val code: Int, val author: ReasonAuthor) {
    // ── 内核 12 ──────────────────────────────────────────────────────────────
    ALL_REQUIRED_ASSERTIONS_PASSED(1, ReasonAuthor.KERNEL),
    VALIDATOR_FAILED(2, ReasonAuthor.KERNEL),
    NAVIGATION_NOT_ARRIVED(3, ReasonAuthor.KERNEL),
    CONSENT_DENIED(4, ReasonAuthor.KERNEL),
    OUT_OF_ALLOWLIST(5, ReasonAuthor.KERNEL),
    BUDGET_EXHAUSTED(6, ReasonAuthor.KERNEL),
    CAPABILITY_LOST(7, ReasonAuthor.KERNEL),
    SLOT_STALE(8, ReasonAuthor.EXECUTOR),
    STALE_CHECKPOINT_AWAITING_USER(9, ReasonAuthor.KERNEL),
    AMBIGUOUS_ASSERTION(10, ReasonAuthor.KERNEL),
    ENV_ANOMALY(11, ReasonAuthor.KERNEL),
    ALIGNMENT_REJECTED(12, ReasonAuthor.KERNEL),

    // ── 执行器 6 个原子码（映射不是替换，不得削表）────────────────────────────
    CAPABILITY_UNAVAILABLE(13, ReasonAuthor.EXECUTOR),
    CONSENT_REQUIRED(14, ReasonAuthor.EXECUTOR),
    PRECONDITION_FAILED(15, ReasonAuthor.EXECUTOR),
    SCHEMA_INVALID(16, ReasonAuthor.EXECUTOR),
    TIMEOUT(17, ReasonAuthor.EXECUTOR),
    ;

    /** 该码是否可能由 [author] 产出（SLOT_STALE 两边都可能）。 */
    fun authoredBy(author: ReasonAuthor): Boolean = author in authors

    private val authors: Set<ReasonAuthor>
        get() = if (this == SLOT_STALE) setOf(ReasonAuthor.KERNEL, ReasonAuthor.EXECUTOR) else setOf(author)

    companion object {
        fun fromCode(code: Int): ReasonCode? = entries.firstOrNull { it.code == code }

        fun fromName(name: String): ReasonCode? = entries.firstOrNull { it.name == name }

        /** 执行器原子码 → 内核 cause_code 的归并（A3-2 映射表，映射不是替换）。 */
        fun executorToCause(code: ReasonCode): List<CauseCode> = when (code) {
            CAPABILITY_UNAVAILABLE -> listOf(CauseCode.CAPABILITY_LOST, CauseCode.CHANNEL_REJECTED)
            SLOT_STALE -> listOf(CauseCode.SLOT_STALE)
            CONSENT_REQUIRED -> listOf(CauseCode.CONSENT_REQUIRED, CauseCode.CONSENT_DENIED)
            PRECONDITION_FAILED -> listOf(CauseCode.NOT_ASSEMBLED, CauseCode.STALE_CHECKPOINT, CauseCode.ALIGNMENT_REJECTED)
            SCHEMA_INVALID -> listOf(CauseCode.SCHEMA_REJECTED)
            TIMEOUT -> listOf(CauseCode.BUDGET_EXHAUSTED, CauseCode.IPC_PARTIAL, CauseCode.ENV_ANOMALY)
            else -> emptyList()
        }
    }
}

enum class ReasonAuthor { KERNEL, EXECUTOR }

/**
 * 内核侧的意图一致性提示（卷02 §5.2.1）：只作 hint，不终止流程、不改最终码、不触发重试。
 */
@Serializable
enum class IntentConsistencyHint {
    INTENT_TOOL_MATCH,
    SCHEMA_HINT,
    CAPABILITY_HINT,
    CHANNEL_HINT,
    CONSENT_HINT,
    SLOT_HINT,
}
