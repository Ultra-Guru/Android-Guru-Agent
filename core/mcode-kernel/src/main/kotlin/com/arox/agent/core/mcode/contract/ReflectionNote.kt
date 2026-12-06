package com.arox.agent.core.mcode.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * ReflectionNote（卷02 §2.6 / ADR-41 / A2-3）：有界反思的定长归因。
 *
 * - 整个 run 至多一条（`reflectionUsed` 为 run 级计数器：续跑不重置、重放不回退）；
 * - `statement` 硬上限 S-06（160 字符）；只写 working memory，**`persist_across_sessions` 恒为 false**；
 * - 触发条件三选一：回执 ok=false 且 cause ∈ {SELECTOR_STALE, SCHEMA_REJECTED, CAPABILITY_LOST, TIMEOUT}、
 *   BELIEF_INCONSISTENT、GOAL_DRIFT 且 distance 上升。
 * - 不是第二条推理线：归因由确定性规则从执行器回执生成，不调用模型。
 */
@Serializable
data class ReflectionNote(
    @SerialName("note_id") val noteId: String,
    val trigger: String,
    @SerialName("cause_code") val causeCode: String,
    @SerialName("evidence_refs") val evidenceRefs: List<String> = emptyList(),
    val statement: String,
    @SerialName("max_chars") val maxChars: Int = 160,
    val scope: String = "working_memory_only",
    @SerialName("persist_across_sessions") val persistAcrossSessions: Boolean = false,
    @SerialName("applied_to") val appliedTo: String? = null,
) {
    init {
        require(statement.length <= maxChars) { "reflection statement exceeds S-06 ($maxChars chars)" }
        require(!persistAcrossSessions) { "ReflectionNote never persists across sessions (ADR-41)" }
        require(scope == "working_memory_only") { "reflection scope is working_memory_only" }
    }

    companion object {
        val TRIGGERS_ALLOWING_REFLECTION: Set<String> = setOf(
            "SELECTOR_STALE", "SCHEMA_REJECTED", "CAPABILITY_LOST", "TIMEOUT",
            "BELIEF_INCONSISTENT", "GOAL_DRIFT",
        )

        /** 确定性生成归因文本（不调用模型）：cause + 归一化错误签名，截断到上限。 */
        fun statementFor(causeCode: String, errorSignature: String?, maxChars: Int): String {
            val raw = "$causeCode: ${errorSignature ?: "no error signature"}"
            return if (raw.length <= maxChars) raw else raw.take(maxChars)
        }
    }
}
