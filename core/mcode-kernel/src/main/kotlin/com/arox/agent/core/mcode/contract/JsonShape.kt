package com.arox.agent.core.mcode.contract

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * L1 语法层的最小形状校验器（卷02 A2-10）。
 *
 * 目标不是实现完整的 JSON Schema，而是以与 `mcode_contracts` 夹具相同的语义覆盖
 * PlanDelta / CandidateAction 的 strict schema：`required`、`additionalProperties:false`、
 * 基础类型、数组元素形状。错误带 `path / validator / message` 三元组，与参考实现
 * （Python jsonschema `iter_errors`）产出的结构对齐，供有界重采样时回传给模型。
 *
 * 这不是安全检测器：它只判「模型输出是否结构合法」（C1 / INV-02）。
 */
sealed interface ShapeType {
    data object TString : ShapeType
    data object TInt : ShapeType
    data object TBool : ShapeType
    data object TAny : ShapeType

    /** 任意 JSON 对象（卷02 schema 中 `subgoals.items = {type: object}` 的宽松形态）。 */
    data object TLooseObject : ShapeType

    data class TObject(val shape: ObjectShape) : ShapeType
    data class TArray(val items: ShapeType?) : ShapeType
    data class Nullable(val inner: ShapeType) : ShapeType

    /** 多候选类型，按顺序逐个尝试（例如 `arguments: string | object`）。 */
    data class Union(val options: List<ShapeType>) : ShapeType
}

/**
 * 一个对象形状。 [forbiddenKeys] 是 INV-01 的静态护栏：这些键出现在**任何**实例里即
 * `inv01_hit = true`——命名档位不得借反思复活。
 */
data class ObjectShape(
    val required: List<String>,
    val props: Map<String, ShapeType>,
    val forbiddenKeys: Set<String> = Inv01Guard.FORBIDDEN_TIER_KEYS,
) {
    companion object {
        fun of(required: List<String>, props: Map<String, ShapeType>) = ObjectShape(required, props)
    }
}

data class ShapeError(
    val path: String,
    val validator: String,
    val message: String,
) {
    companion object {
        fun root(validator: String, message: String) = ShapeError("", validator, message)
    }
}

data class ShapeReport(
    val errors: List<ShapeError>,
    val inv01Hit: Boolean,
) {
    val ok: Boolean get() = errors.isEmpty()

    companion object {
        val CLEAN = ShapeReport(emptyList(), false)
    }
}

/** INV-01：禁止出现的命名档位字段名（单一来源，schema 扫描与实例校验共用）。 */
object Inv01Guard {
    val FORBIDDEN_TIER_KEYS: Set<String> = setOf("mode", "tier", "deep_think", "thinking_mode", "thinking_level")

    private val schemaKeyPattern = Regex("\"(mode|tier|deep_think|thinking_mode|thinking_level)\"\\s*:")

    /** 对 schema / 序列化文本做静态扫描：出现档位键即命中。 */
    fun scanTextForTierKeys(text: String): Boolean = schemaKeyPattern.containsMatchIn(text)
}

object JsonShape {

    fun validate(shape: ObjectShape, element: JsonElement): ShapeReport {
        val errors = mutableListOf<ShapeError>()
        var inv01 = false
        if (element !is JsonObject) {
            errors += ShapeError.root("type", "expected object, got ${typeName(element)}")
            return ShapeReport(errors, false)
        }
        // JSON Schema 语义：required 只检查键是否存在；键存在但值为 null 由类型校验判定
        // （Nullable 类型合法，其它类型报 type 错误——一条问题只报一条错）。
        for (key in shape.required) {
            if (!element.containsKey(key)) {
                errors += ShapeError(key, "required", "'$key' is a required property")
            }
        }
        for ((key, value) in element) {
            if (key in shape.forbiddenKeys) inv01 = true
            val type = shape.props[key]
            if (type == null) {
                errors += ShapeError(
                    key,
                    "additionalProperties",
                    "Additional properties are not allowed ('$key' was unexpected)",
                )
                continue
            }
            errors += validateType(type, value, key)
        }
        return ShapeReport(errors.sortedBy { it.path }, inv01)
    }

    private fun validateType(type: ShapeType, value: JsonElement, path: String): List<ShapeError> = when (type) {
        ShapeType.TAny -> emptyList()
        ShapeType.TString -> if (value is JsonPrimitive && value.isString) {
            emptyList()
        } else {
            listOf(ShapeError(path, "type", "'$path' is not of type 'string'"))
        }
        ShapeType.TInt -> if (value is JsonPrimitive && !value.isString && value.intOrNull != null) {
            emptyList()
        } else {
            listOf(ShapeError(path, "type", "'$path' is not of type 'integer'"))
        }
        ShapeType.TBool -> if (value is JsonPrimitive && !value.isString && value.booleanOrNull != null) {
            emptyList()
        } else {
            listOf(ShapeError(path, "type", "'$path' is not of type 'boolean'"))
        }
        ShapeType.TLooseObject -> if (value is JsonObject) {
            emptyList()
        } else {
            listOf(ShapeError(path, "type", "'$path' is not of type 'object'"))
        }
        is ShapeType.TObject -> if (value is JsonObject) {
            // 嵌套错误带父路径前缀（jsonschema 的 path 语义），回传模型重采样时可定位。
            validate(type.shape, value).errors.map { err ->
                ShapeError(if (err.path.isEmpty()) path else "$path.${err.path}", err.validator, err.message)
            }
        } else {
            listOf(ShapeError(path, "type", "'$path' is not of type 'object'"))
        }
        is ShapeType.TArray -> if (value is JsonArray) {
            if (type.items == null) {
                emptyList()
            } else {
                value.flatMapIndexed { i, item -> validateType(type.items, item, "$path[$i]") }
            }
        } else {
            listOf(ShapeError(path, "type", "'$path' is not of type 'array'"))
        }
        is ShapeType.Nullable -> if (value is JsonNull) emptyList() else validateType(type.inner, value, path)
        is ShapeType.Union -> {
            val failures = type.options.mapNotNull { opt ->
                val errs = validateType(opt, value, path)
                if (errs.isEmpty()) null else errs
            }
            if (failures.size < type.options.size) emptyList() else failures.first()
        }
    }

    private fun typeName(element: JsonElement): String = when (element) {
        is JsonObject -> "object"
        is JsonArray -> "array"
        is JsonNull -> "null"
        is JsonPrimitive -> if (element.isString) "string" else element.contentOrNull ?: "null"
    }
}
