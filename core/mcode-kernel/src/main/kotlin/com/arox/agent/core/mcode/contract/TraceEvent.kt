package com.arox.agent.core.mcode.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * TraceEvent（卷02 §2.7 + 卷05 §3 增补）。每次 run 的全量轨迹，可回放；新字段一律落在这里，
 * Action / Observation 的契约字段不扩（C-03）。
 *
 * 重放约束：trace 里不得出现 `wall_clock_read` / `random_seed`（I1，纯函数节点），时间取记录值（I2）。
 * `run_id / consent_id / assembly_id / capability_snapshot_version` 四者在同一 run 下必须可关联（C-06）。
 */
enum class TraceKind { phase, model_call, tool_call, observation }

/** SGC-Loop 七阶段名（只进 trace，不进 UI / 对外口径）。 */
enum class Phase { GROUND, DELIBERATE, ALIGN, EMIT, OBSERVE, REFLECT, VERDICT }

@Serializable
data class TraceMeter(
    val tokens: Int? = null,
    val tools: Int = 0,
    @SerialName("wall_ms") val wallMs: Long = 0,
)

/** RunBudget 用量（内部控制量，仅写审计，不进效率轴报告，不折钱）。 */
@Serializable
data class RunBudgetUsage(
    val steps: Int = 0,
    @SerialName("provider_calls") val providerCalls: Int = 0,
    @SerialName("context_items") val contextItems: Int = 0,
    @SerialName("wall_ms") val wallMs: Long = 0,
)

@Serializable
data class TraceAction(val tool: String, val args: JsonObject)

@Serializable
data class TraceObservation(
    val ok: Boolean,
    @SerialName("exit_code") val exitCode: Int? = null,
    @SerialName("stderr_excerpt") val stderrExcerpt: String? = null,
    @SerialName("duration_ms") val durationMs: Long = 0,
)

@Serializable
data class TraceEvent(
    @SerialName("event_id") val eventId: String,
    @SerialName("run_id") val runId: String,
    @SerialName("task_id") val taskId: String,
    val step: Int,
    val kind: TraceKind = TraceKind.phase,
    val phase: Phase? = null,
    @SerialName("assembly_id") val assemblyId: String? = null,
    @SerialName("capability_snapshot_version") val capabilitySnapshotVersion: Int? = null,
    @SerialName("slot_generation") val slotGeneration: Int? = null,
    @SerialName("protocol_version") val protocolVersion: Int? = null,
    @SerialName("consent_id") val consentId: String? = null,
    @SerialName("state_belief_id") val stateBeliefId: String? = null,
    @SerialName("goal_delta_id") val goalDeltaId: String? = null,
    @SerialName("alignment_check_id") val alignmentCheckId: String? = null,
    @SerialName("procedure_id") val procedureId: String? = null,
    val action: TraceAction? = null,
    val observation: TraceObservation? = null,
    val meter: TraceMeter = TraceMeter(),
    @SerialName("provider_usage_raw") val providerUsageRaw: JsonElement? = null,
    @SerialName("budget_usage") val budgetUsage: RunBudgetUsage? = null,
    @SerialName("recorded_at") val recordedAt: String? = null,
    // ── 1.1 / 1.2 增补字段 ─────────────────────────────────────────────────────
    @SerialName("perception_channels") val perceptionChannels: List<String> = emptyList(),
    @SerialName("reason_code") val reasonCode: String? = null,
    @SerialName("intent_consistency_hint") val intentConsistencyHint: String? = null,
    @SerialName("pruned_hash") val prunedHash: String? = null,
    val granularity: String? = null,
    @SerialName("request_fingerprint") val requestFingerprint: String? = null,
    @SerialName("idempotency_key") val idempotencyKey: String? = null,
    @SerialName("fresh_observation") val freshObservation: Boolean? = null,
    @SerialName("reflection_used") val reflectionUsed: Int? = null,
    @SerialName("stale_assembly_id") val staleAssemblyId: String? = null,
) {
    init {
        require(step >= 0) { "step must be >= 0" }
    }

    companion object {
        /** I1：序列化 trace 中不得出现这两个键（纯函数节点，重放不读墙钟、不读随机数）。 */
        const val FORBIDDEN_KEY_WALL_CLOCK: String = "wall_clock_read"
        const val FORBIDDEN_KEY_RANDOM_SEED: String = "random_seed"
    }
}

/**
 * DataEnvelope（Spec 01 §4.3）：仅数据来源标注。用途只有两个——schema 校验与轨迹回放时定位来源。
 * 不承载污点、不承载策略、不参与调用裁决（C1 之后仅剩的工程约定之一）。
 */
@Serializable
data class DataEnvelope(
    val source: String,
    val schema: String,
    @SerialName("fetched_at") val fetchedAt: Long,
    val sha256: String,
    @SerialName("source_id") val sourceId: String,
    val body: JsonElement,
) {
    init {
        require(source.isNotBlank()) { "envelope source must not be blank" }
    }
}
