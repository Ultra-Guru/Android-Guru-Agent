package com.arox.agent.core.mcode.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * ModelCallRecord（卷02 A2-17）。一次 ModelGateway 调用 = 一条记录；
 * 框架自身调用（重采样 / 压缩摘要 / 终态解释 / 子 agent 汇总）各自独立成记录并以 [purpose] 分列。
 * 重放命中 [requestFingerprint] 即返回缓存——绝不重问模型（A4-7 不变量 3）。
 */
@Serializable
data class ModelCallRecord(
    @SerialName("record_id") val recordId: String,
    @SerialName("call_id") val callId: String,
    @SerialName("run_id") val runId: String,
    val step: Int,
    val purpose: Purpose,
    /** schema 声明为 string（非 required）；Kotlin 侧必填，避免 explicitNulls 写出 null 违反 schema。 */
    val provider: String,
    @SerialName("model_actual_id") val modelActualId: String? = null,
    @SerialName("model_version") val modelVersion: String? = null,
    @SerialName("request_fingerprint") val requestFingerprint: String,
    @SerialName("response_raw_ref") val responseRawRef: String,
    @SerialName("content_blocks_pairing") val contentBlocksPairing: String = PAIRING_PRESERVED,
    @SerialName("thinking_signature_present") val thinkingSignaturePresent: Boolean,
    @SerialName("finish_reason") val finishReason: String? = null,
    @SerialName("run_usage") val runUsage: RunUsage,
    @SerialName("latency_ms") val latencyMs: Long,
    @SerialName("error_class") val errorClass: ModelErrorClass? = null,
    @SerialName("repair_attempt") val repairAttempt: Int = 0,
    @SerialName("pruned_hash") val prunedHash: String? = null,
) {
    init {
        require(contentBlocksPairing == PAIRING_PRESERVED) { "content_blocks_pairing is const 'preserved' (A2-17)" }
        require(step >= 0 && latencyMs >= 0 && repairAttempt >= 0) { "step / latency_ms / repair_attempt must be >= 0" }
    }

    companion object {
        const val PAIRING_PRESERVED: String = "preserved"
    }
}
