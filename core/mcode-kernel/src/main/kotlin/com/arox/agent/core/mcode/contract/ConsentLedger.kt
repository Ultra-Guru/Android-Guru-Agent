package com.arox.agent.core.mcode.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * ConsentLedger（卷02 A2-16）—— 同意只有一本账。
 *
 * 签发 / 消费 / 过期 / 撤销都只在这里；`AlignmentCheck` 只读并产出 `CONSENT_HINT`，不自行判定、不弹窗；
 * PlanGraph 人工确认闸与 MCP 调用前同意复用同一 [requestId]，不另起弹窗。硬验收：单次写操作弹窗数 = 1（N-06）。
 * 字段与 `rk/schemas/consent_ledger.schema.json` 逐字一致。
 */
@Serializable
enum class ConsentScope { one_shot, session }

@Serializable
enum class ConsentRisk { read, write, external, payment }

@Serializable
enum class ConsentIssuer { PlanGraph_user_confirm, MCP_per_call, user_settings }

@Serializable
enum class ConsentState { granted, denied, expired, revoked }

@Serializable
data class ConsentEntry(
    @SerialName("request_id") val requestId: String,
    /** 恰好四元组 `[run_id, node_id, tool_id, sha256:args]`（schema minItems=maxItems=4）。 */
    @SerialName("idempotency_key") val idempotencyKey: List<String>,
    val scope: ConsentScope,
    val risk: ConsentRisk,
    @SerialName("ttl_ms") val ttlMs: Long,
    val issuer: ConsentIssuer,
    val state: ConsentState,
    val consumed: Boolean = false,
    @SerialName("consent_id") val consentId: String,
) {
    init {
        require(idempotencyKey.size == 4) { "idempotency_key must have exactly 4 elements" }
        require(ttlMs >= 0) { "ttl_ms must be >= 0" }
    }

    companion object {
        /** G12 / N-12：幂等键 = `[run_id, node_id, tool_id, sha256(args 规范形)]`。 */
        fun idempotencyKey(runId: String, nodeId: String, toolId: String, argsCanonical: String): List<String> =
            listOf(runId, nodeId, toolId, com.arox.agent.core.mcode.RkJson.hashRef(argsCanonical))
    }
}

@Serializable
data class ConsentLedger(
    @SerialName("ledger_id") val ledgerId: String,
    @SerialName("run_id") val runId: String,
    val entries: List<ConsentEntry> = emptyList(),
    /** 自上次循环顶刷新以来有新签发 / 撤销 → 触发 RefreshAssembly 预检（Q06）。 */
    val dirty: Boolean = false,
) {
    init {
        require(runId.isNotBlank()) { "run_id must not be blank" }
    }
}
