package com.arox.agent.core.mcode

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * RK-Spec 内核的 JSON 纪律。
 *
 * - [strict]：契约对象一律用它编解码。`ignoreUnknownKeys = false` 即 JSON Schema 的
 *   `additionalProperties:false`——多出一个键就抛 [kotlinx.serialization.SerializationException]，
 *   这正是 INV-01 的静态护栏（`mode` / `tier` 之类的档位字段混进输出即红灯）。
 * - [lenient]：仅供续跑真源（TaskJournal / ResumeBundle）读取旧版本记录时使用；
 *   契约对象（ModelRequest / ModelResponse / PlanDelta / RunEvent / ConsentLedger）永远不许可 lenient。
 * - [canonical]：键排序 + 紧凑分隔的规范形，供 `belief_hash` / `pruned_hash` /
 *   `request_fingerprint` / `definition_hash` 计算；数字按原始字面量保留（`1.0` 不被改写成 `1`）。
 */
object RkJson {

    val strict: Json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = true
        isLenient = false
        prettyPrint = false
    }

    val lenient: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    /** 内核契约版本（卷06 A6-5：三轴报告与回归基线必填元数据）。 */
    const val KERNEL_CONTRACT_VERSION: String = "RK-Spec 1.2.1"

    /** 模型调用契约版本（卷02 A2-9：`ModelRequest.contract_version` 常量）。 */
    const val MODEL_CONTRACT_VERSION: String = "mcc@1"

    /** PlanDelta schema 引用（卷02 A2-10）。 */
    const val PLAN_DELTA_SCHEMA_REF: String = "rk://schema/plan_delta@1"

    fun parseObject(text: String): JsonObject =
        strict.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalArgumentException("expected a JSON object at top level")

    fun parseArray(text: String): JsonArray =
        strict.parseToJsonElement(text) as? JsonArray
            ?: throw IllegalArgumentException("expected a JSON array at top level")

    fun encode(element: JsonElement): String = strict.encodeToString(JsonElement.serializer(), element)

    /** 键排序的规范形（Python `json.dumps(sort_keys=True, separators=(",",":"))` 同语义）。 */
    fun canonical(element: JsonElement): String = buildString { appendCanonical(element) }

    private fun StringBuilder.appendCanonical(element: JsonElement) {
        when (element) {
            is JsonNull -> append("null")
            is JsonArray -> {
                append('[')
                element.forEachIndexed { i, v ->
                    if (i > 0) append(',')
                    appendCanonical(v)
                }
                append(']')
            }
            is JsonObject -> {
                append('{')
                element.keys.sorted().forEachIndexed { i, k ->
                    if (i > 0) append(',')
                    append(strict.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(k)))
                    append(':')
                    appendCanonical(element.getValue(k))
                }
                append('}')
            }
            is JsonPrimitive -> append(primitiveLiteral(element))
        }
    }

    private fun primitiveLiteral(p: JsonPrimitive): String =
        if (p.isString || p.booleanOrNull != null || p.jsonPrimitive.content == "null") {
            strict.encodeToString(JsonPrimitive.serializer(), p)
        } else {
            p.content
        }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            if (v < 0x10) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }

    /** 规范哈希的统一前缀形式：`sha256:<hex>`。 */
    fun hashRef(text: String): String = "sha256:" + sha256Hex(text)

    fun hashRef(element: JsonElement): String = hashRef(canonical(element))
}
