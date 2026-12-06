package com.arox.agent.core.mcode.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * ModelCallContract 三 schema 之一 / 之二（卷02 A2-9，RK-Spec 1.2.1 限定语版）。
 *
 * 字段名与 `rk/schemas/model_request.schema.json` / `model_response.schema.json` 逐字一致，
 * 用 [com.arox.agent.core.mcode.RkJson.strict] 编解码（多一个键即抛）。
 * 本文件不硬编码任何 provider 字段名：provider 差异全部经 [com.arox.agent.core.mcode.stream.AdapterProfile] 映射。
 */

/** 框架自身调用与主调用分列（N-13 / A2-17：一次网关调用一条记录，purpose 不混算）。 */
@Serializable
enum class Purpose {
    PRIMARY,
    REPAIR,
    COMPACT,
    SUMMARIZE,
    SUBAGENT,
    VERIFY_EXPLAIN,
}

/** strict 只能协商，不自建约束解码器（ADR-47 第 4 条）。 */
@Serializable
enum class StrictSchema {
    @SerialName("negotiated") NEGOTIATED,
    @SerialName("off") OFF,
}

/** provider 侧错误分类（原样保留，不归一成金额或重试次数）。 */
@Serializable
enum class ModelErrorClass {
    RATE_LIMIT,
    SERVER_ERROR,
    TIMEOUT,
    CONTENT_FILTER,
    CONTEXT_OVERFLOW,
}

/**
 * provider 原始 usage（INV-05）。全字段 nullable：缺失记 `null` 且 [usageComplete]=false，
 * 不估算、不补零、不折算成钱。 [usageRaw] 是 provider 原文，只透传不解释。
 */
@Serializable
data class RunUsage(
    @SerialName("usage_complete") val usageComplete: Boolean,
    @SerialName("usage_raw") val usageRaw: JsonObject? = null,
    @SerialName("input_tokens") val inputTokens: Int? = null,
    @SerialName("output_tokens") val outputTokens: Int? = null,
    @SerialName("reasoning_tokens") val reasoningTokens: Int? = null,
    @SerialName("cache_tokens") val cacheTokens: Int? = null,
    val provider: String? = null,
    @SerialName("model_actual_id") val modelActualId: String? = null,
    @SerialName("model_version") val modelVersion: String? = null,
) {
    /** provider 未给 usage 时的唯一合法形态（Python 夹具 `NULL_USAGE` 同形）。 */
    companion object {
        val NOT_PROVIDED = RunUsage(usageComplete = false)
    }

    /** S-23：usage 缺失时所有细分字段必须为 null，且 raw 为 null。 */
    fun obeysNullPolicy(): Boolean {
        if (usageComplete) return usageRaw != null
        return usageRaw == null && inputTokens == null && outputTokens == null &&
            reasoningTokens == null && cacheTokens == null
    }
}

/** 一次模型调用的请求布局（`mcc@1`）。内核只传引用，不把 Observation 拼成自由文本。 */
@Serializable
data class ModelLayout(
    /** schema 声明为 string（非 required）；默认指向本契约的系统约束引用。 */
    @SerialName("system_constraints_ref") val systemConstraintsRef: String = "rk://constraints/mcc@1",
    @SerialName("assembly_ref") val assemblyRef: String,
    @SerialName("plan_epoch") val planEpoch: Int,
    @SerialName("ground_snapshot_ref") val groundSnapshotRef: String,
    @SerialName("cognitive_context_ref") val cognitiveContextRef: String? = null,
    @SerialName("plan_delta_schema_ref") val planDeltaSchemaRef: String,
    @SerialName("data_envelopes") val dataEnvelopes: List<String> = emptyList(),
)

/** 请求参数指纹：影响输出的参数只记录，不解释。 temperature / top_p 可为数字、字符串（如 fixed_by_run）或 null。 */
@Serializable
data class ParamsFingerprint(
    val temperature: JsonElement? = null,
    @SerialName("top_p") val topP: JsonElement? = null,
    @SerialName("seed_effective") val seedEffective: Boolean = false,
    @SerialName("tools_hash") val toolsHash: String,
)

@Serializable
data class ResponseContract(
    @SerialName("strict_schema") val strictSchema: StrictSchema,
    val streaming: Boolean,
    @SerialName("thinking_signature_passthrough") val thinkingSignaturePassthrough: Boolean = true,
) {
    init {
        require(thinkingSignaturePassthrough) {
            "thinking_signature_passthrough is a const true in mcc@1 (A2-9 hard clause 1)"
        }
    }
}

@Serializable
data class ModelRequest(
    @SerialName("contract_version") val contractVersion: String = CONTRACT_VERSION,
    @SerialName("call_id") val callId: String,
    @SerialName("run_id") val runId: String,
    val step: Int,
    val purpose: Purpose,
    val provider: String? = null,
    @SerialName("model_actual_id") val modelActualId: String? = null,
    val layout: ModelLayout,
    @SerialName("params_fingerprint") val paramsFingerprint: ParamsFingerprint,
    @SerialName("response_contract") val responseContract: ResponseContract,
) {
    init {
        require(contractVersion == CONTRACT_VERSION) { "ModelRequest.contract_version must be mcc@1" }
        require(step >= 0) { "step must be >= 0" }
    }

    companion object {
        const val CONTRACT_VERSION: String = "mcc@1"
    }
}

/** 流式累积完成后的单次工具调用；[arguments] 为解析后的 JSON（schema 允许 string 或 object）。 */
@Serializable
data class ToolCall(
    val index: Int,
    val id: String? = null,
    val name: String,
    @SerialName("arguments_complete") val argumentsComplete: Boolean,
    val arguments: JsonElement,
) {
    init {
        require(index >= 0) { "index must be >= 0" }
    }
}

@Serializable
data class ModelResponse(
    @SerialName("call_id") val callId: String,
    @SerialName("content_blocks_raw") val contentBlocksRaw: JsonArray = JsonArray(emptyList()),
    @SerialName("tool_calls_assembled") val toolCallsAssembled: List<ToolCall>,
    @SerialName("finish_reason") val finishReason: String? = null,
    @SerialName("run_usage") val runUsage: RunUsage,
    @SerialName("error_class") val errorClass: ModelErrorClass? = null,
    val truncated: Boolean,
    @SerialName("thinking_signature_present") val thinkingSignaturePresent: Boolean = false,
) {
    /** 截断流绝不当合法调用派发（A3-6）：truncated 为真时必须没有已装配调用。 */
    fun dispatchable(): Boolean = !truncated && errorClass == null
}
