package com.apex.agent.core.cluster.model

import kotlinx.serialization.Serializable

/**
 * # 槽位、角色与卡片（V3 终版 §6.2 / 附录 C）
 *
 * [AgentSlot] 是运行槽位而非模型身份：只持 [ModelProfileId] 引用，绝不内嵌凭据。
 * [AgentCard] 是角色能力描述；[AgentRole] 是角色决策策略与工具边界的声明。
 */

@Serializable
data class WorktreeSpec(
    val root: String,
    val branch: String,
    val baseRevision: String? = null,
)

@Serializable
data class AgentSlot(
    val id: AgentSlotId,
    val roleId: String,
    val displayName: String,
    val profileId: ModelProfileId,
    val fallbackProfileIds: List<ModelProfileId> = emptyList(),
    val backend: RuntimeBackend = RuntimeBackend.GURU,
    val cognitionPolicyId: String,
    val worktree: WorktreeSpec? = null,
    val grantId: ToolGrantId,
    val walletId: BudgetId,
    val memoryScope: String = "cluster:{taskId}:{slotId}",
    val hot: Boolean = false,
    val tab: TabPinState = TabPinState.UNPINNED,
    val tabOrder: Int = 0,
    val status: AgentSlotStatus = AgentSlotStatus.IDLE,
)

@Serializable
data class AgentCard(
    val slotId: AgentSlotId,
    val roleId: String,
    val name: String,
    val avatarKey: String,
    val capabilities: Set<String> = emptySet(),
    val preferredTier: DeviceTier = DeviceTier.T2,
    val defaultStrategy: ClusterStrategy = ClusterStrategy.STAR.let { ClusterStrategy.PARALLEL_FAN_OUT },
    val templateId: String? = null,
    val defaultTickerVerb: String = "工作中",
)

@Serializable
data class AgentRole(
    val id: String,
    val name: String,
    val duties: String,
    val allowedTools: Set<String> = emptySet(),
    val deniedPathGlobs: List<String> = emptyList(),
    val acceptance: List<String> = emptyList(),
    val preferredProfileKind: ProfileKind = ProfileKind.CLOUD_CHEAP,
    val policyId: String,
    val maxConcurrency: Int = 1,
)
