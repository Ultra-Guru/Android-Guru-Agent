package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentConfig
import com.arox.agent.core.engine.EngineToolPlanner
import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.loop.AssemblyRefresher
import com.arox.agent.core.mcode.assembly.CapabilityRegistry
import com.arox.agent.core.mcode.assembly.CapabilitySnapshot
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.DescriptorOrigin
import com.arox.agent.core.mcode.assembly.DescriptorRisk
import com.arox.agent.core.mcode.loop.RefreshHint
import com.arox.agent.core.mcode.assembly.ToolAggregatorPlanner
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.tools.AgentTool
import com.arox.agent.core.tools.ToolRegistry
import com.arox.agent.core.tools.ToolRisk
import com.arox.agent.core.tools.ToolSource
import com.arox.agent.core.tools.catalog.ToolActivationStore
import com.arox.agent.core.tools.catalog.ToolRequestBudget
import kotlinx.serialization.json.JsonObject

/**
 * `AssemblyRefresher` 的引擎侧实现（Spec 2.2 修订 §6 宿主接入清单第 1 条；R3 / B8 由内核聚合器承担）。
 *
 * 装配真相源仍然是既有引擎的 [EngineToolPlanner.buildToolPlan]（CORE 优先 + 会话激活 + 角色 / 技能范围 +
 * 服务工具）——本端口只做三件事：
 * 1. 把引擎可见工具映射成内核 [ToolDescriptor]（schema / 副作用 / 风险 / 信任域；`definition_hash` 由聚合层自算，B8）；
 * 2. 交给 [ToolAggregatorPlanner.assemble] 做命名空间 / 能力 / 渠道 / 预算（P-12：selected ≤ 20）裁决——
 *    内核只能看到 `selected`，被排除的工具根本不存在（OUT_OF_SCOPE 只用于用户显式越权请求）；
 * 3. **稳定 assembly_id**：选中集合与各描述符 hash 都没变就原样返回 current，否则才换 id；
 *    **plan_epoch 不自增**——内核的 device_epoch 只在 run 开始时取自初始装配，之后刷新不更新它，
 *    装配纪元由内核所有（G11），端口一旦抬纪元就会让每一轮 L2 都 RESAMPLE。
 *
 * 调用约定：宿主构造 `KernelRequest` 前必须先 `refresh(null, LOOP_TOP)` 拿到**初始装配**填进请求——
 * 内核在循环顶只在能力快照变化 / 账本脏时才调本端口，不会替宿主补第一次装配。
 *
 * 刻意不做的映射：引擎的角色授权（`requiredRoles`）不翻译成设备能力 `required_capabilities`——角色门禁在
 * `EngineRoleGrants` 已经判过，再翻一道会造成双重门禁与误排除。`contains_code` 暂恒 false：渠道对代码执行的
 * 拒绝仍由执行端 ToolExecutionGate 负责，等目录显式携带该标记后再接。
 */
class EngineAssemblyRefresher(
    private val config: AgentConfig,
    private val registry: ToolRegistry,
    private val activation: ToolActivationStore?,
    private val scope: KernelRunScope,
    private val capabilities: CapabilityRegistry? = null,
    private val channel: Channel = Channel.sideload,
    private val protocolVersion: Int = DEFAULT_PROTOCOL_VERSION,
    private val degradationLevel: () -> Int = { 0 },
    private val serviceToolIds: () -> Set<String> = { emptySet() },
    private val constants: RkConstants = RkConstants.DEFAULT,
    private val planner: ToolAggregatorPlanner = ToolAggregatorPlanner(RkConstants.DEFAULT),
) : AssemblyRefresher {

    override suspend fun refresh(current: AssemblyPlan?, hint: RefreshHint): AssemblyPlan {
        val enginePlan = EngineToolPlanner.buildToolPlan(
            config = config,
            registry = registry,
            activation = activation ?: ToolActivationStore(),
            degradationLevel = degradationLevel(),
            serviceToolIds = serviceToolIds(),
        )
        val candidates = orderedRegistryIds(enginePlan).mapNotNull { id -> registry.getTool(id)?.toDescriptor(registry.registryVersion) }
        val snapshot = capabilities?.current ?: CapabilitySnapshot(
            snapshotVersion = current?.capabilitySnapshotVersion ?: UNMANAGED_SNAPSHOT_VERSION,
            capturedAt = 0L,
            channel = channel,
        )
        val probe = planner.assemble(PLACEHOLDER_ID, candidates, snapshot, channel, protocolVersion, planEpoch = current?.planEpoch ?: INITIAL_PLAN_EPOCH).plan
        val fingerprint = fingerprint(probe)
        if (current != null && fingerprint(current) == fingerprint && current.protocolVersion == protocolVersion) {
            scope.registerAssembly(current, descriptionsFor(current.selected))
            return current
        }
        val plan = planner.assemble(
            assemblyId = "asm-$fingerprint",
            candidates = candidates,
            snapshot = snapshot,
            channel = channel,
            protocolVersion = protocolVersion,
            planEpoch = current?.planEpoch ?: INITIAL_PLAN_EPOCH,
        ).plan
        scope.registerAssembly(plan, descriptionsFor(plan.selected))
        return plan
    }

    private fun descriptionsFor(ids: List<String>): Map<String, String> =
        ids.mapNotNull { id -> registry.getTool(id)?.let { id to it.description } }.toMap()

    /** 候选顺序 = 裁决顺序：用户强制 → 会话激活 → 引擎计划的 CORE 优先序；聚合器按此序取前 selectedDescriptorMax 个。 */
    private fun orderedRegistryIds(plan: ToolRequestBudget.RequestToolPlan): List<String> {
        val base = plan.tools.mapNotNull { def -> plan.providerNameToId[def.name] ?: def.name.takeIf { registry.getTool(it) != null } }
        val forced = config.forcedToolIds.filter { id -> base.contains(id) }
        val activated = activation?.snapshot().orEmpty().filter { it in base }
        return (forced + activated + base).distinct()
    }

    private fun fingerprint(plan: AssemblyPlan): String {
        val text = plan.selected.joinToString(",") + "|" + plan.selected.joinToString(",") { id -> plan.descriptors[id]?.definitionHash ?: "-" }
        return RkJson.hashRef(text).removePrefix("sha256:").take(FINGERPRINT_LENGTH)
    }

    companion object {
        /** 引擎没有能力注册表时的快照版本：内核的兜底快照直接取装配里的这个数，调用与下发永远一致。 */
        const val UNMANAGED_SNAPSHOT_VERSION: Int = 1
        const val DEFAULT_PROTOCOL_VERSION: Int = 1
        const val INITIAL_PLAN_EPOCH: Int = 0
        private const val PLACEHOLDER_ID = "asm-probe"
        private const val FINGERPRINT_LENGTH = 16
    }
}

/** 引擎扁平工具 id → 内核命名空间（聚合层要求 `id.startsWith(namespace)`）。 */
internal object EngineToolNamespaces {
    fun of(toolId: String): String {
        if (!toolId.startsWith(MCP_PREFIX)) return toolId
        val separator = toolId.indexOf(SEPARATOR, MCP_PREFIX.length)
        return if (separator > 0) toolId.substring(0, separator + SEPARATOR.length) else toolId
    }

    private const val MCP_PREFIX = "mcp__"
    private const val SEPARATOR = "__"
}

/** [AgentTool] → [ToolDescriptor]（描述文本只用于提示词，不进 hash 与控制流，B5）。 */
internal fun AgentTool.toDescriptor(registryVersion: Long): ToolDescriptor {
    val id = id
    val namespace = EngineToolNamespaces.of(id)
    val schema = runCatching { RkJson.parseObject(parametersSchema) }.getOrElse { JsonObject(emptyMap()) }
    val meta = metadata
    val sideEffect = when {
        meta.annotations.readOnlyHint -> ToolDescriptor.SideEffect.none
        meta.annotations.destructiveHint -> ToolDescriptor.SideEffect.irreversible
        else -> ToolDescriptor.SideEffect.reversible
    }
    val risk = when (meta.risk) {
        ToolRisk.LOW -> DescriptorRisk.read
        ToolRisk.MEDIUM -> DescriptorRisk.write
        ToolRisk.HIGH -> DescriptorRisk.external
    }
    val origin = when (meta.source) {
        ToolSource.MCP -> DescriptorOrigin("mcp", id.removePrefix("mcp__").substringBefore("__"), registryVersion.toString())
        ToolSource.SKILL -> DescriptorOrigin("skill", id, registryVersion.toString())
        ToolSource.PLUGIN -> DescriptorOrigin("plugin", id, registryVersion.toString())
        ToolSource.CORE -> DescriptorOrigin.builtin(id, registryVersion.toString())
    }
    return ToolDescriptor(
        id = id,
        namespace = namespace,
        source = origin,
        capability = id,
        inputSchema = schema,
        sideEffect = sideEffect,
        definitionHash = ToolDescriptor.computeDefinitionHash(
            id = id,
            namespace = namespace,
            capability = id,
            inputSchema = schema,
            outputSchema = null,
            preconditions = emptyList(),
            verify = emptyList(),
            sideEffect = sideEffect,
            requiredCapabilities = emptyList(),
        ),
        risk = risk,
    )
}
