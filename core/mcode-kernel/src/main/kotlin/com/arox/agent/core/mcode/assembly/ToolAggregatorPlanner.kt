package com.arox.agent.core.mcode.assembly

import com.arox.agent.core.mcode.RkConstants

/**
 * ToolAggregator 的装配规划器（Spec 02 §4.2 / §10 + Spec 2.2 修订 R3「提炼 v4 + 补缺」）。
 *
 * 这是聚合层**纯函数**的部分：输入描述符目录 + 能力快照 + 渠道 + 槽位 / 协议 / 纪元，输出 [AssemblyPlan]。
 * 既有 v4 工具层已经做对的部分（ToolNameSanitizer / ToolSchemaSanitizer / ToolRequestBudget /
 * ToolActivationStore / 请求自愈）由宿主继续承担；本规划器只补 v4 没有的五件事：
 * 1. 命名空间 / 信任域（builtin > bundle > plugin > mcp > skill）；
 * 2. `definition_hash` pin 校验（市场算、聚合校验——B8 的责任落定）；
 * 3. 同 id 冲突检测（不同 hash 即冲突，按信任域裁决并留痕）；
 * 4. `requiredCapabilities ⊆ CapabilitySnapshot` 装配与 `fallbackToolId` 解析；
 * 5. `channel_allowlist` / `contains_code` 渠道门禁。
 *
 * 模型不参与装配（三段边界第 ① 段）：所有排除都是确定性的、带结构化原因的。
 */
class ToolAggregatorPlanner(private val constants: RkConstants = RkConstants.DEFAULT) {

    /** 排除原因的封闭集合（进 `excluded_reasons` 计数表）。 */
    object ExcludeReason {
        const val NOT_GRANTED_CAPABILITY = "disabled_by_capability"
        const val CHANNEL_REJECTED = "disabled_by_channel"
        const val DEFINITION_HASH_MISMATCH = "definition_hash_mismatch"
        const val ID_CONFLICT = "id_conflict"
        const val BUDGET_OVERFLOW = "selected_descriptor_max"
        const val BAD_NAMESPACE = "namespace_mismatch"
    }

    /** 信任域优先级（越小越可信）。 */
    private val trustRank: Map<DescriptorSource, Int> = mapOf(
        DescriptorSource.builtin to 0,
        DescriptorSource.bundle to 1,
        DescriptorSource.plugin to 2,
        DescriptorSource.mcp to 3,
        DescriptorSource.skill to 4,
    )

    data class Result(val plan: AssemblyPlan, val conflicts: List<Conflict>) {
        data class Conflict(val id: String, val kept: String, val dropped: String, val keptHash: String, val droppedHash: String)
    }

    /**
     * 装配。[expectedHashes] 是市场锁（market.lock）里 pin 的 definition_hash：有 pin 且不等 → 排除；
     * 无 pin 的 builtin 由聚合层自算并校验（[ToolDescriptor.computeDefinitionHash]）。
     */
    fun assemble(
        assemblyId: String,
        candidates: List<ToolDescriptor>,
        snapshot: CapabilitySnapshot,
        channel: Channel,
        protocolVersion: Int,
        planEpoch: Int,
        expectedHashes: Map<String, String> = emptyMap(),
    ): Result {
        val excludedReasons = HashMap<String, Int>()
        val byCapability = mutableListOf<DisabledEntry>()
        val byChannel = mutableListOf<DisabledEntry>()
        val conflicts = mutableListOf<Result.Conflict>()

        fun exclude(reason: String) {
            excludedReasons[reason] = (excludedReasons[reason] ?: 0) + 1
        }

        // 1. 命名空间：id 必须以 namespace 为前缀（mcode.local.repo.* ↔ namespace mcode.local.repo）
        val namespaced = candidates.filter { d ->
            val ok = d.id.startsWith(d.namespace)
            if (!ok) exclude(ExcludeReason.BAD_NAMESPACE)
            ok
        }
        // 2. definition_hash pin 校验（市场算 → 聚合校验）
        val pinned = namespaced.filter { d ->
            val expected = expectedHashes[d.id]
            val ok = expected == null || ToolDescriptor.verifyDefinitionHash(d, expected)
            if (!ok) exclude(ExcludeReason.DEFINITION_HASH_MISMATCH)
            ok
        }
        // 3. 同 id 冲突：不同 hash 按信任域裁决；同信任域先到先得
        val byId = LinkedHashMap<String, ToolDescriptor>()
        for (d in pinned.sortedBy { trustRank[it.trustDomain] ?: 9 }) {
            val existing = byId[d.id]
            if (existing == null) {
                byId[d.id] = d
                continue
            }
            if (existing.definitionHash != d.definitionHash) {
                conflicts += Result.Conflict(d.id, existing.source.id, d.source.id, existing.definitionHash, d.definitionHash)
                exclude(ExcludeReason.ID_CONFLICT)
            } else {
                exclude(ExcludeReason.ID_CONFLICT)
            }
        }
        // 4. 能力快照 + 渠道门禁
        val granted = mutableListOf<ToolDescriptor>()
        for (d in byId.values) {
            val missing = snapshot.missing(d.requiredCapabilities)
            if (missing.isNotEmpty()) {
                exclude(ExcludeReason.NOT_GRANTED_CAPABILITY)
                byCapability += DisabledEntry(d.id, "missing capabilities: $missing", d.fallbackToolId)
                continue
            }
            if (!d.allowedIn(channel)) {
                exclude(ExcludeReason.CHANNEL_REJECTED)
                val reason = if (d.containsCode && channel == Channel.play) "play channel rejects contains_code=true" else "channel $channel not in allowlist"
                byChannel += DisabledEntry(d.id, reason, d.fallbackToolId)
                continue
            }
            granted += d
        }
        // 5. 预算：selected ≤ P-12
        val selected = granted.take(constants.selectedDescriptorMax)
        granted.drop(constants.selectedDescriptorMax).forEach { exclude(ExcludeReason.BUDGET_OVERFLOW) }
        val selectedIds = selected.map { it.id }.toSet()
        // 6. fallback 解析：fallback 必须仍在 selected 内，否则置空
        val resolveFallback: (String?) -> String? = { f -> f?.takeIf { it in selectedIds } }
        val descriptors = selected.associateBy { it.id }
        val plan = AssemblyPlan(
            assemblyId = assemblyId,
            selected = selected.map { it.id },
            excludedCount = excludedReasons.values.sum(),
            excludedReasons = excludedReasons.toSortedMap(),
            disabledByCapability = byCapability.map { it.copy(fallback = resolveFallback(it.fallback)) },
            disabledByChannel = byChannel.map { it.copy(fallback = resolveFallback(it.fallback)) },
            capabilitySnapshotVersion = snapshot.snapshotVersion,
            channel = channel,
            slotGeneration = snapshot.slotGeneration,
            protocolVersion = protocolVersion,
            planEpoch = planEpoch,
            descriptors = descriptors,
        )
        return Result(plan, conflicts)
    }

    /** 内核「能力不在计划内即确定性拒绝」的查找：selected 内找不到即 null，不换近名。 */
    fun resolve(plan: AssemblyPlan, toolId: String): ToolDescriptor? = plan.descriptor(toolId)

    /** `disabled_by_capability` 里登记的 fallback 工具（仅在它仍被 selected 时有效）。 */
    fun fallbackFor(plan: AssemblyPlan, toolId: String): String? =
        (plan.disabledByCapability + plan.disabledByChannel).firstOrNull { it.tool == toolId }?.fallback?.takeIf { plan.isSelected(it) }
}
