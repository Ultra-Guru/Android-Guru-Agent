package com.arox.agent.core.mcode.evidence

import com.arox.agent.core.mcode.RkJson
import kotlinx.serialization.json.JsonElement

/**
 * 证据来源及其优先级（rank 越小越可信，卷02 §6 / 卷03 证据集）：
 * 执行器回执 > 装配表 / 接地快照 > provider 自述 > 模型推断。
 * 冲突时低 rank 胜出，败者全部记录在案而不是丢弃——事后审计要能看到「谁说了什么」。
 */
enum class EvidenceSource(val rank: Int) {
    EXECUTOR_RECEIPT(1),
    ASSEMBLY_OR_SNAPSHOT(2),
    PROVIDER_CLAIM(3),
    MODEL_INFERENCE(4),
    ;

    init {
        require(rank > 0) { "evidence rank must be positive" }
    }
}

/** 一条证据断言：来源 + 值（JSON，按规范形比较）+ 可选引用（receipt / snapshot / blob）。 */
data class EvidenceClaim(
    val source: EvidenceSource,
    val value: JsonElement,
    val ref: String? = null,
)

/** 裁决结果：胜者、全部败者（按 rank 升序，最可信的败者在前；同级保持输入顺序）、与胜者取值不同的败者数。 */
data class PrecedenceDecision(
    val winner: EvidenceClaim,
    val losers: List<EvidenceClaim>,
    val mismatchCount: Int,
)

object EvidencePrecedence {

    /**
     * 最低 rank 胜出。同 rank 多条取值不同：第一条胜出但全部记入败者（不静默合并）。
     * 取值比较走 [RkJson.canonical]：`"1"`（字符串）与 `1`（数字）视为不同值。
     */
    fun resolve(claims: List<EvidenceClaim>): PrecedenceDecision {
        require(claims.isNotEmpty()) { "at least one evidence claim is required" }
        val winner = claims.minBy { it.source.rank }
        val losers = claims.filter { it !== winner }.sortedBy { it.source.rank }
        val winnerValue = RkJson.canonical(winner.value)
        val mismatchCount = losers.count { RkJson.canonical(it.value) != winnerValue }
        return PrecedenceDecision(winner = winner, losers = losers, mismatchCount = mismatchCount)
    }
}
