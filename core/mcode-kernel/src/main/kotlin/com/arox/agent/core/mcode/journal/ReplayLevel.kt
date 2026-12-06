package com.arox.agent.core.mcode.journal

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.contract.TraceEvent
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 重放分级（卷04 §5 三级披露 / M-14）：导出的粒度由宿主按渠道显式选择，默认 [STRUCTURE]。
 *
 * - [STRUCTURE]：结构回放——只有元数据（tool 名、args 摘要、observation 引用），默认、可外发。
 * - [PARAMETERS]：参数回放——附完整 args，需显式开启且只落本地加密存储。
 * - [CONTENT]：内容回放——附完整 Observation（含 stderr 摘录），仅调试开关，不外发。
 *
 * 任何级别都只透传 `consent_id`，不导出承载同意内容的字段。
 */
@Serializable
enum class ReplayLevel {
    STRUCTURE,
    PARAMETERS,
    CONTENT,
    ;

    companion object {
        val DEFAULT: ReplayLevel = STRUCTURE
    }
}

/** 重放记录的信封：run / trace / span 关联 + journal 位置。 */
@Serializable
data class EventEnvelope(
    @SerialName("run_id") val runId: String,
    @SerialName("trace_id") val traceId: String,
    @SerialName("span_id") val spanId: String,
    @SerialName("consent_id") val consentId: String? = null,
    @SerialName("journal_seq") val journalSeq: Long,
) {
    init {
        require(runId.isNotBlank()) { "run_id must not be blank" }
        require(traceId.isNotBlank()) { "trace_id must not be blank" }
        require(spanId.isNotBlank()) { "span_id must not be blank" }
        require(journalSeq >= 0) { "journal_seq must be >= 0" }
    }
}

/**
 * 一条重放记录。`args` / `observation` 按 [ReplayLevel] 填充；`args_digest` 是 args 规范 JSON 的
 * `sha256:<hex>`；`observation_ref` 优先取回执自带的 `output_ref`，否则指向 journal 回执。
 */
@Serializable
data class ReplayRecord(
    @SerialName("event_id") val eventId: String,
    val envelope: EventEnvelope,
    val tool: String?,
    @SerialName("args_digest") val argsDigest: String?,
    val args: JsonObject? = null,
    val observation: Observation? = null,
    @SerialName("observation_ref") val observationRef: String? = null,
)

object ReplayExport {

    /** journal 中回执的引用形式：`journal://<run_id>/receipt/<receipt_id>`。 */
    fun receiptRef(runId: String, receiptId: String): String = "journal://$runId/receipt/$receiptId"

    /**
     * 把 (信封, TraceEvent) 序列投影成指定级别的重放记录。
     *
     * - STRUCTURE：tool + [ReplayRecord.argsDigest] + observationRef；
     * - PARAMETERS：另附 args（observation 仍只有引用）；
     * - CONTENT：另附完整 Observation——只从 [receipts]（按 receipt_id 索引）取，trace 内联的
     *   TraceObservation 没有 reason_code / receipt_id，不臆造成回执。
     *
     * 信封的 `run_id` 必须与事件的 `run_id` 一致，否则是装配错误而不是重放问题。
     */
    fun export(
        level: ReplayLevel,
        events: List<Pair<EventEnvelope, TraceEvent>>,
        receipts: Map<String, Observation> = emptyMap(),
    ): List<ReplayRecord> = events.map { (envelope, event) ->
        require(event.runId == envelope.runId) {
            "envelope run_id ${envelope.runId} does not match trace event ${event.eventId} (run_id ${event.runId})"
        }
        val receiptId = event.idempotencyKey
        val receipt = receiptId?.let { receipts[it] }
        ReplayRecord(
            eventId = event.eventId,
            envelope = envelope,
            tool = event.action?.tool,
            argsDigest = event.action?.args?.let { RkJson.hashRef(it) },
            args = if (level == ReplayLevel.STRUCTURE) null else event.action?.args,
            observation = if (level == ReplayLevel.CONTENT) receipt else null,
            observationRef = receipt?.outputRef ?: receiptId?.let { receiptRef(envelope.runId, it) },
        )
    }
}
