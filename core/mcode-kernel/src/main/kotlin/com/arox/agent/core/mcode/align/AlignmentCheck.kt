package com.arox.agent.core.mcode.align

import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.contract.CandidateAction
import com.arox.agent.core.mcode.contract.ConsentLedger
import com.arox.agent.core.mcode.verdict.IntentConsistencyHint
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 预执行对齐 TAC / ACA（卷02 §5 / ADR-40，1.1 单一裁决点）。
 *
 * 六判据只产 **hint**：不终止流程、不改 `final_reason_code`、不触发重试；终态与拒绝原因只由执行器的
 * `final_reason_code` 唯一裁决。不一致时以执行器码为准，trace 并列写 `alignment_hint` 与 `final_reason_code`。
 * 不一致时 ACA 只允许三种纠正：`SWITCH_TOOL`（改用 fallbackToolId 且仍须在 selected 内）、
 * `FIX_ARGS`（按 schema 报错修正参数一次）、`ASK_CLARIFICATION`。明确禁止换近名工具名再试、放宽 schema、自行提权。
 */
@Serializable
data class CheckOutcome(val ok: Boolean, val rule: String)

@Serializable
data class AlignmentChecks(
    @SerialName("intent_tool") val intentTool: CheckOutcome,
    @SerialName("args_schema") val argsSchema: CheckOutcome,
    val capability: CheckOutcome,
    val channel: CheckOutcome,
    val consent: CheckOutcome,
    val slot: CheckOutcome,
) {
    fun allOk(): Boolean = listOf(intentTool, argsSchema, capability, channel, consent, slot).all { it.ok }

    fun firstFailingHint(): IntentConsistencyHint? = when {
        !intentTool.ok -> IntentConsistencyHint.INTENT_TOOL_MATCH
        !argsSchema.ok -> IntentConsistencyHint.SCHEMA_HINT
        !capability.ok -> IntentConsistencyHint.CAPABILITY_HINT
        !channel.ok -> IntentConsistencyHint.CHANNEL_HINT
        !consent.ok -> IntentConsistencyHint.CONSENT_HINT
        !slot.ok -> IntentConsistencyHint.SLOT_HINT
        else -> null
    }
}

@Serializable
enum class AcaCorrection { SWITCH_TOOL, FIX_ARGS, ASK_CLARIFICATION }

@Serializable
data class AlignmentCheck(
    @SerialName("alignment_check_id") val alignmentCheckId: String,
    @SerialName("state_belief_id") val stateBeliefId: String,
    val intent: String,
    val candidate: CandidateAction,
    val checks: AlignmentChecks,
    @SerialName("aca_correction") val acaCorrection: AcaCorrection? = null,
    /** hint_only（S-19）：对齐结果永远不终止流程。 */
    val result: String = RESULT_HINT_ONLY,
    @SerialName("consent_id") val consentId: String? = null,
) {
    companion object {
        const val RESULT_HINT_ONLY: String = "hint_only"

        /** 最小合法 PlanDelta：只保留意图与目标，动作降级为只读探针或 ask_user（A2-10 降级阶梯第 2 级）。 */
        fun minimal(delta: com.arox.agent.core.mcode.contract.PlanDelta): com.arox.agent.core.mcode.contract.PlanDelta =
            delta.copy(candidateActions = emptyList(), consentRequired = false)
    }
}

/**
 * 对齐器本体。纯函数：输入候选动作、装配、账本、纪元；输出 hint。不做 I/O、不探测权限、不弹窗。
 */
class Aligner(
    private val constants: com.arox.agent.core.mcode.RkConstants = com.arox.agent.core.mcode.RkConstants.DEFAULT,
    /** 当前快照是否授予某能力；默认信任装配（selected 已按快照过滤），执行端仍会做 OCC 校验。 */
    private val capabilityGranted: (String) -> Boolean = { true },
) {

    fun align(
        checkId: String,
        stateBeliefId: String,
        intent: String,
        candidate: CandidateAction,
        assembly: AssemblyPlan,
        deviceEpoch: Int,
        ledger: ConsentLedger?,
        intentConsentRequired: Boolean,
        consentId: String? = null,
    ): AlignmentCheck {
        val descriptor = assembly.descriptor(candidate.toolId)
        val intentTool = CheckOutcome(
            ok = descriptor != null && assembly.isSelected(candidate.toolId),
            rule = "tool_id ∈ assembly.selected 且描述符存在",
        )
        val schema = descriptor?.inputSchema
        val argsOk = schema != null && JsonArgs.validate(schema, candidate.args) == null
        val argsSchema = CheckOutcome(ok = argsOk, rule = "args 通过 input_schema（strict）")
        val missing = descriptor?.requiredCapabilities.orEmpty().filterNot { capabilityGranted(it) }
        val capability = CheckOutcome(ok = descriptor != null && missing.isEmpty(), rule = "requiredCapabilities ⊆ CapabilitySnapshot@v")
        val channel = CheckOutcome(
            ok = descriptor != null && descriptor.allowedIn(assembly.channel),
            rule = "channel ∈ channel_allowlist 且 contains_code 门禁通过",
        )
        val needsConsent = candidate.consentRequired || intentConsentRequired ||
            (descriptor?.risk != null && descriptor.risk != com.arox.agent.core.mcode.assembly.DescriptorRisk.read &&
                descriptor.consent == com.arox.agent.core.mcode.assembly.ConsentPolicy.per_call)
        val consent = CheckOutcome(
            ok = !needsConsent || (consentId != null && ledger?.entries?.any { it.consentId == consentId && it.state == com.arox.agent.core.mcode.contract.ConsentState.granted } == true),
            rule = "consent_id 存在且 per_call 已授予（ConsentLedger 唯一源）",
        )
        val slot = CheckOutcome(
            ok = assembly.planEpoch == deviceEpoch,
            rule = "slot_generation / plan_epoch 与 assembly 一致",
        )
        val correction = when {
            !intentTool.ok -> AcaCorrection.SWITCH_TOOL
            !argsSchema.ok -> AcaCorrection.FIX_ARGS
            !capability.ok || !channel.ok || !consent.ok -> AcaCorrection.ASK_CLARIFICATION
            else -> null
        }
        return AlignmentCheck(
            alignmentCheckId = checkId,
            stateBeliefId = stateBeliefId,
            intent = intent,
            candidate = candidate,
            checks = AlignmentChecks(intentTool, argsSchema, capability, channel, consent, slot),
            acaCorrection = correction,
            consentId = consentId,
        )
    }
}

/**
 * 参数 ↔ schema 的 strict 校验（卷02 §5.1 第二判据）：required 齐全、`additionalProperties:false`、
 * 类型匹配；返回首个错误（null 表示通过）。支持 object 顶层与 string / integer / number / boolean /
 * array / 嵌套 object 六类属性。
 */
object JsonArgs {

    data class ArgError(val path: String, val expected: String, val actual: String)

    fun validate(schema: JsonObject, args: JsonObject): ArgError? {
        val type = (schema["type"] as? JsonPrimitive)?.content
        if (type != null && type != "object") return ArgError("$", "object", type)
        val required = (schema["required"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        // JSON Schema 语义：required 只检查键是否存在；键存在但值为 null 由类型校验报 non-null（或 nullable 放行）
        for (key in required) {
            if (!args.containsKey(key)) {
                return ArgError(key, "required", "missing")
            }
        }
        val props = schema["properties"] as? JsonObject ?: return null
        val additional = (schema["additionalProperties"] as? JsonPrimitive)?.let { it.booleanOrNull ?: true } ?: true
        for ((key, value) in args) {
            val propSchema = props[key] as? JsonObject
            if (propSchema == null) {
                if (!additional) return ArgError(key, "additionalProperties:false", "unexpected key")
                continue
            }
            val err = validateValue(propSchema, value, key)
            if (err != null) return err
        }
        return null
    }

    private fun validateValue(schema: JsonObject, value: kotlinx.serialization.json.JsonElement, path: String): ArgError? {
        if (value is kotlinx.serialization.json.JsonNull) {
            val nullable = (schema["nullable"] as? JsonPrimitive)?.booleanOrNull == true
            return if (nullable) null else ArgError(path, "non-null", "null")
        }
        val declared = (schema["type"] as? JsonPrimitive)?.content ?: return null
        val actual = when (value) {
            is JsonObject -> "object"
            is kotlinx.serialization.json.JsonArray -> "array"
            is JsonPrimitive -> when {
                value.isString -> "string"
                value.booleanOrNull != null -> "boolean"
                value.intOrNull != null -> "integer"
                else -> "number"
            }
            else -> "unknown"
        }
        val matches = declared == actual || (declared == "number" && actual == "integer") || declared == "any"
        if (!matches) return ArgError(path, declared, actual)
        if (declared == "object" && value is JsonObject) {
            val err = validate(schema, value)
            if (err != null) return ArgError("$path.${err.path}", err.expected, err.actual)
        }
        if (declared == "array" && value is kotlinx.serialization.json.JsonArray) {
            val items = schema["items"] as? JsonObject
            value.forEachIndexed { i, item ->
                if (items != null) {
                    val err = validateValue(items, item, "$path[$i]")
                    if (err != null) return err
                }
            }
        }
        return null
    }

    /** 对布尔字段的便捷判定（Python 夹具的 `arg_constraints: {value: boolean}` 同语义）。 */
    fun isBoolean(value: kotlinx.serialization.json.JsonElement?): Boolean =
        (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull != null
}
