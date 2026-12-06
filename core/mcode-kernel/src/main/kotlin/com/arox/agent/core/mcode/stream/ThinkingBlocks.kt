package com.arox.agent.core.mcode.stream

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Anthropic thinking 签名附款的自检结果（卷02 A2-9）。
 * 四项全真才算「签名字节级原样 + 配对完整」；任一为假都不得把这份历史回放给模型。
 */
data class AnthropicChecks(
    /** 所有 thinking 块的签名都逐字节等于 expected_signature（且至少有一块 thinking）。 */
    val signatureByteIdentical: Boolean,
    /** 被丢弃的 thinking 块的签名从未被改写（丢弃前 == expected）。 */
    val signatureNeverModified: Boolean,
    /** 压缩恰好整段丢弃了一个 thinking 块，且保留列表里不再残留 thinking。 */
    val wholeBlockDropped: Boolean,
    /** tool_use id 与 tool_result.tool_use_id 一一配对，且 tool_use id 不重复。 */
    val toolUseResultPairing: Boolean,
    /** 被丢弃块的签名原文（无丢弃则 null）。 */
    val droppedSignature: String?,
) {
    fun allOk(): Boolean =
        signatureByteIdentical && signatureNeverModified && wholeBlockDropped && toolUseResultPairing
}

/**
 * thinking 块的丢弃与核验（Python 参考 `drop_thinking_blocks` / `verify_anthropic` 的移植）。
 *
 * 唯一允许的压缩方式是**整段丢弃**：不得裁剪 thinking 文本、不得改写后重用签名、不得只删签名保留文本。
 * 这是协议一致性检查，不是安全检测器（C1）。
 */
object ThinkingBlocks {

    const val TYPE_KEY: String = "type"
    const val TYPE_THINKING: String = "thinking"
    const val TYPE_TOOL_USE: String = "tool_use"

    /** 把历史块拆成 (kept, dropped)：dropped 恰好是全部 `type == "thinking"` 的块，原样保留内容。 */
    fun dropThinkingBlocks(blocks: JsonArray): Pair<JsonArray, JsonArray> {
        val kept = mutableListOf<JsonElement>()
        val dropped = mutableListOf<JsonElement>()
        for (block in blocks) {
            if (block.typeName() == TYPE_THINKING) dropped += block else kept += block
        }
        return JsonArray(kept) to JsonArray(dropped)
    }

    /**
     * 核验一份含 thinking 的历史。[payload] 形状（与夹具 `anthropic_blocks` 一致）：
     * `blocks: [{type: thinking|tool_use, ...}]`、`tool_results: [{tool_use_id}]`、`expected_signature`。
     * 缺少 `blocks` / `tool_results` / `expected_signature` 即抛 [IllegalArgumentException]（输入是契约夹具形态）。
     */
    fun verifyAnthropic(payload: JsonObject): AnthropicChecks {
        val blocks = payload["blocks"] as? JsonArray
            ?: throw IllegalArgumentException("verifyAnthropic: payload.blocks must be a JSON array")
        val results = payload["tool_results"] as? JsonArray
            ?: throw IllegalArgumentException("verifyAnthropic: payload.tool_results must be a JSON array")
        val expected = payload.stringOrNull("expected_signature")
            ?: throw IllegalArgumentException("verifyAnthropic: payload.expected_signature is required")

        // 缺签名的 thinking 块保留为 null，与参考实现一致：任何一块签名缺失都不算「字节级相同」。
        val signatures = blocks.filter { it.typeName() == TYPE_THINKING }.map { it.stringOrNull("signature") }
        val useIds = blocks.filter { it.typeName() == TYPE_TOOL_USE }.mapNotNull { it.stringOrNull("id") }
        val resultIds = results.mapNotNull { it.stringOrNull("tool_use_id") }
        val (kept, dropped) = dropThinkingBlocks(blocks)

        return AnthropicChecks(
            // 至少一块 thinking，且每块签名都非空且等于 expected（null 签名不能算「字节级相同」）。
            signatureByteIdentical = signatures.isNotEmpty() && signatures.all { it != null && it == expected },
            signatureNeverModified = dropped.all { it.stringOrNull("signature") == expected },
            wholeBlockDropped = dropped.size == 1 && kept.none { it.typeName() == TYPE_THINKING },
            toolUseResultPairing = useIds.sorted() == resultIds.sorted() && useIds.toSet().size == useIds.size,
            droppedSignature = dropped.firstOrNull()?.stringOrNull("signature"),
        )
    }

    private fun JsonElement.typeName(): String? = (this as? JsonObject)?.stringOrNull(TYPE_KEY)

    private fun JsonElement.stringOrNull(key: String): String? {
        val v = (this as? JsonObject)?.get(key) ?: return null
        if (v is JsonNull) return null
        return (v as? JsonPrimitive)?.content
    }
}
