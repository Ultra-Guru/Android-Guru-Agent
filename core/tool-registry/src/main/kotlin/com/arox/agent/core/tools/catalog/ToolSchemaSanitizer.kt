package com.arox.agent.core.tools.catalog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * # Tool System v4 — Request-side schema repair & clamping
 *
 * Providers validate `parameters` as a JSON Schema **subset**; anything
 * outside can get the whole request rejected. This sanitizer guarantees every
 * shipped schema parses, roots at `{"type":"object"}`, keeps only
 * OpenAI-compatible keywords, and clamps sizes. Never throws — a broken
 * schema degrades to an object skeleton, never to a failed request.
 *
 * Provider notes (from the rikkahub reference — same lesson):
 * - OpenAI-compatible: `type/description/properties/required/items/enum/
 *   format/minimum/maximum/default/anyOf/bool additionalProperties` are safe;
 *   exotic keywords ($schema, patternProperties, examples, …) are not;
 * - Gemini's OpenAI-compat layer additionally rejects `enum`, `format`,
 *   `additionalProperties` — the LLM adapter strips those when the base URL
 *   looks like Gemini; this class stays provider-neutral and drops only the
 *   keywords that are unsafe *everywhere*.
 *
 * ## 2026-11 形状保真升级（MCP schema 普遍带 $ref / oneOf / type 数组）
 *
 * 旧实现把 `$ref`/`$defs`/`oneOf`/`allOf`/`const`/`type 数组` 一概丢弃，
 * 超过 8KB 的 schema 整体塌缩成空骨架 —— GitHub 等大目录服务器的工具在
 * 模型眼里「有名字没形状」，参数只能瞎猜（-32602 invalid argument 的
 * 主源头之一）。现在：
 * - `$ref`/`$defs` 先内联（rikkahub 同款教训：Gemini/严格网关直接拒绝
 *   `$ref`；环引用切断为空对象）；
 * - `type: ["string","null"]` 数组归一为 `anyOf` 分支（恰一成员折叠回标量）；
 * - `oneOf` → `anyOf`（choice 语义同构）；`allOf` → 就地深合并
 *   （约束合取，properties/required 合并进父节点）；
 * - `const` → `enum:[value]`（安全关键字表内等价表达）；
 * - 超长先夹紧全部 description（体积大头）再塌缩 —— 多数巨型 schema
 *   由此保住形状，真正塌骨架的是极少数。
 */
object ToolSchemaSanitizer {

    /** Max schema length after repair — descriptions clamped before collapsing. */
    const val MAX_SCHEMA_CHARS = 8_000

    /** Per-node description clamp applied on the oversize recovery pass. */
    const val SCHEMA_DESC_CLAMP_CHARS = 160

    private val SKELETON = """{"type":"object","properties":{}}"""

    /** JSON Schema 基础类型白名单（type 数组归一时过滤未知值）。 */
    private val KNOWN_TYPES = setOf(
        "object", "string", "array", "number", "integer", "boolean", "null"
    )

    /**
     * Repair a schema JSON string for shipping.
     *
     * Guarantees:
     * 1. result always parses as JSON;
     * 2. root is an object with `type: "object"`;
     * 3. `required` only lists keys present in `properties`;
     * 4. recursive nodes keep only safe keywords;
     * 5. `$ref`/`$defs` inlined, `oneOf`/`allOf`/`const`/`type 数组` normalized;
     * 6. length ≤ [MAX_SCHEMA_CHARS]（超长先夹 description，仍超才塌骨架）.
     */
    fun sanitize(schemaJson: String): String {
        val root = runCatching { Json.parseToJsonElement(schemaJson).jsonObject }
            .getOrElse { return SKELETON }
        val inlined = inlineRefs(root)
        var out = repairSchemaNode(inlined, forceObjectType = true).toString()
        if (out.length > MAX_SCHEMA_CHARS) {
            val clamped = clampDeepDescriptions(inlined) as? JsonObject
                ?: return SKELETON
            out = repairSchemaNode(clamped, forceObjectType = true).toString()
        }
        return if (out.length <= MAX_SCHEMA_CHARS) out else SKELETON
    }

    /** Truncate a description for request shipping (keeps the first lines). */
    fun clampDescription(description: String, maxChars: Int = 1024): String {
        if (description.length <= maxChars) return description
        val cut = description.take(maxChars)
        val lastBreak = cut.lastIndexOf('\n').let { if (it > maxChars / 2) it else -1 }
        val head = (if (lastBreak > 0) cut.take(lastBreak) else cut).trimEnd()
        return head + "\n[description truncated for request size]"
    }

    // ── $ref 内联 ──────────────────────────────────────────────

    /**
     * 内联全部 `$ref`（同文档 JSON Pointer `#/…`，含 `$defs`/`definitions`）。
     *
     * - 断链（指向不存在节点 / 非 `#` 指针）→ 空对象（诚实降级，修复层
     *   会补 type）；
     * - 环引用（A→B→A）→ 切断为空对象（rikkahub 同款处理： cycles cut）；
     * - 内联是深拷贝语义 —— 同一 def 被多处引用各自展开（DAG 正常展开，
     *   只有真正成环才截断）。
     */
    private fun inlineRefs(root: JsonObject): JsonObject {
        val seen = HashSet<JsonObject>()
        return inlineNode(root, root, seen) as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun inlineNode(
        node: JsonElement,
        root: JsonElement,
        seen: MutableSet<JsonObject>
    ): JsonElement = when (node) {
        is JsonObject -> {
            // 字符串里的 $ref 必须转义（字符串模板会把 $ref 当插值变量）
            val ref = (node["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (ref != null) {
                val target = resolvePointer(root, ref)
                    ?: return JsonObject(emptyMap())
                if (target is JsonObject) {
                    if (target in seen) return JsonObject(emptyMap())
                    seen += target
                    val expanded = inlineNode(target, root, seen)
                    seen -= target
                    return expanded
                }
                return inlineNode(target, root, seen)
            }
            JsonObject(node.entries.associate { (k, v) -> k to inlineNode(v, root, seen) })
        }
        is JsonArray -> JsonArray(node.map { inlineNode(it, root, seen) })
        else -> node
    }

    /** 同文档 JSON Pointer 解析（`#/​$defs/Foo` → 节点；`~0`/`~1` 转义还原）。 */
    private fun resolvePointer(root: JsonElement, pointer: String): JsonElement? {
        if (!pointer.startsWith("#")) return null
        var cur: JsonElement = root
        val segments = pointer.removePrefix("#").split('/')
            .filter { it.isNotEmpty() }
            .map { it.replace("~1", "/").replace("~0", "~") }
        for (seg in segments) {
            cur = when (cur) {
                is JsonObject -> cur[seg] ?: return null
                is JsonArray -> cur.getOrNull(seg.toIntOrNull() ?: return null)
                    ?: return null
                else -> return null
            }
        }
        return cur
    }

    // ── 超长恢复：description 夹紧 ─────────────────────────────

    private fun clampDeepDescriptions(node: JsonElement): JsonElement = when (node) {
        is JsonObject -> JsonObject(
            node.entries.associate { (k, v) ->
                k to if (k == "description" && v is JsonPrimitive && v.isString &&
                    v.content.length > SCHEMA_DESC_CLAMP_CHARS
                ) {
                    JsonPrimitive(v.content.take(SCHEMA_DESC_CLAMP_CHARS))
                } else {
                    clampDeepDescriptions(v)
                }
            }
        )
        is JsonArray -> JsonArray(node.map { clampDeepDescriptions(it) })
        else -> node
    }

    // ── 节点修复 ───────────────────────────────────────────────

    private fun repairSchemaNode(node: JsonObject, forceObjectType: Boolean = false): JsonObject {
        // allOf 归一（约束合取）：就地深合并，摊平后消失（allOf 不是安全关键字）。
        val merged = flattenAllOf(node)
        val out = linkedMapOf<String, JsonElement>()

        // ═══ type 归一（2026-11）：数组形态 → anyOf 分支 ═══
        // `["string","null"]` 可空标注普遍；恰一已知成员折叠回标量 type。
        val variants = mutableListOf<JsonElement>()
        when (val typeEl = merged["type"]) {
            is JsonPrimitive -> if (typeEl.isString) out["type"] = typeEl
            is JsonArray -> {
                typeEl.forEach { el ->
                    (el as? JsonPrimitive)?.contentOrNullSafe()
                        ?.takeIf { it in KNOWN_TYPES }
                        ?.let { t -> variants += JsonObject(mapOf("type" to JsonPrimitive(t))) }
                }
            }
            else -> Unit
        }
        // oneOf → anyOf（choice 语义同构，oneOf 不是安全关键字）
        (merged["oneOf"] as? JsonArray)?.let { arr -> variants.addAll(arr) }

        merged["description"]?.let { if (it is JsonPrimitive) out["description"] = it }

        (merged["properties"] as? JsonObject)?.let { props ->
            out["properties"] = JsonObject(
                props.entries.associate { (key, value) -> key to repairNode(value) }
            )
        }

        (merged["required"] as? JsonArray)?.let { req ->
            // v4：required 只保留真实存在的 properties 键——指向幽灵属性的
            // required 会被严格校验器拒绝。
            val propKeys = (out["properties"] as? JsonObject)?.keys ?: emptySet()
            val strings = req.mapNotNull { el -> (el as? JsonPrimitive)?.contentOrNullSafe() }
                .filter { it in propKeys }
            if (strings.isNotEmpty()) {
                out["required"] = JsonArray(strings.map { JsonPrimitive(it) })
            }
        }

        merged["items"]?.let { out["items"] = repairNode(it) }

        (merged["enum"] as? JsonArray)?.let { out["enum"] = it }

        // const → enum（安全关键字表内的等价表达）
        if ("enum" !in out) {
            (merged["const"] as? JsonPrimitive)?.let { out["enum"] = JsonArray(listOf(it)) }
        }

        merged["format"]?.let { if (it is JsonPrimitive) out["format"] = it }
        merged["minimum"]?.let { if (it is JsonPrimitive) out["minimum"] = it }
        merged["maximum"]?.let { if (it is JsonPrimitive) out["maximum"] = it }
        merged["default"]?.let { if (it is JsonPrimitive) out["default"] = it }

        // anyOf（显式 + type 数组/oneOf 归一产物合并去重）
        (merged["anyOf"] as? JsonArray)?.let { arr -> variants.addAll(arr) }
        if (variants.size == 1) {
            // 恰一 `{"type":"x"}` 分支 → 折叠回标量（少一层嵌套，体积更小）
            val only = variants[0] as? JsonObject
            val onlyType = only?.get("type") as? JsonPrimitive
            if (only != null && only.size == 1 && onlyType != null) {
                out["type"] = onlyType
            } else {
                out["anyOf"] = JsonArray(variants.map { repairNode(it) })
            }
        } else if (variants.isNotEmpty()) {
            out["anyOf"] = JsonArray(variants.map { repairNode(it) })
        }

        merged["additionalProperties"]?.takeIf { it is JsonPrimitive }?.let {
            out["additionalProperties"] = it
        }

        if ("type" !in out && ("properties" in out || forceObjectType)) {
            out["type"] = JsonPrimitive("object")
        }
        return JsonObject(out)
    }

    /**
     * allOf 摊平：成员的 `properties` 深并 / `required` 并集进父节点；
     * 单成员的 `type`/`description`/`items` 就地取用（父节点未有时）。
     * 嵌套 allOf（成员里再含 allOf）由递归 repair 兜住（本层摊掉一层后
     * 下一层 repairNode 再遇 allOf 继续摊）。
     */
    private fun flattenAllOf(node: JsonObject): JsonObject {
        val allOf = node["allOf"] as? JsonArray ?: return node
        val out = linkedMapOf<String, JsonElement>()
        node.entries.forEach { (k, v) -> if (k != "allOf") out[k] = v }
        val mergedProps = (node["properties"] as? JsonObject)
            ?.let { LinkedHashMap<String, JsonElement>(it) } ?: LinkedHashMap()
        val mergedRequired = (node["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNullSafe() }
            ?.toMutableList() ?: mutableListOf()
        for (member in allOf) {
            val m = member as? JsonObject ?: continue
            (m["properties"] as? JsonObject)?.forEach { (pk, pv) -> mergedProps[pk] = pv }
            (m["required"] as? JsonArray)?.forEach { r ->
                (r as? JsonPrimitive)?.contentOrNullSafe()?.let { mergedRequired.add(it) }
            }
            m["type"]?.let { if (it is JsonPrimitive && "type" !in out) out["type"] = it }
            m["description"]?.let {
                if (it is JsonPrimitive && "description" !in out) out["description"] = it
            }
            m["items"]?.let { if ("items" !in out) out["items"] = it }
        }
        if (mergedProps.isNotEmpty()) out["properties"] = JsonObject(mergedProps)
        if (mergedRequired.isNotEmpty()) {
            out["required"] = JsonArray(mergedRequired.distinct().map { JsonPrimitive(it) })
        }
        return JsonObject(out)
    }

    private fun repairNode(node: JsonElement): JsonElement = when (node) {
        is JsonObject -> repairSchemaNode(node)
        is JsonArray -> JsonArray(node.map { if (it is JsonObject || it is JsonArray) repairNode(it) else it })
        else -> node
    }

    private fun JsonPrimitive.contentOrNullSafe(): String? =
        if (isString) content else null
}
