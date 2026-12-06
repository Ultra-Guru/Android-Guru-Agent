package com.arox.agent.core.mcode.grounding

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * StateGraph（卷02 §7.2）—— 全局结构层：节点是功能语义（screen | state），不是截图；
 * 边只来自已验证轨迹（`verified_count ≥ S-09`）或结构化 UI 树。用途只有两个：
 * S2 给全局路径提示、GOAL_DRIFT 时提供带 `allows_backtrack_to` 的回退锚点。**不在图上跑 MCTS / DFS 重搜索。**
 */
@Serializable
data class StateGraphNode(
    val id: String,
    val kind: NodeKind,
    val key: String,
    val semantic: String,
    /** milestone 节点可声明允许回退到的锚点（S-18）。 */
    @SerialName("allows_backtrack_to") val allowsBacktrackTo: List<String> = emptyList(),
)

@Serializable
enum class NodeKind { screen, state }

@Serializable
data class StateGraphEdge(
    val from: String,
    val to: String,
    val via: String,
    @SerialName("verified_count") val verifiedCount: Int,
)

@Serializable
data class StateGraph(
    @SerialName("graph_id") val graphId: String,
    val nodes: List<StateGraphNode> = emptyList(),
    val edges: List<StateGraphEdge> = emptyList(),
    val source: String = "verified_trajectories + a11y.tree",
    @SerialName("max_nodes") val maxNodes: Int = 128,
    @SerialName("snapshot_binding") val snapshotBinding: String? = null,
) {
    init {
        require(nodes.size <= maxNodes) { "state graph exceeds max_nodes ($maxNodes)" }
    }

    fun node(id: String): StateGraphNode? = nodes.firstOrNull { it.id == id }

    fun edgesFrom(nodeId: String): List<StateGraphEdge> = edges.filter { it.from == nodeId }

    /** 只保留已验证边（verified_count ≥ [minVerified]）。 */
    fun verifiedEdges(minVerified: Int): List<StateGraphEdge> = edges.filter { it.verifiedCount >= minVerified }

    /**
     * 从 [from] 出发到 [to] 的路径提示（BFS，仅走已验证边；找不到返回空表）。
     * 这是「提示」而非搜索结论：PlanDelta.path_hint 可以忽略它。
     */
    fun pathHint(from: String, to: String, minVerified: Int): List<String> {
        if (from == to) return listOf(from)
        val adjacency = verifiedEdges(minVerified).groupBy({ it.from }, { it.to })
        val parent = HashMap<String, String>()
        val queue = ArrayDeque<String>()
        queue.addLast(from)
        parent[from] = from
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (next in adjacency[cur].orEmpty()) {
                if (next in parent) continue
                parent[next] = cur
                if (next == to) {
                    val path = mutableListOf(to)
                    var p = to
                    while (p != from) {
                        p = parent.getValue(p)
                        path.add(p)
                    }
                    return path.asReversed()
                }
                queue.addLast(next)
            }
        }
        return emptyList()
    }

    /**
     * GOAL_DRIFT 回退锚点：沿里程碑链找最近一个声明了 [allowsBacktrackTo] 包含自身的节点。
     * 无标注即没有合法回退点（S-18：无标注回退就是漂移）。
     */
    fun backtrackAnchor(visited: List<String>): StateGraphNode? =
        visited.asReversed().firstOrNull { id -> node(id)?.allowsBacktrackTo?.contains(id) == true }?.let { node(it) }
}
