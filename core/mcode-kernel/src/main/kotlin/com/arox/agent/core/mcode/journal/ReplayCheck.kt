package com.arox.agent.core.mcode.journal

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.ModelCallRecord
import com.arox.agent.core.mcode.contract.ResumeBundle
import com.arox.agent.core.mcode.contract.TraceEvent
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * ReplayCheck —— 卷04 A4-6 / A4-7「重放六不变量」的机器校验（Python `replay_check.py` 的 Q-07 移植）。
 *
 * 权威源只有 TaskJournal + 全量 trace + pruned_hash；[ModelCallRecord] / [ReplayToolRecord] 是重放缓存，
 * 命中即注入结果，绝不重问模型、绝不重发副作用。重放 != 重做；真重做必须新 run_id（M-24）。
 */

/** 重放校验所见的 trace 事件投影（只保留校验需要的键；`wall_clock_read` / `random_seed` 是 I1 禁止键）。 */
@Serializable
data class ReplayTraceEvent(
    @SerialName("event_id") val eventId: String,
    val kind: String,
    val step: Int,
    @SerialName("request_fingerprint") val requestFingerprint: String? = null,
    @SerialName("idempotency_key") val idempotencyKey: String? = null,
    @SerialName("recorded_at") val recordedAt: String,
    @SerialName("fresh_observation") val freshObservation: Boolean? = null,
    @SerialName("reflection_used") val reflectionUsed: Int? = null,
    @SerialName("wall_clock_read") val wallClockRead: Boolean? = null,
    @SerialName("random_seed") val randomSeed: String? = null,
) {
    init {
        require(step >= 0) { "step must be >= 0" }
    }

    companion object {
        const val KIND_PHASE = "phase"
        const val KIND_MODEL_CALL = "model_call"
        const val KIND_TOOL_CALL = "tool_call"
        const val KIND_OBSERVATION = "observation"

        /** 从全量 [TraceEvent] 投影；I1 禁止键在 TraceEvent 契约中不存在，恒为 null。 */
        fun from(event: TraceEvent): ReplayTraceEvent = ReplayTraceEvent(
            eventId = event.eventId,
            kind = event.kind.name,
            step = event.step,
            requestFingerprint = event.requestFingerprint,
            idempotencyKey = event.idempotencyKey,
            recordedAt = event.recordedAt ?: "",
            freshObservation = event.freshObservation,
            reflectionUsed = event.reflectionUsed,
            wallClockRead = null,
            randomSeed = null,
        )
    }
}

/** 工具结果缓存记录（`ToolResultRecord` 的重放投影）：`idempotency_key = (run_id, node, attempt)`。 */
@Serializable
data class ReplayToolRecord(
    @SerialName("idempotency_key") val idempotencyKey: String,
    @SerialName("receipt_id") val receiptId: String,
    val ok: Boolean,
)

/** 重放期间「本应新发起」的调用次数，合法重放必须全为 0。 */
data class ReplayCounters(val newModelCalls: Int, val newSideEffects: Int)

data class ReplayCheckResult(val id: String, val ok: Boolean)

data class ReplayReport(
    val checks: List<ReplayCheckResult>,
    val allPass: Boolean,
    val counters: ReplayCounters,
    val computedPrunedHash: String,
)

object ReplayCheck {
    const val I1_PURE_NODES = "I1_pure_nodes"
    const val I2_LOGICAL_TIME_FROM_RECORDS = "I2_logical_time_from_records"
    const val I3_MODEL_FINGERPRINT_CACHED = "I3_model_fingerprint_cached"
    const val I4_TOOL_IDEMPOTENCY_CACHED = "I4_tool_idempotency_cached"
    const val I5_NO_DEVICE_REDUMP = "I5_no_device_redump"
    const val I6_PRUNED_HASH_BOUNDARY = "I6_pruned_hash_boundary"
    const val RECEIPT_ID_UNIQUE = "receipt_id_unique"
    const val MODEL_RECORD_COUNT_MATCHES_CALLS = "model_record_count_matches_calls"
    const val TOOL_RECORD_COUNT_MATCHES_CALLS = "tool_record_count_matches_calls"
    const val USAGE_NULL_POLICY = "usage_null_policy"
    const val REFLECTION_USED_PRESERVED = "reflection_used_preserved"
    const val REPLAY_IS_NOT_REDO = "replay_is_not_redo"

    /** 全部 12 项检查 id（固定顺序）。 */
    val CHECK_IDS: List<String> = listOf(
        I1_PURE_NODES,
        I2_LOGICAL_TIME_FROM_RECORDS,
        I3_MODEL_FINGERPRINT_CACHED,
        I4_TOOL_IDEMPOTENCY_CACHED,
        I5_NO_DEVICE_REDUMP,
        I6_PRUNED_HASH_BOUNDARY,
        RECEIPT_ID_UNIQUE,
        MODEL_RECORD_COUNT_MATCHES_CALLS,
        TOOL_RECORD_COUNT_MATCHES_CALLS,
        USAGE_NULL_POLICY,
        REFLECTION_USED_PRESERVED,
        REPLAY_IS_NOT_REDO,
    )

    /**
     * trace 的规范哈希（`sha256:<hex>`）：strict 编码（键集固定、null 显式）→ 键排序规范形 → sha256。
     * 与 Python 的差异只在键序（Python 按字典插入序），同一逻辑事件在两侧各自稳定；
     * 续跑场景只需保证「同一模块内 bundle.pruned_hash 与本函数同源」。
     */
    fun canonicalHash(trace: List<ReplayTraceEvent>): String =
        RkJson.hashRef(RkJson.canonical(RkJson.strict.encodeToJsonElement(ListSerializer(ReplayTraceEvent.serializer()), trace)))

    fun traceHashMatches(trace: List<ReplayTraceEvent>, expected: String): Boolean =
        canonicalHash(trace) == expected

    /**
     * 重放只读：命中缓存即返回，统计「本应新发起」的调用次数（I3 / I4），必须全为 0。
     * 缺 `request_fingerprint` / `idempotency_key` 的事件视为未命中。
     */
    fun replay(
        trace: List<ReplayTraceEvent>,
        modelRecords: List<ModelCallRecord>,
        toolRecords: List<ReplayToolRecord>,
    ): ReplayCounters {
        val modelCache = modelRecords.mapTo(HashSet()) { it.requestFingerprint }
        val toolCache = toolRecords.mapTo(HashSet()) { it.idempotencyKey }
        var newModelCalls = 0
        var newSideEffects = 0
        for (event in trace) {
            if (event.kind == ReplayTraceEvent.KIND_MODEL_CALL && event.requestFingerprint !in modelCache) {
                newModelCalls += 1
            } else if (event.kind == ReplayTraceEvent.KIND_TOOL_CALL && event.idempotencyKey !in toolCache) {
                newSideEffects += 1
            }
        }
        return ReplayCounters(newModelCalls = newModelCalls, newSideEffects = newSideEffects)
    }

    /** 12 项检查：六不变量 I1–I6 + 回执唯一 + 记录数对齐 + usage null 策略 + reflection 保持 + 重放非重做。 */
    fun check(
        bundle: ResumeBundle,
        trace: List<ReplayTraceEvent>,
        modelRecords: List<ModelCallRecord>,
        toolRecords: List<ReplayToolRecord>,
    ): ReplayReport {
        val counters = replay(trace, modelRecords, toolRecords)
        val computedHash = canonicalHash(trace)
        val modelCallEvents = trace.count { it.kind == ReplayTraceEvent.KIND_MODEL_CALL }
        val toolCallEvents = trace.count { it.kind == ReplayTraceEvent.KIND_TOOL_CALL }
        val receipts = bundle.receiptIdsCommitted
        val checks = listOf(
            // I1：SGC-Loop 节点是纯函数——不读墙钟、不读随机数。
            ReplayCheckResult(I1_PURE_NODES, trace.all { it.wallClockRead != true && it.randomSeed == null }),
            // I2：时间来自记录，重放取记录值。
            ReplayCheckResult(I2_LOGICAL_TIME_FROM_RECORDS, trace.all { it.recordedAt.isNotBlank() }),
            // I3：模型请求指纹 + 响应原文已落盘，命中即返回缓存。
            ReplayCheckResult(I3_MODEL_FINGERPRINT_CACHED, counters.newModelCalls == 0),
            // I4：工具结果按 idempotency_key 缓存，派发前查重。
            ReplayCheckResult(I4_TOOL_IDEMPOTENCY_CACHED, counters.newSideEffects == 0),
            // I5：设备观测不重新 dump，只有新的 Ground 超步才允许新鲜观测。
            ReplayCheckResult(I5_NO_DEVICE_REDUMP, trace.all { it.freshObservation != true }),
            // I6：pruned_hash 是压缩边界承诺，重放到边界校验哈希而不是重建被裁剪内容。
            ReplayCheckResult(I6_PRUNED_HASH_BOUNDARY, computedHash == bundle.authoritativeSources.prunedHash),
            ReplayCheckResult(RECEIPT_ID_UNIQUE, receipts.size == receipts.toSet().size),
            ReplayCheckResult(MODEL_RECORD_COUNT_MATCHES_CALLS, modelRecords.size == modelCallEvents),
            ReplayCheckResult(TOOL_RECORD_COUNT_MATCHES_CALLS, toolRecords.size == toolCallEvents),
            // INV-05 / S-23：usage 缺失记 null 且 usage_complete=false，不估算不补零。
            ReplayCheckResult(USAGE_NULL_POLICY, modelRecords.all { it.runUsage.obeysNullPolicy() }),
            // S-21：reflection_used 续跑不重置、重放不回退。
            ReplayCheckResult(
                REFLECTION_USED_PRESERVED,
                bundle.reflectionUsed == (trace.lastOrNull()?.reflectionUsed ?: bundle.reflectionUsed),
            ),
            // M-24：重放不等于重做，已记录的外部副作用永不重新执行。
            ReplayCheckResult(REPLAY_IS_NOT_REDO, counters.newSideEffects == 0),
        )
        return ReplayReport(checks = checks, allPass = checks.all { it.ok }, counters = counters, computedPrunedHash = computedHash)
    }
}
