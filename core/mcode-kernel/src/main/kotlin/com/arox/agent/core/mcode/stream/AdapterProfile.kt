package com.arox.agent.core.mcode.stream

import com.arox.agent.core.mcode.RkJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Provider 流式 chunk → 内核规范事件的适配档案（卷02 A2-9 限定语版）。
 *
 * 纪律：内核**永远不**硬编码 `choices / delta / function / arguments` 之类的 provider 字段名——
 * 字段名只来自本档案；内核只消费 [NormalizedEvent]。`delta_root` 等路径元素是字符串，
 * 数字字符串（如 `"0"`）在遇到 JSON 数组时解释为下标；`fromJson` 同时接受 JSON 里的整数元素。
 *
 * 终止信号不与任何枚举值比较：provider 原生 finish 字段的任何非 null 值，或显式流结束
 * （`message_stop` / [StreamAccumulator.close]`streamEnd = true`）都是终止信号。
 *
 * 这是契约一致性适配器，不是提示注入检测器（C1）。
 */
@Serializable
enum class ProfileKind { delta_array, content_blocks }

@Serializable
data class AdapterProfile(
    val kind: ProfileKind,
    val provider: String,
    /** delta_array：tool_calls 数组所在路径，如 `["choices","0","delta","tool_calls"]`。 */
    @SerialName("delta_root") val deltaRoot: List<String> = emptyList(),
    @SerialName("index_field") val indexField: String = "index",
    @SerialName("id_field") val idField: String = "id",
    /** 单个 tool_call 元素内的字段路径。 */
    @SerialName("name_path") val namePath: List<String> = emptyList(),
    @SerialName("args_path") val argsPath: List<String> = emptyList(),
    @SerialName("finish_path") val finishPath: List<String> = emptyList(),
    @SerialName("usage_path") val usagePath: List<String> = emptyList(),
    @SerialName("thinking_path") val thinkingPath: List<String> = emptyList(),
) {
    companion object {
        /** OpenAI 风格 delta 数组流的预设（字段名只在这里出现一次）。 */
        fun openAiLike(): AdapterProfile = AdapterProfile(
            kind = ProfileKind.delta_array,
            provider = "openai_like",
            deltaRoot = listOf("choices", "0", "delta", "tool_calls"),
            indexField = "index",
            idField = "id",
            namePath = listOf("function", "name"),
            argsPath = listOf("function", "arguments"),
            finishPath = listOf("choices", "0", "finish_reason"),
            usagePath = listOf("usage"),
            thinkingPath = listOf("choices", "0", "delta", "thinking"),
        )

        /** Anthropic 风格 content block 事件流预设（事件类型词表见 [normalize]）。 */
        fun anthropicLike(): AdapterProfile = AdapterProfile(
            kind = ProfileKind.content_blocks,
            provider = "anthropic",
        )

        /**
         * 从档案 JSON 对象读取。路径元素既接受字符串也接受 JSON 整数（`["choices", 0, ...]`），
         * 统一存成字符串；`index_field` / `id_field` 缺省回退到 `index` / `id`。
         * `kind` / `provider` 缺失即抛 [IllegalArgumentException]（档案是装配期输入，必须显式）。
         */
        fun fromJson(obj: JsonObject): AdapterProfile {
            val kindRaw = obj.stringOrNull("kind")
                ?: throw IllegalArgumentException("AdapterProfile.kind is required")
            val kind = parseKind(kindRaw)
            val provider = obj.stringOrNull("provider")
                ?: throw IllegalArgumentException("AdapterProfile.provider is required")
            return AdapterProfile(
                kind = kind,
                provider = provider,
                deltaRoot = readPath(obj, "delta_root"),
                indexField = obj.stringOrNull("index_field") ?: "index",
                idField = obj.stringOrNull("id_field") ?: "id",
                namePath = readPath(obj, "name_path"),
                argsPath = readPath(obj, "args_path"),
                finishPath = readPath(obj, "finish_path"),
                usagePath = readPath(obj, "usage_path"),
                thinkingPath = readPath(obj, "thinking_path"),
            )
        }

        private fun parseKind(raw: String): ProfileKind {
            val normalized = raw.trim().lowercase().replace('-', '_')
            return ProfileKind.values().firstOrNull { it.name == normalized }
                ?: throw IllegalArgumentException("unknown AdapterProfile.kind '$raw'")
        }

        private fun JsonObject.stringOrNull(key: String): String? {
            val el = this[key] ?: return null
            if (el is JsonNull) return null
            return (el as? JsonPrimitive)?.content
        }

        private fun readPath(obj: JsonObject, key: String): List<String> {
            val arr = obj[key] as? JsonArray ?: return emptyList()
            return arr.mapNotNull { el -> pathElement(el) }
        }

        /** 字符串原样；JSON 整数取其整数字面量（`0` → `"0"`）；其它数字保留原始字面量（`1.0` → `"1.0"`，不会命中数组下标）。 */
        private fun pathElement(el: JsonElement): String? {
            if (el !is JsonPrimitive || el is JsonNull) return null
            if (el.isString) return el.content
            return el.intOrNull?.toString() ?: el.content
        }

        /** 路径元素转下标：JSON 整数或整数字符串；其它形态视为缺失（跳过该元素）。 */
        internal fun indexOf(el: JsonElement?): Int? {
            if (el !is JsonPrimitive || el is JsonNull) return null
            return el.intOrNull
        }

        /** 任意 JSON 值的文本形态：字符串取内容，其它取规范编码（供拼接 / finish_reason 记录）。 */
        internal fun textOf(el: JsonElement?): String? = when (el) {
            null -> null
            is JsonPrimitive -> el.content
            else -> RkJson.encode(el)
        }

        /** 仅字符串 / 数字原子的文本；对象 / 数组 / null 视为缺失。 */
        internal fun scalarTextOf(el: JsonElement?): String? {
            if (el !is JsonPrimitive || el is JsonNull) return null
            return el.content
        }
    }

    /**
     * 把一个 provider chunk 映射成零到多个规范事件。
     *
     * content_blocks 词表（Anthropic SSE 事件名，属于协议常量而非模型可控字段）：
     * `content_block_start(tool_use)` → [NormalizedEvent.BlockStart]；`content_block_start(thinking)` →
     * [NormalizedEvent.Thinking]；`content_block_delta(input_json_delta)` → [NormalizedEvent.Delta]；
     * `content_block_delta(thinking_delta)` → [NormalizedEvent.Thinking]；`content_block_stop` 无事件；
     * `message_delta.stop_reason` → [NormalizedEvent.Finish]，`message_delta.usage` → [NormalizedEvent.Usage]；
     * `message_stop` → [NormalizedEvent.End]。
     */
    fun normalize(chunk: JsonObject): List<NormalizedEvent> {
        val out = mutableListOf<NormalizedEvent>()
        when (kind) {
            ProfileKind.delta_array -> normalizeDeltaArray(chunk, out)
            ProfileKind.content_blocks -> normalizeContentBlocks(chunk, out)
        }
        return out
    }

    private fun normalizeDeltaArray(chunk: JsonObject, out: MutableList<NormalizedEvent>) {
        val items = chunk.atPath(deltaRoot) as? JsonArray ?: JsonArray(emptyList())
        for (el in items) {
            val item = el as? JsonObject ?: continue
            val index = indexOf(item[indexField]) ?: continue
            out += NormalizedEvent.Delta(
                index = index,
                id = scalarTextOf(item[idField]),
                name = textOf(item.atPath(namePath)),
                piece = textOf(item.atPath(argsPath)) ?: "",
            )
        }
        chunk.atPath(finishPath)?.let { out += NormalizedEvent.Finish(it) }
        chunk.atPath(usagePath)?.let { out += NormalizedEvent.Usage(it) }
        chunk.atPath(thinkingPath)?.let { thinking ->
            val (signature, text) = when (thinking) {
                is JsonObject -> scalarTextOf(thinking["signature"]) to (scalarTextOf(thinking["text"]) ?: "")
                else -> null to (textOf(thinking) ?: "")
            }
            out += NormalizedEvent.Thinking(signature = signature, text = text)
        }
    }

    private fun normalizeContentBlocks(chunk: JsonObject, out: MutableList<NormalizedEvent>) {
        val index = indexOf(chunk["index"])
        when (scalarTextOf(chunk["type"])) {
            "content_block_start" -> {
                val block = chunk["content_block"] as? JsonObject ?: JsonObject(emptyMap())
                when (scalarTextOf(block["type"])) {
                    "tool_use" -> index?.let {
                        out += NormalizedEvent.BlockStart(it, scalarTextOf(block["id"]), scalarTextOf(block["name"]))
                    }
                    "thinking" -> out += NormalizedEvent.Thinking(
                        signature = scalarTextOf(block["signature"]),
                        text = scalarTextOf(block["thinking"]) ?: "",
                    )
                }
            }
            "content_block_delta" -> {
                val delta = chunk["delta"] as? JsonObject ?: JsonObject(emptyMap())
                when (scalarTextOf(delta["type"])) {
                    "input_json_delta" -> index?.let {
                        out += NormalizedEvent.Delta(
                            index = it,
                            id = null,
                            name = null,
                            piece = scalarTextOf(delta["partial_json"]) ?: "",
                        )
                    }
                    "thinking_delta" -> out += NormalizedEvent.Thinking(
                        signature = null,
                        text = scalarTextOf(delta["thinking"]) ?: "",
                    )
                }
            }
            "content_block_stop" -> Unit
            "message_delta" -> {
                val delta = chunk["delta"] as? JsonObject
                delta?.get("stop_reason")?.takeUnless { it is JsonNull }?.let { out += NormalizedEvent.Finish(it) }
                chunk["usage"]?.takeUnless { it is JsonNull }?.let { out += NormalizedEvent.Usage(it) }
            }
            "message_stop" -> out += NormalizedEvent.End
        }
    }
}

/**
 * 内核规范流事件。索引以流内 tool-call 序号为主键（A2-9 修订 1）；id 可选，允许迟到回填。
 * [Finish.value] 不与任何枚举值比较——非 null 即终止信号。
 */
sealed interface NormalizedEvent {
    data class Delta(val index: Int, val id: String?, val name: String?, val piece: String) : NormalizedEvent
    data class BlockStart(val index: Int, val id: String?, val name: String?) : NormalizedEvent
    data class Finish(val value: JsonElement?) : NormalizedEvent
    data object End : NormalizedEvent
    data class Usage(val raw: JsonElement) : NormalizedEvent
    data class Thinking(val signature: String?, val text: String) : NormalizedEvent
}

/**
 * 按路径逐层取值（Python 参考 `get_path` 同语义）：遇数组且元素为整数（或整数字符串）按下标，
 * 遇对象按键名；任一层缺失、越界或取到 JSON null 都返回 null。
 */
internal fun JsonElement?.atPath(path: List<String>): JsonElement? {
    var cur: JsonElement? = this
    for (step in path) {
        val node = cur ?: return null
        cur = when (node) {
            is JsonArray -> step.toIntOrNull()?.let { i -> if (i in node.indices) node[i] else null }
            is JsonObject -> node[step]
            else -> null
        }
    }
    return cur?.takeUnless { it is JsonNull }
}
