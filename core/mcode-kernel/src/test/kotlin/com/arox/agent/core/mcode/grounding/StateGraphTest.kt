package com.arox.agent.core.mcode.grounding

import com.arox.agent.core.mcode.RkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * StateGraph（卷02 §7.2）：只走已验证边的 BFS 路径提示、S-18 回退锚点、节点规模上限。
 */
class StateGraphTest {

    private fun node(id: String, allows: List<String> = emptyList()) =
        StateGraphNode(id = id, kind = NodeKind.screen, key = "pkg.$id", semantic = id, allowsBacktrackTo = allows)

    private fun edge(from: String, to: String, verified: Int) = StateGraphEdge(from = from, to = to, via = "tap:$to", verifiedCount = verified)

    private fun pair(e: StateGraphEdge) = "${e.from}->${e.to}"

    private val graph = StateGraph(
        graphId = "g-1",
        nodes = listOf(node("A"), node("B"), node("C"), node("D"), node("E"), node("X"), node("Y")),
        edges = listOf(
            edge("A", "B", 3),
            edge("B", "C", 1),
            edge("A", "D", 3),
            edge("D", "C", 3),
            edge("C", "E", 3),
            edge("A", "X", 1),
            edge("X", "Y", 5),
        ),
    )

    @Test
    fun pathHintTraversesVerifiedEdgesOnly() {
        // B->C has verified_count 1: with minVerified 3 the route must go A -> D -> C.
        assertEquals(listOf("A", "D", "C"), graph.pathHint("A", "C", 3))
        // Lowering the bar to 1 re-admits the shorter hop through B.
        assertEquals(listOf("A", "B", "C"), graph.pathHint("A", "C", 1))
        // The only route to Y starts with an unverified edge: no hint at all rather than an unverified path.
        assertEquals(emptyList<String>(), graph.pathHint("A", "Y", 3))
        assertEquals(listOf("A", "X", "Y"), graph.pathHint("A", "Y", 1))
        assertEquals(listOf("A", "D", "C", "E"), graph.pathHint("A", "E", 3))
        assertEquals(listOf("D", "C", "E"), graph.pathHint("D", "E", 3))
    }

    @Test
    fun pathHintHandlesTrivialMissingAndReverseTargets() {
        assertEquals(listOf("A"), graph.pathHint("A", "A", 3))
        assertEquals(listOf("C"), graph.pathHint("C", "C", 1))
        // Edges are directed: nothing leads back to A.
        assertEquals(emptyList<String>(), graph.pathHint("E", "A", 3))
        assertEquals(emptyList<String>(), graph.pathHint("C", "A", 1))
        assertEquals(emptyList<String>(), graph.pathHint("A", "Z", 3))
        assertEquals(emptyList<String>(), graph.pathHint("Z", "A", 3))
    }

    @Test
    fun bfsReturnsAShortestPath() {
        val dense = graph.copy(
            edges = graph.edges + listOf(edge("A", "B", 3), edge("B", "C", 3), edge("A", "D", 3), edge("D", "E", 3), edge("E", "C", 3)),
        )
        val hint = dense.pathHint("A", "C", 3)
        assertEquals(3, hint.size)
        assertEquals("A", hint.first())
        assertEquals("C", hint.last())
        assertTrue(hint == listOf("A", "B", "C") || hint == listOf("A", "D", "C"))
        // A cycle never traps the search.
        val cyclic = graph.copy(edges = graph.edges + listOf(edge("C", "A", 3)))
        assertEquals(listOf("C", "A", "D"), cyclic.pathHint("C", "D", 3))
        assertEquals(listOf("B", "C", "A", "D"), cyclic.pathHint("B", "D", 1))
    }

    @Test
    fun verifiedEdgesFilterIsInclusive() {
        assertEquals(listOf("A->B", "A->D", "D->C", "C->E", "X->Y"), graph.verifiedEdges(3).map(::pair))
        assertEquals(7, graph.verifiedEdges(1).size) // 夹具里 7 条边 verified_count 全部 ≥ 1
        assertEquals(listOf("X->Y"), graph.verifiedEdges(5).map(::pair))
        assertEquals(emptyList<StateGraphEdge>(), graph.verifiedEdges(6))
        assertEquals(graph.edges, graph.verifiedEdges(0))
    }

    @Test
    fun backtrackAnchorPicksTheNearestVisitedNodeThatAllowsItself() {
        val annotated = StateGraph(
            graphId = "g-2",
            nodes = listOf(node("A"), node("B", allows = listOf("B")), node("C", allows = listOf("C")), node("D", allows = listOf("B"))),
        )
        assertEquals("C", annotated.backtrackAnchor(listOf("A", "B", "C"))!!.id)
        assertEquals("B", annotated.backtrackAnchor(listOf("A", "C", "B"))!!.id)
        assertNull(annotated.backtrackAnchor(listOf("A")))
        assertNull(annotated.backtrackAnchor(emptyList()))
        // Allowing a backtrack to some other node does not make the node an anchor.
        assertNull(annotated.backtrackAnchor(listOf("D")))
        // Unknown ids in the visited chain are simply skipped.
        assertEquals("C", annotated.backtrackAnchor(listOf("C", "nope"))!!.id)
        assertNull(graph.backtrackAnchor(listOf("A", "B", "C")))
    }

    @Test
    fun initRejectsMoreNodesThanMaxNodes() {
        val three = listOf(node("A"), node("B"), node("C"))
        try {
            StateGraph(graphId = "g", nodes = three, maxNodes = 2)
            fail("state graph exceeds max_nodes")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("max_nodes"))
        }
        assertEquals(3, StateGraph(graphId = "g", nodes = three, maxNodes = 3).nodes.size)
        assertEquals(128, StateGraph(graphId = "g", nodes = three).maxNodes)
        assertTrue(StateGraph(graphId = "g").nodes.isEmpty())
        assertTrue(StateGraph(graphId = "g").edges.isEmpty())
    }

    @Test
    fun lookupHelpers() {
        assertEquals("A", graph.node("A")!!.id)
        assertNull(graph.node("Z"))
        assertEquals(listOf("A->B", "A->D", "A->X"), graph.edgesFrom("A").map(::pair))
        assertEquals(emptyList<StateGraphEdge>(), graph.edgesFrom("Z"))
        assertEquals(NodeKind.screen, graph.node("A")!!.kind)
        assertEquals(listOf(NodeKind.screen, NodeKind.state), NodeKind.entries)
    }

    @Test
    fun serialNamesRoundTripThroughStrictJson() {
        val annotated = StateGraph(
            graphId = "g-3",
            nodes = listOf(StateGraphNode("home", NodeKind.state, "pkg.home", "home screen", allowsBacktrackTo = listOf("home"))),
            edges = listOf(StateGraphEdge("home", "settings", "tap:settings", verifiedCount = 4)),
            maxNodes = 16,
            snapshotBinding = "snap-1",
        )
        val encoded = RkJson.strict.encodeToString(StateGraph.serializer(), annotated)
        assertTrue(encoded.contains("\"allows_backtrack_to\":[\"home\"]"))
        assertTrue(encoded.contains("\"verified_count\":4"))
        assertTrue(encoded.contains("\"graph_id\":\"g-3\""))
        assertTrue(encoded.contains("\"max_nodes\":16"))
        assertTrue(encoded.contains("\"snapshot_binding\":\"snap-1\""))
        assertEquals(annotated, RkJson.strict.decodeFromString(StateGraph.serializer(), encoded))
        assertEquals("home", annotated.backtrackAnchor(listOf("home", "settings"))!!.id)
    }
}
