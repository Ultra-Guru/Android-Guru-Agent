package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentConfig
import com.arox.agent.core.engine.orchestrator.FakeToolRegistry
import com.arox.agent.core.mcode.assembly.CapabilityRegistry
import com.arox.agent.core.mcode.assembly.CapabilitySnapshot
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.DescriptorRisk
import com.arox.agent.core.mcode.loop.RefreshHint
import com.arox.agent.core.tools.ToolAnnotations
import com.arox.agent.core.tools.ToolCategory
import com.arox.agent.core.tools.ToolMetadata
import com.arox.agent.core.tools.ToolRisk
import com.arox.agent.core.tools.ToolSource
import com.arox.agent.core.tools.catalog.ToolActivationStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineAssemblyRefresherTest {

    private val config = AgentConfig(exposeAllTools = true)

    private fun refresher(registry: FakeToolRegistry, scope: KernelRunScope = KernelRunScope(), activation: ToolActivationStore? = null, capabilities: CapabilityRegistry? = null) =
        EngineAssemblyRefresher(config, registry, activation, scope, capabilities, degradationLevel = { 0 })

    private fun registry(vararg ids: String) = FakeToolRegistry(*ids.map { Triple(it, "desc of $it", KernelHostFixtures.schema("path").toString()) }.toTypedArray())

    @Test
    fun `visible engine tools become descriptors under a stable assembly id`() = runTest {
        val registry = registry("read_file", "write_file", "search_files")
        val scope = KernelRunScope()
        val refresher = refresher(registry, scope)

        val plan = refresher.refresh(null, RefreshHint.LOOP_TOP)

        assertEquals(setOf("read_file", "write_file", "search_files"), plan.selected.toSet())
        assertTrue(plan.selected.all { plan.descriptors.getValue(it).let { d -> d.id.startsWith(d.namespace) } })
        assertEquals(EngineAssemblyRefresher.INITIAL_PLAN_EPOCH, plan.planEpoch)
        assertEquals(EngineAssemblyRefresher.UNMANAGED_SNAPSHOT_VERSION, plan.capabilitySnapshotVersion)
        assertEquals(EngineAssemblyRefresher.DEFAULT_PROTOCOL_VERSION, plan.protocolVersion)
        assertEquals(Channel.sideload, plan.channel)
        assertEquals("desc of read_file", scope.descriptionOf("read_file"))
        assertEquals(plan, scope.assembly(plan.assemblyId))
        assertEquals(plan, scope.assembly)

        val again = refresher.refresh(plan, RefreshHint.LOOP_TOP)
        assertEquals("unchanged tool sets keep the assembly id", plan.assemblyId, again.assemblyId)
        assertEquals("stable identity means the same object comes back", plan, again)
    }

    @Test
    fun `a changed tool set gets a new assembly id and the epoch stays kernel-owned`() = runTest {
        val registry = registry("read_file")
        val scope = KernelRunScope()
        val refresher = refresher(registry, scope)
        val first = refresher.refresh(null, RefreshHint.LOOP_TOP)

        registry.register(MetaTool("write_file", metadata = ToolMetadata("write_file", ToolCategory.FILE, ToolRisk.MEDIUM)))
        val second = refresher.refresh(first, RefreshHint.CAPABILITY_EVENT)

        assertNotEquals(first.assemblyId, second.assemblyId)
        assertEquals(setOf("read_file", "write_file"), second.selected.toSet())
        assertEquals(first.planEpoch, second.planEpoch)
        assertEquals(second, scope.assembly)
        assertEquals(first, scope.assembly(first.assemblyId))
    }

    @Test
    fun `selection is capped at the kernel budget and activated tools come first`() = runTest {
        val ids = (0..24).map { "tool_%02d".format(it) }
        val registry = registry(*ids.toTypedArray())
        val activation = ToolActivationStore().also { it.activate("tool_24") }
        val plan = refresher(registry, activation = activation).refresh(null, RefreshHint.LOOP_TOP)

        assertEquals(com.arox.agent.core.mcode.assembly.AssemblyPlan.MAX_SELECTED, plan.selected.size)
        assertEquals("tool_24", plan.selected.first())
        assertTrue(plan.excludedCount > 0)
    }

    @Test
    fun `a managed capability registry drives the snapshot version and is mirrored into the plan`() = runTest {
        val registry = registry("read_file")
        val capabilities = CapabilityRegistry(CapabilitySnapshot(snapshotVersion = 7, capturedAt = 1L, slotGeneration = 3, granted = setOf("shell.self")))
        val plan = refresher(registry, capabilities = capabilities).refresh(null, RefreshHint.LOOP_TOP)

        assertEquals(7, plan.capabilitySnapshotVersion)
        assertEquals(3, plan.slotGeneration)
        assertFalseStale(plan, capabilities.current)
    }

    @Test
    fun `mcp ids are namespaced by server and keep their trust domain`() {
        val tool = MetaTool(
            "mcp__fs__echo",
            metadata = ToolMetadata("mcp__fs__echo", ToolCategory.FILE, ToolRisk.LOW, source = ToolSource.MCP),
        )
        val descriptor = tool.toDescriptor(registryVersion = 12)

        assertEquals("mcp__fs__", descriptor.namespace)
        assertEquals("mcp", descriptor.source.kind)
        assertEquals("fs", descriptor.source.id)
        assertEquals("12", descriptor.source.version)
        assertEquals(com.arox.agent.core.mcode.assembly.DescriptorSource.mcp, descriptor.trustDomain)
        assertEquals("read_file", EngineToolNamespaces.of("read_file"))
        assertEquals("mcp__fs__", EngineToolNamespaces.of("mcp__fs__echo"))
        assertEquals("mcp__nohost", EngineToolNamespaces.of("mcp__nohost"))
    }

    @Test
    fun `risk and side effect come from tool metadata and descriptions never enter the hash`() {
        val readOnly = MetaTool("read_file", metadata = ToolMetadata("read_file", ToolCategory.FILE, ToolRisk.LOW, annotations = ToolAnnotations(readOnlyHint = true)))
        val destructive = MetaTool("shell_exec", metadata = ToolMetadata("shell_exec", ToolCategory.SHELL, ToolRisk.HIGH, annotations = ToolAnnotations(destructiveHint = true)))
        val reversible = MetaTool("write_file", metadata = ToolMetadata("write_file", ToolCategory.FILE, ToolRisk.MEDIUM))

        val read = readOnly.toDescriptor(1)
        val shell = destructive.toDescriptor(1)
        val write = reversible.toDescriptor(1)
        assertEquals(DescriptorRisk.read, read.risk)
        assertEquals(com.arox.agent.core.mcode.assembly.ToolDescriptor.SideEffect.none, read.sideEffect)
        assertEquals(DescriptorRisk.external, shell.risk)
        assertEquals(com.arox.agent.core.mcode.assembly.ToolDescriptor.SideEffect.irreversible, shell.sideEffect)
        assertEquals(DescriptorRisk.write, write.risk)
        assertEquals(com.arox.agent.core.mcode.assembly.ToolDescriptor.SideEffect.reversible, write.sideEffect)
        assertEquals("description changes must not alter the hash", read.definitionHash, readOnly.copy(description = "totally different").toDescriptor(1).definitionHash)
        assertNotEquals("schema changes must alter the hash", read.definitionHash, readOnly.copy(parametersSchema = "{\"type\":\"object\"}").toDescriptor(1).definitionHash)
        assertEquals(read.definitionHash, readOnly.copy(metadata = readOnly.metadata.copy(tags = listOf("ignored"))).toDescriptor(1).definitionHash)
    }

    @Test
    fun `forced tools narrow the engine plan to exactly those tools`() = runTest {
        val registry = registry("read_file", "write_file", "search_files")
        val forced = AgentConfig(forcedToolIds = setOf("search_files"))
        val plan = EngineAssemblyRefresher(forced, registry, null, KernelRunScope(), null).refresh(null, RefreshHint.LOOP_TOP)
        assertEquals(listOf("search_files"), plan.selected)
    }

    private fun assertFalseStale(plan: com.arox.agent.core.mcode.assembly.AssemblyPlan, snapshot: CapabilitySnapshot) {
        assertTrue(!plan.isStaleAgainst(snapshot.snapshotVersion, snapshot.slotGeneration, plan.protocolVersion))
    }
}
