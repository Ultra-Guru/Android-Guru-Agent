package com.arox.agent.core.mcode.assembly

import com.arox.agent.core.mcode.RkJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/**
 * 装配层契约（Spec 01 §4.1 / §10.2 / 02 §10 + Spec 2.2 修订 R3）。
 *
 * `ToolDescriptor` 是唯一可调用能力描述，由聚合层管理；内核只持 AssemblyPlan 的引用与调用意图，
 * 不持工具句柄、文件描述符、Binder 引用（公理 G3）。
 */

/** 分发渠道（ADR-29）：编译期常量 + 运行期能力位。 */
enum class Channel { play, sideload, enterprise }

/** 描述符来源 = 信任域边界（R3：补命名空间 / 信任域）。不同信任域的 definition_hash 由不同方计算与校验。 */
enum class DescriptorSource { builtin, mcp, skill, plugin, bundle }

@Serializable
data class DescriptorOrigin(
    val kind: String,
    val id: String,
    val version: String,
) {
    companion object {
        fun builtin(id: String, version: String) = DescriptorOrigin("builtin", id, version)
    }
}

@Serializable
data class ToolDescriptor(
    val id: String,
    val namespace: String,
    val source: DescriptorOrigin,
    val capability: String,
    @SerialName("input_schema") val inputSchema: JsonObject,
    @SerialName("output_schema") val outputSchema: JsonObject? = null,
    val preconditions: List<String> = emptyList(),
    @SerialName("definition_hash") val definitionHash: String,
    @SerialName("on_failure") val onFailure: List<String> = emptyList(),
    val verify: List<String> = emptyList(),
    @SerialName("side_effect") val sideEffect: SideEffect = SideEffect.none,
    val rollback: String? = null,
    // ── Spec 02 §10 / RK-Spec 增补 ────────────────────────────────────────────
    @SerialName("required_capabilities") val requiredCapabilities: List<String> = emptyList(),
    @SerialName("fallback_tool_id") val fallbackToolId: String? = null,
    val consent: ConsentPolicy = ConsentPolicy.per_call,
    @SerialName("contains_code") val containsCode: Boolean = false,
    @SerialName("channel_allowlist") val channelAllowlist: List<Channel> = Channel.entries,
    /** 风险级别决定同意弹窗与「同类不再问」是否可用（A2-16）。 */
    val risk: DescriptorRisk = DescriptorRisk.read,
) {
    enum class SideEffect { none, reversible, irreversible }

    init {
        require(id.isNotBlank()) { "descriptor id must not be blank" }
        require(namespace.isNotBlank()) { "descriptor namespace must not be blank" }
    }

    val trustDomain: DescriptorSource get() = runCatching { DescriptorSource.valueOf(source.kind) }.getOrDefault(DescriptorSource.builtin)

    /** 内容是否涉及代码执行且被渠道禁止（play 渠道拒绝 contains_code=true）。 */
    fun allowedIn(channel: Channel): Boolean = channel in channelAllowlist && !(containsCode && channel == Channel.play)

    fun fallbackDescriptorId(): String? = fallbackToolId?.takeIf { it != id }

    companion object {
        /**
         * definition_hash 由聚合层计算（builtin）/ 市场计算 + 聚合层校验（bundle/plugin）。
         * 只覆盖影响调用语义的字段；描述文本不参与（描述只作展示，不进控制流）。
         */
        fun computeDefinitionHash(
            id: String,
            namespace: String,
            capability: String,
            inputSchema: JsonObject,
            outputSchema: JsonObject?,
            preconditions: List<String>,
            verify: List<String>,
            sideEffect: SideEffect,
            requiredCapabilities: List<String>,
        ): String {
            val canonical = RkJson.canonical(
                kotlinx.serialization.json.buildJsonObject {
                    put("id", id)
                    put("namespace", namespace)
                    put("capability", capability)
                    put("input_schema", inputSchema)
                    put("output_schema", outputSchema ?: kotlinx.serialization.json.JsonNull)
                    put("preconditions", kotlinx.serialization.json.JsonArray(preconditions.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                    put("verify", kotlinx.serialization.json.JsonArray(verify.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                    put("side_effect", sideEffect.name)
                    put("required_capabilities", kotlinx.serialization.json.JsonArray(requiredCapabilities.sorted().map { kotlinx.serialization.json.JsonPrimitive(it) }))
                },
            )
            return RkJson.hashRef(canonical)
        }

        fun verifyDefinitionHash(descriptor: ToolDescriptor, expected: String): Boolean = descriptor.definitionHash == expected
    }
}

@Serializable
enum class ConsentPolicy { per_call, session, never }

/** 描述符风险（与 A2-16 ConsentRisk 对齐，read 可自动批准，write / external / payment 逐次确认）。 */
enum class DescriptorRisk { read, write, external, payment }

/** 一条「为什么这个描述符没进 selected」的结构化原因。 */
@Serializable
data class DisabledEntry(
    val tool: String,
    val reason: String,
    val fallback: String? = null,
)

/**
 * AssemblyPlan（02 §10.2 / 卷03 §2.1）。装配唯一真相源：`selected` 是本次任务内核可见的全部能力；
 * 内核根本看不到被渠道 / 能力排除的工具，`OUT_OF_SCOPE` 只用于用户显式越权请求。
 */
@Serializable
data class AssemblyPlan(
    @SerialName("assembly_id") val assemblyId: String,
    val selected: List<String>,
    @SerialName("excluded_count") val excludedCount: Int = 0,
    @SerialName("excluded_reasons") val excludedReasons: Map<String, Int> = emptyMap(),
    @SerialName("disabled_by_capability") val disabledByCapability: List<DisabledEntry> = emptyList(),
    @SerialName("disabled_by_channel") val disabledByChannel: List<DisabledEntry> = emptyList(),
    @SerialName("capability_snapshot_version") val capabilitySnapshotVersion: Int,
    val channel: Channel,
    @SerialName("slot_generation") val slotGeneration: Int,
    @SerialName("protocol_version") val protocolVersion: Int,
    /** 装配纪元：PlanDelta.plan_epoch 必须等于它（G11 / L2 引用完整性）。 */
    @SerialName("plan_epoch") val planEpoch: Int,
    /** 描述符本体：内核 S3 校 schema、S4 编译参数时需要，但不得持句柄。 */
    val descriptors: Map<String, ToolDescriptor> = emptyMap(),
) {
    init {
        require(selected.size <= MAX_SELECTED) { "selected exceeds $MAX_SELECTED descriptors (P-12)" }
        require(selected.all { descriptors.containsKey(it) }) { "every selected id must have a descriptor" }
    }

    fun descriptor(toolId: String): ToolDescriptor? = descriptors[toolId]

    fun isSelected(toolId: String): Boolean = toolId in selected

    /** 装配是否已陈旧（快照 / 槽位 / 协议任一变化）。 */
    fun isStaleAgainst(snapshotVersion: Int, slotGeneration: Int, protocolVersion: Int): Boolean =
        capabilitySnapshotVersion != snapshotVersion || this.slotGeneration != slotGeneration ||
            this.protocolVersion != protocolVersion

    /** S-15 / S-22：程序依赖集合与「本次装配变更集合」的交集非空才 stale。 */
    fun changedToolIds(previous: AssemblyPlan?): Set<String> {
        if (previous == null) return descriptors.keys
        val changed = mutableSetOf<String>()
        for ((id, d) in descriptors) {
            val old = previous.descriptors[id]
            val selectionChanged = (id in selected) != (id in previous.selected)
            if (old == null || old.definitionHash != d.definitionHash || selectionChanged) changed += id
        }
        changed += previous.selected.filter { it !in selected }
        return changed
    }

    companion object {
        const val MAX_SELECTED: Int = 20
    }
}
