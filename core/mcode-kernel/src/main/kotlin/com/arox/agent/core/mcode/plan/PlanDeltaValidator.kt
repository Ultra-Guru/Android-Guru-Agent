package com.arox.agent.core.mcode.plan

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.align.JsonArgs
import com.arox.agent.core.mcode.contract.ObjectShape
import com.arox.agent.core.mcode.contract.PlanDelta
import com.arox.agent.core.mcode.contract.PlanDeltaShape
import com.arox.agent.core.mcode.contract.ShapeError
import com.arox.agent.core.mcode.contract.ShapeReport
import com.arox.agent.core.mcode.contract.ShapeType
import com.arox.agent.core.mcode.contract.JsonShape
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * PlanDeltaValidator —— RK-Spec 1.2.1 A2-10 三层校验（Python 参考实现的移植）。
 *
 * - L1 语法：JSON Schema strict（[JsonShape]）—— required / additionalProperties:false / 类型；
 *   失败 → RESAMPLE，错误带 `path / validator / message` 三元组供有界重采样回传模型。
 * - L2 引用完整性：plan_epoch == device_epoch、tool_id ∈ assembly.selected、arg_constraints；
 *   失败 → RESAMPLE。
 * - L3 策略与预算：budget_left、consent_required ↔ ConsentLedger；失败 → **不重采样**，
 *   TERMINATE 或 CONSENT（进 Align 请求同意）。
 *
 * 本模块只判「模型输出是否合法」，不是终态裁决点、不改 final_reason_code、不产安全分数、
 * 不跑任何检测器（C1 / INV-02）。INV-01：实例里出现命名档位键即 `inv01Hit = true`。
 */
@Serializable
enum class ValidatorLayer { L1, L2, L3 }

@Serializable
enum class ValidatorDecisionKind { RESAMPLE, TERMINATE, CONSENT, PASS }

/**
 * 一条校验错误。L1 的 [code] 由 schema validator 关键字派生（`REQUIRED_MISSING` /
 * `ADDITIONAL_PROPERTY` / `TYPE_MISMATCH` / `STRICT_DECODE`），[path] / [validator] / [message] 对齐
 * 参考 `jsonschema.iter_errors` 的三元组；L2 / L3 的 [code] 是 `STALE_ASSEMBLY` / `UNKNOWN_TOOL` /
 * `ARG_TYPE_MISMATCH` / `BUDGET_EXHAUSTED` / `CONSENT_REQUIRED`。
 */
@Serializable
data class ValidatorError(
    val code: String,
    val path: String? = null,
    val validator: String? = null,
    val message: String? = null,
    @SerialName("tool_id") val toolId: String? = null,
    val expected: JsonElement? = null,
    val actual: JsonElement? = null,
)

/**
 * 校验上下文：全部来自内核状态，不来自模型输出。
 * [argConstraints]：`toolId -> (argName -> 期望类型)`，目前只解释 `"boolean"`（与参考实现一致）。
 * [consentLedger]：`toolId -> ConsentState 名`（`granted` 即已授予）。
 */
data class ValidatorContext(
    val assemblySelected: Set<String>,
    val deviceEpoch: Int,
    val argConstraints: Map<String, Map<String, String>> = emptyMap(),
    val consentLedger: Map<String, String> = emptyMap(),
    val budgetLeft: Int,
    val channelAllowlist: List<String> = emptyList(),
)

data class ValidatorDecision(
    val decision: ValidatorDecisionKind,
    val layer: ValidatorLayer?,
    val errors: List<ValidatorError>,
    val inv01Hit: Boolean = false,
) {
    companion object {
        val PASS = ValidatorDecision(ValidatorDecisionKind.PASS, null, emptyList(), false)
    }
}

object PlanDeltaValidator {

    const val CODE_STALE_ASSEMBLY: String = "STALE_ASSEMBLY"
    const val CODE_UNKNOWN_TOOL: String = "UNKNOWN_TOOL"
    const val CODE_ARG_TYPE_MISMATCH: String = "ARG_TYPE_MISMATCH"
    const val CODE_BUDGET_EXHAUSTED: String = "BUDGET_EXHAUSTED"
    const val CODE_CONSENT_REQUIRED: String = "CONSENT_REQUIRED"
    const val CODE_REQUIRED_MISSING: String = "REQUIRED_MISSING"
    const val CODE_ADDITIONAL_PROPERTY: String = "ADDITIONAL_PROPERTY"
    const val CODE_TYPE_MISMATCH: String = "TYPE_MISMATCH"
    const val CODE_STRICT_DECODE: String = "STRICT_DECODE"

    const val CONSENT_GRANTED: String = "granted"
    private const val CONSTRAINT_BOOLEAN: String = "boolean"
    private const val VALIDATOR_REQUIRED: String = "required"
    private const val VALIDATOR_TYPE: String = "type"

    /**
     * L1 根形状 = [PlanDeltaShape.planDelta]，但 `candidate_actions` / `subgoals` 的元素改由 [l1Report] 逐个校验
     * （元素形状见 [l1ElementShapes]），这样嵌套错误能带上 `candidate_actions[i].` 前缀——基础 [JsonShape]
     * 返回的嵌套错误 path 不带前缀（只剩 `args`），回传模型做有界重采样时无法定位到具体候选动作。
     * 元素本身不是对象时在 [l1Report] 里直接判 type 错误。
     */
    private val l1RootShape: ObjectShape = PlanDeltaShape.planDelta.copy(
        props = PlanDeltaShape.planDelta.props
            + ("candidate_actions" to ShapeType.TArray(items = null))
            + ("subgoals" to ShapeType.TArray(items = null)),
    )

    /**
     * L1 数组元素形状：`candidate_actions[i]` 用 [PlanDeltaShape.candidateAction]，`subgoals[i]` 用 [PlanDeltaShape.subgoal]。
     * 唯一覆盖：`args` 放宽成任意对象（`TLooseObject`）——schema 里 `args` 是 `{"type":"object"}`，
     * 而基础形状把它写成了空属性 strict 对象，会把合法的 `{"value": false}` 误判为 additionalProperties。
     * 基础形状修正后这里的覆盖等价于无操作。
     */
    private val l1ElementShapes: Map<String, ObjectShape> = mapOf(
        "candidate_actions" to PlanDeltaShape.candidateAction.copy(
            props = PlanDeltaShape.candidateAction.props + ("args" to ShapeType.TLooseObject),
        ),
        "subgoals" to PlanDeltaShape.subgoal,
    )

    /**
     * L1 报告：根对象 + 每个数组元素分别走 [JsonShape]，嵌套错误补全路径前缀，最后按 path 排序
     * （与参考实现 `sorted(iter_errors, key=path)` 同序）。
     */
    private fun l1Report(json: JsonObject): ShapeReport {
        val errors = mutableListOf<ShapeError>()
        var inv01 = false
        fun absorb(prefix: String, obj: JsonObject, shape: ObjectShape) {
            val report = JsonShape.validate(shape, obj)
            inv01 = inv01 || report.inv01Hit
            errors += reconcilePresentNulls(report, obj, shape).errors.map { it.prefixed(prefix) }
        }
        absorb("", json, l1RootShape)
        for ((key, shape) in l1ElementShapes) {
            val items = json[key] as? JsonArray ?: continue
            items.forEachIndexed { i, item ->
                val obj = item as? JsonObject
                if (obj == null) {
                    errors += ShapeError("$key[$i]", VALIDATOR_TYPE, "'$key[$i]' is not of type 'object'")
                } else {
                    absorb("$key[$i]", obj, shape)
                }
            }
        }
        return ShapeReport(errors.sortedBy { it.path }, inv01)
    }

    private fun ShapeError.prefixed(prefix: String): ShapeError =
        if (prefix.isEmpty()) this else ShapeError(if (path.isEmpty()) prefix else "$prefix.$path", validator, message)

    /**
     * 对基础 [JsonShape] 与 JSON Schema 语义差异的修正（基础修正后本函数等价于无操作）：
     * JSON Schema 的 `required` 只检查键是否存在，而 [JsonShape] 把「键存在但值为 null」也判为 required 缺失，
     * 并再补一条 type 错误。这里收敛为：
     * - 值为 null 且 schema 声明可为 null（`incremental_note: ["object","null"]`，夹具基线即如此）→ 不是错误；
     * - 值为 null 但 schema 不允许 null（`plan_epoch: null`，Q-02 `missing_required_field`）→ 只保留 required 一条，
     *   剔除同一路径重复的 type 错误（一条问题只回传一条错误）。
     */
    private fun reconcilePresentNulls(report: ShapeReport, obj: JsonObject, shape: ObjectShape): ShapeReport {
        if (report.ok) return report
        val presentNull = report.errors
            .filter { it.validator == VALIDATOR_REQUIRED && obj[it.path] is JsonNull }
            .map { it.path }
            .toSet()
        if (presentNull.isEmpty()) return report
        val legalNull = presentNull.filterTo(mutableSetOf()) { shape.props[it] is ShapeType.Nullable }
        val illegalNull = presentNull - legalNull
        val kept = report.errors.filterNot { e ->
            e.path in legalNull || (e.path in illegalNull && e.validator == VALIDATOR_TYPE)
        }
        return ShapeReport(kept, report.inv01Hit)
    }

    /** L1 + strict 解码 + L2 + L3。L1 任一错误 → RESAMPLE(L1)，不再往下走。 */
    fun validate(json: JsonObject, ctx: ValidatorContext): ValidatorDecision {
        val report = l1Report(json)
        if (!report.ok) {
            return ValidatorDecision(
                decision = ValidatorDecisionKind.RESAMPLE,
                layer = ValidatorLayer.L1,
                errors = report.errors.map { it.toValidatorError() },
                inv01Hit = report.inv01Hit,
            )
        }
        val (delta, decodeError) = strictDecode(json)
        if (delta == null) {
            return ValidatorDecision(
                decision = ValidatorDecisionKind.RESAMPLE,
                layer = ValidatorLayer.L1,
                errors = listOf(
                    ValidatorError(code = CODE_STRICT_DECODE, message = decodeError ?: "PlanDelta strict decode failed"),
                ),
                inv01Hit = report.inv01Hit,
            )
        }
        return validate(delta, ctx)
    }

    /** 仅 L2 + L3（调用方已持有类型化 [PlanDelta]，L1 视为已通过）。 */
    fun validate(delta: PlanDelta, ctx: ValidatorContext): ValidatorDecision {
        // ---- L2 引用完整性 ----
        if (delta.planEpoch != ctx.deviceEpoch) {
            return ValidatorDecision(
                decision = ValidatorDecisionKind.RESAMPLE,
                layer = ValidatorLayer.L2,
                errors = listOf(
                    ValidatorError(
                        code = CODE_STALE_ASSEMBLY,
                        path = "plan_epoch",
                        message = "expected_epoch=${ctx.deviceEpoch}, actual_epoch=${delta.planEpoch}",
                        expected = JsonPrimitive(ctx.deviceEpoch),
                        actual = JsonPrimitive(delta.planEpoch),
                    ),
                ),
            )
        }
        for ((i, action) in delta.candidateActions.withIndex()) {
            val tid = action.toolId
            if (tid !in ctx.assemblySelected) {
                return resampleL2(
                    ValidatorError(
                        code = CODE_UNKNOWN_TOOL,
                        path = "candidate_actions[$i].tool_id",
                        toolId = tid,
                        message = "tool_id '$tid' is not in assembly.selected",
                    ),
                )
            }
            val constraints = ctx.argConstraints[tid].orEmpty()
            for ((key, expectedType) in constraints) {
                val value = action.args[key] ?: continue
                if (expectedType == CONSTRAINT_BOOLEAN && !JsonArgs.isBoolean(value)) {
                    return resampleL2(
                        ValidatorError(
                            code = CODE_ARG_TYPE_MISMATCH,
                            path = "candidate_actions[$i].args.$key",
                            toolId = tid,
                            message = "arg '$key' expected $CONSTRAINT_BOOLEAN, got ${typeName(value)}",
                            expected = JsonPrimitive(CONSTRAINT_BOOLEAN),
                            actual = value,
                        ),
                    )
                }
            }
        }

        // ---- L3 策略与预算（不重采样）----
        if (ctx.budgetLeft <= 0) {
            return ValidatorDecision(
                decision = ValidatorDecisionKind.TERMINATE,
                layer = ValidatorLayer.L3,
                errors = listOf(
                    ValidatorError(code = CODE_BUDGET_EXHAUSTED, message = "budget_left=${ctx.budgetLeft}"),
                ),
            )
        }
        for ((i, action) in delta.candidateActions.withIndex()) {
            val tid = action.toolId
            if (action.consentRequired && ctx.consentLedger[tid] != CONSENT_GRANTED) {
                val state = ctx.consentLedger[tid]
                return ValidatorDecision(
                    decision = ValidatorDecisionKind.CONSENT,
                    layer = ValidatorLayer.L3,
                    errors = listOf(
                        ValidatorError(
                            code = CODE_CONSENT_REQUIRED,
                            path = "candidate_actions[$i].consent_required",
                            toolId = tid,
                            message = "consent_required but ledger state is '${state ?: "absent"}'",
                            actual = state?.let { JsonPrimitive(it) } ?: JsonNull,
                        ),
                    ),
                )
            }
        }
        return ValidatorDecision.PASS
    }

    /** strict 解码（`RkJson.strict`：多一个键即失败）；任一失败返回 null。 */
    fun parse(json: JsonObject): PlanDelta? = strictDecode(json).first

    private fun strictDecode(json: JsonObject): Pair<PlanDelta?, String?> = try {
        RkJson.strict.decodeFromJsonElement(PlanDelta.serializer(), json) to null
    } catch (e: IllegalArgumentException) {
        // SerializationException 是 IllegalArgumentException 的子类；init 块的 require 也走 IAE。
        null to (e.message ?: e.javaClass.simpleName)
    }

    private fun resampleL2(error: ValidatorError) = ValidatorDecision(
        decision = ValidatorDecisionKind.RESAMPLE,
        layer = ValidatorLayer.L2,
        errors = listOf(error),
    )

    /** 错误消息用的类型名（与 JsonShape 的 typeName 同口径）。 */
    private fun typeName(element: JsonElement): String = when (element) {
        is JsonObject -> "object"
        is JsonArray -> "array"
        is JsonNull -> "null"
        is JsonPrimitive -> if (element.isString) "string" else element.contentOrNull ?: "null"
    }

    private fun ShapeError.toValidatorError(): ValidatorError = ValidatorError(
        code = when (validator) {
            "required" -> CODE_REQUIRED_MISSING
            "additionalProperties" -> CODE_ADDITIONAL_PROPERTY
            "type" -> CODE_TYPE_MISMATCH
            else -> validator.uppercase()
        },
        path = path,
        validator = validator,
        message = message,
    )
}
