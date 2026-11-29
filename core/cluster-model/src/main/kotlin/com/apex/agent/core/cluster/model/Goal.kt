package com.apex.agent.core.cluster.model

import kotlinx.serialization.Serializable

/**
 * # 目标契约（§5.3 INTAKE 输出）
 *
 * GoalVerifier 只借用一条：「可验证条件必须显式写出」。每个 [AcceptanceCriterion]
 * 必须映射到 [EvidenceKind]，无映射的条件在 INTAKE 即被拒绝（§8.6）。
 */
@Serializable
data class GoalContract(
    val statement: String,
    val criteria: List<AcceptanceCriterion>,
    val attachments: List<String> = emptyList(),
) {
    /** 存在未映射证据种类的条件即视为不可验证。 */
    val verifiable: Boolean get() = criteria.isNotEmpty() && criteria.all { it.evidenceKind != null }
}

@Serializable
data class AcceptanceCriterion(
    val id: String,
    val description: String,
    val evidenceKind: EvidenceKind? = null,
)

/**
 * # 子任务 DAG（DECOMPOSE 输出）
 *
 * 节点即 [SubTask]，依赖以 Map 表达；提供环检测、拓扑序与依赖密度
 * （边数 / (n*(n-1)/2)，StrategySelector 的 SERIALIZE 判据之一）。
 */
@Serializable
data class PlanGraph(
    val taskId: ClusterTaskId,
    val nodes: List<SubTask>,
    val dependencies: Map<String, Set<String>> = emptyMap(),
) {
    fun depsOf(id: SubTaskId): Set<SubTaskId> =
        dependencies[id.v]?.mapTo(LinkedHashSet()) { SubTaskId(it) } ?: emptySet()

    fun node(id: SubTaskId): SubTask? = nodes.firstOrNull { it.id == id }

    /** 依赖密度：0..1；节点 ≤1 时为 0。 */
    fun dependencyDensity(): Float {
        val n = nodes.size
        if (n < 2) return 0f
        val max = n * (n - 1) / 2f
        var edges = 0
        dependencies.values.forEach { edges += it.size }
        return (edges / max).coerceIn(0f, 1f)
    }

    fun isCyclic(): Boolean = topologicalOrder() == null

    /** 拓扑序；有环返回 null（Kahn 算法：入度表 + 队列消解）。 */
    fun topologicalOrder(): List<SubTaskId>? {
        val indegree = LinkedHashMap<String, Int>()
        nodes.forEach { indegree[it.id.v] = 0 }
        dependencies.forEach { (_, tos) ->
            tos.forEach { to -> indegree[to] = (indegree[to] ?: 0) + 1 }
        }
        val queue = ArrayDeque<String>()
        indegree.forEach { (id, d) -> if (d == 0) queue.add(id) }
        val order = ArrayList<SubTaskId>(nodes.size)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            order.add(SubTaskId(cur))
            dependencies[cur]?.forEach { next ->
                val d = (indegree[next] ?: 1) - 1
                indegree[next] = d
                if (d == 0) queue.add(next)
            }
        }
        return if (order.size == nodes.size) order else null
    }
}
