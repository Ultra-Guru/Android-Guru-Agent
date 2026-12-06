package com.arox.agent.core.mcode.stream

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.ModelResponse
import com.arox.agent.core.mcode.contract.RunUsage
import com.arox.agent.core.mcode.contract.ToolCall
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** 流累积终态：PASS 可派发；TRUNCATED / ERROR 都不可派发（A3-6）。 */
@Serializable
enum class StreamStatus { PASS, TRUNCATED, ERROR }

/**
 * 一次流式调用的累积结果（Python 参考 `StreamAccumulator.result()` 同语义）。
 *
 * - [status] = ERROR：出现协议级冲突（如 [ID_CONFLICT_PREFIX]），[errors] 带全部冲突项；
 * - TRUNCATED：[reason] 为 `NO_TERMINATION_SIGNAL`（没有任何终止信号）或
 *   `ARGUMENTS_INCOMPLETE`（终止后某个 index 的 args 不是合法 JSON，[index] 指向该 index）；
 * - PASS：[toolCalls] 按 index 升序，`arguments_complete = true`，[arguments] 为解析后的 JSON。
 *
 * usage 原样透传（INV-05 / S-23）：只有 [RunUsage.usageComplete] 与 [RunUsage.usageRaw] 可能非空，
 * 细分 token 字段一律 null，不估算、不补零。[thinkingSignaturesVerbatim] 是逐字保留的签名，不得裁剪改写。
 */
data class StreamResult(
    val status: StreamStatus,
    val reason: String?,
    val toolCalls: List<ToolCall>,
    val finishReason: String?,
    val runUsage: RunUsage,
    val thinkingSignaturePresent: Boolean,
    val thinkingSignaturesVerbatim: List<String>,
    val errors: List<String>,
    /** TRUNCATED / ERROR 相关的 index（ARGUMENTS_INCOMPLETE 的失败 index；ID_CONFLICT 的首个冲突 index）。 */
    val index: Int?,
) {
    fun truncatedFlag(): Boolean = status == StreamStatus.TRUNCATED

    /**
     * 折叠成 [ModelResponse]：PASS 透传已装配调用；TRUNCATED / ERROR 一律 `truncated = true`
     * 且 `tool_calls_assembled` 为空——截断流绝不当合法调用派发。
     * [com.arox.agent.core.mcode.contract.ModelErrorClass] 这里恒为 null：流协议错误不是 provider 错误分类，
     * provider 侧错误由网关层单独归类后写入。
     */
    fun toModelResponse(callId: String, contentBlocksRaw: JsonArray = JsonArray(emptyList())): ModelResponse =
        ModelResponse(
            callId = callId,
            contentBlocksRaw = contentBlocksRaw,
            toolCallsAssembled = if (status == StreamStatus.PASS) toolCalls else emptyList(),
            finishReason = finishReason,
            runUsage = runUsage,
            errorClass = null,
            truncated = status != StreamStatus.PASS,
            thinkingSignaturePresent = thinkingSignaturePresent,
        )

    companion object {
        const val REASON_NO_TERMINATION_SIGNAL: String = "NO_TERMINATION_SIGNAL"
        const val REASON_ARGUMENTS_INCOMPLETE: String = "ARGUMENTS_INCOMPLETE"
        const val REASON_NAME_MISSING: String = "NAME_MISSING"
        const val ID_CONFLICT_PREFIX: String = "ID_CONFLICT@"
    }
}

/**
 * 流式工具调用累积器（卷02 A2-9 限定语版参考实现的移植）。
 *
 * 三条修订：
 * 1. 累积键是流内 tool-call 序号 `index`（不是 `(message_id, index)`）；`id` 只是可选一致性校验位，迟到允许回填；
 *    同一 index 出现两个不同的非 null id → `ID_CONFLICT@<index>`，终态 ERROR。
 * 2. 终止信号不硬编码枚举：任何非 null 的 provider finish 值，或显式流结束（[close]`streamEnd = true`）。
 * 3. 字段名全部来自 [AdapterProfile]；usage 原样捕获，缺失记 null（`usage_complete = false`）。
 *
 * 非线程安全：由单个调用方（协程）顺序 feed / close / result。
 */
class StreamAccumulator(private val profile: AdapterProfile) {

    private class Buffer {
        var id: String? = null
        var name: String? = null
        val args = StringBuilder()
    }

    private val buffers = sortedMapOf<Int, Buffer>()
    private val thinking = mutableListOf<NormalizedEvent.Thinking>()
    private val errors = mutableListOf<String>()
    private var terminated = false
    private var finishValue: JsonElement? = null
    private var usageRaw: JsonObject? = null
    private var firstErrorIndex: Int? = null

    /** 喂入一个原始 chunk；按档案归一化后逐事件应用。 */
    fun feed(chunk: JsonObject) {
        for (event in profile.normalize(chunk)) apply(event)
    }

    /** 显式流结束也是终止信号（provider 未给 finish 字段时）。 */
    fun close(streamEnd: Boolean) {
        if (streamEnd) terminated = true
    }

    fun result(): StreamResult {
        val usage = RunUsage(
            usageComplete = usageRaw != null,
            usageRaw = usageRaw,
            inputTokens = null,
            outputTokens = null,
            reasoningTokens = null,
            cacheTokens = null,
            provider = profile.provider,
            modelActualId = null,
            modelVersion = null,
        )
        val finishReason = AdapterProfile.textOf(finishValue)
        val signaturePresent = thinking.any { it.signature != null }
        val signaturesVerbatim = thinking.mapNotNull { t -> t.signature?.takeIf { it.isNotEmpty() } }

        if (errors.isNotEmpty()) {
            return StreamResult(
                status = StreamStatus.ERROR, reason = null, toolCalls = emptyList(),
                finishReason = finishReason, runUsage = usage,
                thinkingSignaturePresent = signaturePresent, thinkingSignaturesVerbatim = signaturesVerbatim,
                errors = errors.toList(), index = firstErrorIndex,
            )
        }
        if (!terminated) {
            return StreamResult(
                status = StreamStatus.TRUNCATED, reason = StreamResult.REASON_NO_TERMINATION_SIGNAL, toolCalls = emptyList(),
                finishReason = finishReason, runUsage = usage,
                thinkingSignaturePresent = signaturePresent, thinkingSignaturesVerbatim = signaturesVerbatim,
                errors = emptyList(), index = null,
            )
        }
        val calls = mutableListOf<ToolCall>()
        for (i in buffers.keys) {            // 按 index 定序，不按到达顺序
            val b = buffers.getValue(i)
            // SerializationException 本身就是 IllegalArgumentException 的子类，一个 catch 覆盖两者。
            val parsed: JsonElement = try {
                RkJson.strict.parseToJsonElement(b.args.toString())
            } catch (e: IllegalArgumentException) {
                return truncated(StreamResult.REASON_ARGUMENTS_INCOMPLETE, i, finishReason, usage, signaturePresent, signaturesVerbatim)
            }
            // ToolCall.name 在契约里不可空：从未收到 name（没有 block_start / 带 name 的首片）说明流本身不完整。
            val name = b.name
                ?: return truncated(StreamResult.REASON_NAME_MISSING, i, finishReason, usage, signaturePresent, signaturesVerbatim)
            calls += ToolCall(index = i, id = b.id, name = name, argumentsComplete = true, arguments = parsed)
        }
        return StreamResult(
            status = StreamStatus.PASS, reason = null, toolCalls = calls,
            finishReason = finishReason, runUsage = usage,
            thinkingSignaturePresent = signaturePresent, thinkingSignaturesVerbatim = signaturesVerbatim,
            errors = emptyList(), index = null,
        )
    }

    private fun truncated(
        reason: String,
        index: Int,
        finishReason: String?,
        usage: RunUsage,
        signaturePresent: Boolean,
        signaturesVerbatim: List<String>,
    ) = StreamResult(
        status = StreamStatus.TRUNCATED, reason = reason, toolCalls = emptyList(),
        finishReason = finishReason, runUsage = usage,
        thinkingSignaturePresent = signaturePresent, thinkingSignaturesVerbatim = signaturesVerbatim,
        errors = emptyList(), index = index,
    )

    private fun apply(event: NormalizedEvent) {
        when (event) {
            is NormalizedEvent.Delta -> {
                val b = buffers.getOrPut(event.index) { Buffer() }
                val id = event.id
                if (id != null) {
                    val existing = b.id
                    if (existing == null) {
                        b.id = id                  // id 迟到回填
                    } else if (existing != id) {
                        conflict(event.index)
                    }
                }
                if (!event.name.isNullOrEmpty() && b.name == null) b.name = event.name   // name 只设一次（空串不算）
                b.args.append(event.piece)
            }
            is NormalizedEvent.BlockStart -> {
                val b = buffers.getOrPut(event.index) { Buffer() }
                event.id?.let { b.id = it }
                event.name?.let { b.name = it }
            }
            is NormalizedEvent.Finish -> {
                terminated = true
                finishValue = event.value
            }
            NormalizedEvent.End -> terminated = true
            is NormalizedEvent.Usage -> usageRaw = event.raw as? JsonObject   // 原样，不解析细分字段
            is NormalizedEvent.Thinking -> thinking += event
        }
    }

    private fun conflict(index: Int) {
        errors += StreamResult.ID_CONFLICT_PREFIX + index
        if (firstErrorIndex == null) firstErrorIndex = index
    }
}
