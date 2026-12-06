package com.arox.agent.core.mcode.context

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.contract.CandidateAction
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

/**
 * ExecutableProcedure（卷04 §7 + A4-2 / A4-3，ADR-42 资产侧）—— 验证过的操作路径的合法复用形态。
 *
 * 它是**数据模板**而不是代码：在内核 S2 展开为 CandidateAction 模板，仍走 S3 Align / S4 Emit / S7 终态判定；
 * 模板内每个 tool 必须仍在 AssemblyPlan.selected；每个 Action 照常写 TraceEvent 并带 procedure_id。
 * `contains_code` 恒 false（INV-03）：检出可执行字节码的制品直接拒绝，而不是「改成 true 走侧载」。
 */

/** 程序三态（A4-2 / M-17）：valid → stale → invalid。 */
@Serializable
enum class ProcedureStatus { valid, stale, invalid }

/** payload_type 封闭三值枚举（A4-3 / M-16）。 */
@Serializable
enum class PayloadType { steps, params_template, data_ref }

/**
 * 一条动作模板。`args_from` 指明参数来源：`functional_key` 展开时把程序 functional_key 写入 args.key；
 * 其它值作为运行期绑定名在 [ProcedureLibrary.expand] 的 bindings 里查找。`ref_from`（如 step_0.ref）
 * 指向执行期产出的引用，内核展开阶段不可解析时保持模板 args 原样，由调用方 / 执行器补齐。
 */
@Serializable
data class ActionTemplate(
    val tool: String,
    val args: JsonObject = JsonObject(emptyMap()),
    @SerialName("args_from") val argsFrom: String? = null,
    @SerialName("ref_from") val refFrom: String? = null,
) {
    init {
        require(tool.isNotBlank()) { "action template tool must not be blank" }
    }
}

@Serializable
data class ProcedureCheckpoint(
    val after: Int,
    val assertion: String,
) {
    init {
        require(after >= 0) { "checkpoint after must be >= 0" }
        require(assertion.isNotBlank()) { "checkpoint assertion must not be blank" }
    }
}

/** 依赖声明：required_capabilities 与模板 tool id 合称「程序依赖集合」，与装配变更集合求交决定 stale（S-15）。 */
@Serializable
data class DependencyDeclaration(
    @SerialName("required_capabilities") val requiredCapabilities: List<String>,
    @SerialName("tool_descriptor_version") val toolDescriptorVersion: String,
    @SerialName("input_schema_hash") val inputSchemaHash: String,
    @SerialName("channel_mask") val channelMask: List<Channel>,
) {
    init {
        require(toolDescriptorVersion.isNotBlank()) { "tool_descriptor_version must not be blank" }
        require(inputSchemaHash.isNotBlank()) { "input_schema_hash must not be blank" }
    }
}

/** 装配绑定的五元组：快照版本 / 槽位代 / 协议版本 / ACI 版本 / definition_hash。前三项随每次装配给出当前值。 */
@Serializable
data class ProcedureBindings(
    @SerialName("capability_snapshot_version") val capabilitySnapshotVersion: Int,
    @SerialName("slot_generation") val slotGeneration: Int,
    @SerialName("protocol_version") val protocolVersion: Int,
    @SerialName("aci_version") val aciVersion: String,
    @SerialName("definition_hash") val definitionHash: String,
)

@Serializable
data class ExecutableProcedure(
    @SerialName("procedure_id") val procedureId: String,
    val version: Int,
    @SerialName("functional_key") val functionalKey: String,
    @SerialName("intent_key") val intentKey: String,
    val preconditions: List<String> = emptyList(),
    @SerialName("action_template") val actionTemplate: List<ActionTemplate>,
    val checkpoints: List<ProcedureCheckpoint> = emptyList(),
    @SerialName("verified_count") val verifiedCount: Int,
    val provenance: List<String> = emptyList(),
    @SerialName("dependency_declaration") val dependencyDeclaration: DependencyDeclaration,
    val status: ProcedureStatus = ProcedureStatus.valid,
    val bindings: ProcedureBindings,
    @SerialName("contains_code") val containsCode: Boolean = false,
    @SerialName("payload_type") val payloadType: PayloadType,
) {
    init {
        require(!containsCode) { "ExecutableProcedure contains_code must stay false (INV-03 / A4-3)" }
        require(procedureId.isNotBlank()) { "procedure_id must not be blank" }
        require(functionalKey.isNotBlank()) { "functional_key must not be blank" }
        require(intentKey.isNotBlank()) { "intent_key must not be blank" }
        require(verifiedCount >= 0) { "verified_count must be >= 0" }
    }

    /** 程序依赖集合：模板 tool id ∪ declaration.required_capabilities。 */
    fun dependencyToolIds(): Set<String> = actionTemplate.map { it.tool }.toSet()

    fun dependencyCapabilities(): Set<String> = dependencyDeclaration.requiredCapabilities.toSet()

    fun isAdmissible(minVerified: Int, minDistinctRuns: Int): Boolean =
        verifiedCount >= minVerified && distinctRunCount() >= minDistinctRuns

    /** provenance 去重后的 run 数（空 run id 不计）。 */
    fun distinctRunCount(): Int = provenance.filter { it.isNotBlank() }.distinct().size
}

/**
 * ProcedureLibrary —— 程序制品的注册表（卷04 §7.4 生命周期）。
 *
 * 准入（M-08 / M-09）：verified_count ≥ procedureMinVerified、provenance 去重 run 数 ≥ procedureMinDistinctRuns、
 * payload 合法（action_template 非空）、status 不是 invalid；不满足返回 false 并把原因写入 [lastRejection]。
 * 失效（S-15 / S-22 / A4-2）：只有「依赖集合 ∩ 变更集合 ≠ ∅」或绑定五元组（快照 / 槽位 / 协议）与当前不等的程序才 stale；
 * stale 在下一次装配重校验失败才转 invalid，且只下线该程序。
 * 不做：后台自动挖程序、按使用次数自动提权、跨 play / sideload 复用。非线程安全：与内核循环同协程使用。
 */
class ProcedureLibrary(private val constants: RkConstants = RkConstants.DEFAULT) {

    private val procedures = LinkedHashMap<String, ExecutableProcedure>()

    /** 最近一次 register 被拒的原因；成功准入后清空。 */
    var lastRejection: String? = null
        private set

    /** 准入；成功后按 procedure_id 入库（同 id 高版本覆盖低版本，低版本被拒）。 */
    fun register(procedure: ExecutableProcedure): Boolean {
        val rejection = rejectionReason(procedure)
        if (rejection != null) {
            lastRejection = rejection
            return false
        }
        val current = procedures[procedure.procedureId]
        if (current != null && current.version > procedure.version) {
            lastRejection = "older version than registered (${procedure.version} < ${current.version})"
            return false
        }
        procedures[procedure.procedureId] = procedure
        lastRejection = null
        return true
    }

    /** 反注册（撤销）：移除并返回被移除的程序；不存在返回 null。 */
    fun remove(procedureId: String): ExecutableProcedure? = procedures.remove(procedureId)

    fun all(): List<ExecutableProcedure> = procedures.values.toList()

    fun byId(procedureId: String): ExecutableProcedure? = procedures[procedureId]

    /** 按 functional_key 检索：优先 valid，其次 stale，再次 invalid；同级取版本最高，再按 intent_key 定序。 */
    fun byFunctionalKey(key: String): ExecutableProcedure? = procedures.values
        .filter { it.functionalKey == key }
        .minWithOrNull(ranking)

    /** 同 functional_key + intent_key 的精确检索（排序规则同 [byFunctionalKey]）。 */
    fun byKey(functionalKey: String, intentKey: String): ExecutableProcedure? =
        procedures.values
            .filter { it.functionalKey == functionalKey && it.intentKey == intentKey }
            .minWithOrNull(ranking)

    /**
     * S-15 / S-22：装配变更时的增量失效判定，返回更新后的程序并同步库内副本（若已入库）。
     * - invalid：终态，原样返回（只有重新 register 才能复活）；
     * - 依赖集合（模板 tool id ∪ required_capabilities）与 changedToolIds / changedCapabilities 有交集 → stale；
     * - valid 且绑定（快照 / 槽位 / 协议）与当前不等 → stale（尚未在当前环境校验过）；
     * - stale 且本次变更与依赖无交集 → 视为针对当前装配的重校验通过：回到 valid 并把绑定重新对齐到当前值
     *   （aci_version / definition_hash 保持不变；definition_hash 变化由调用方经 changedToolIds 传入）。
     * - `procedureSnapshotStrict=false` 时任何变更都把所有程序置 stale。
     */
    fun revalidate(
        procedure: ExecutableProcedure,
        assembly: AssemblyPlan,
        changedToolIds: Set<String>,
        changedCapabilities: Set<String>,
        currentSnapshotVersion: Int,
        currentSlotGeneration: Int,
        currentProtocolVersion: Int,
    ): ExecutableProcedure {
        if (procedure.status == ProcedureStatus.invalid) return procedure
        val dependencyHit = procedure.dependencyToolIds().any { it in changedToolIds } ||
            procedure.dependencyCapabilities().any { it in changedCapabilities } ||
            (!constants.procedureSnapshotStrict && (changedToolIds.isNotEmpty() || changedCapabilities.isNotEmpty()))
        val updated = when {
            dependencyHit -> if (procedure.status == ProcedureStatus.stale) procedure else procedure.copy(status = ProcedureStatus.stale)
            procedure.status == ProcedureStatus.stale -> {
                val rebind = procedure.bindings.copy(
                    capabilitySnapshotVersion = currentSnapshotVersion,
                    slotGeneration = currentSlotGeneration,
                    protocolVersion = currentProtocolVersion,
                )
                procedure.copy(status = ProcedureStatus.valid, bindings = rebind)
            }
            bindingsDrifted(procedure, currentSnapshotVersion, currentSlotGeneration, currentProtocolVersion) ->
                procedure.copy(status = ProcedureStatus.stale)
            else -> procedure
        }
        sync(updated)
        return updated
    }

    /**
     * stale 程序在下一次装配重校验：失败才转 invalid（只下线该程序）；通过则回到 valid（绑定不改，
     * 需要对齐绑定走 [revalidate]）。valid 的直接返回；invalid 原样返回。
     */
    fun confirmStale(procedure: ExecutableProcedure, revalidationPassed: Boolean): ExecutableProcedure {
        if (procedure.status != ProcedureStatus.stale) return procedure
        val updated = procedure.copy(status = if (revalidationPassed) ProcedureStatus.valid else ProcedureStatus.invalid)
        sync(updated)
        return updated
    }

    /**
     * 重校验时可用的结构检查（供调用方决定 confirmStale 的 revalidationPassed）：
     * 程序 valid、模板内每个 tool 仍在 selected、装配渠道在 channel_mask 内。
     * required_capabilities 是否仍被授予由调用方对照 CapabilitySnapshot.grants 判定（AssemblyPlan 不携带授予集）。
     */
    fun isExpandableIn(procedure: ExecutableProcedure, assembly: AssemblyPlan): Boolean =
        procedure.status == ProcedureStatus.valid &&
            procedure.actionTemplate.all { assembly.isSelected(it.tool) } &&
            procedure.dependencyDeclaration.channelMask.contains(assembly.channel)

    /**
     * S2 展开：模板 → CandidateAction（tool 必须由调用方确认在 AssemblyPlan.selected 内）。
     * - args_from=functional_key → args.key = functional_key；
     * - 其它 args_from → bindings[args_from] 命中时写入 args[args_from]，未命中保持模板 args；
     * - ref_from → bindings[ref_from] 命中时写入 args.ref，否则内核阶段不可解析，保持模板 args 原样；
     * - 非 valid 的程序不展开（反模式：快照变化后仍展开），返回空表。consent_required 由调用方按描述符补。
     */
    fun expand(procedure: ExecutableProcedure, bindings: Map<String, JsonElement> = emptyMap()): List<CandidateAction> {
        if (procedure.status != ProcedureStatus.valid) return emptyList()
        return procedure.actionTemplate.map { template ->
            val args = JsonObject(buildMap<String, JsonElement> {
                template.args.forEach { (k, v) -> put(k, v) }
                template.argsFrom?.let { source ->
                    when {
                        source == ARGS_FROM_FUNCTIONAL_KEY -> put(ARG_KEY, JsonPrimitive(procedure.functionalKey))
                        else -> bindings[source]?.let { put(source, it) }
                    }
                }
                template.refFrom?.let { ref -> bindings[ref]?.let { put(ARG_REF, it) } }
            })
            CandidateAction(toolId = template.tool, args = args)
        }
    }

    private fun bindingsDrifted(procedure: ExecutableProcedure, snapshot: Int, slot: Int, protocol: Int): Boolean =
        procedure.bindings.capabilitySnapshotVersion != snapshot ||
            procedure.bindings.slotGeneration != slot ||
            procedure.bindings.protocolVersion != protocol

    private fun sync(updated: ExecutableProcedure) {
        val stored = procedures[updated.procedureId]
        if (stored != null && stored.version <= updated.version) procedures[updated.procedureId] = updated
    }

    private fun rejectionReason(procedure: ExecutableProcedure): String? {
        if (procedure.status == ProcedureStatus.invalid) return "status is invalid (re-register to revive)"
        if (procedure.verifiedCount < constants.procedureMinVerified) {
            return "verified_count ${procedure.verifiedCount} < procedure_min_verified ${constants.procedureMinVerified}"
        }
        val runs = procedure.distinctRunCount()
        if (runs < constants.procedureMinDistinctRuns) {
            return "distinct provenance runs $runs < procedure_min_distinct_runs ${constants.procedureMinDistinctRuns}"
        }
        if (procedure.actionTemplate.isEmpty()) return "payload_type ${procedure.payloadType} with empty action_template is not expandable"
        return null
    }

    private val ranking: Comparator<ExecutableProcedure> =
        compareBy<ExecutableProcedure> { statusRank(it.status) }
            .thenByDescending { it.version }
            .thenBy { it.intentKey }

    private fun statusRank(status: ProcedureStatus): Int = when (status) {
        ProcedureStatus.valid -> 0
        ProcedureStatus.stale -> 1
        ProcedureStatus.invalid -> 2
    }

    companion object {
        const val ARGS_FROM_FUNCTIONAL_KEY: String = "functional_key"
        const val ARG_KEY: String = "key"
        const val ARG_REF: String = "ref"
    }
}
