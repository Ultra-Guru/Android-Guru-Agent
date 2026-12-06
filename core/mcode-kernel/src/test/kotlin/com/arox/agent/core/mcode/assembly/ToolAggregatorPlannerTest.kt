package com.arox.agent.core.mcode.assembly

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.assembly.ToolAggregatorPlanner.ExcludeReason
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * ToolAggregatorPlanner 契约测试（Spec 02 §4.2 / §10）：五件确定性装配规则 + definition_hash + AssemblyPlan 陈旧判定。
 */
class ToolAggregatorPlannerTest {

    private val schema: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { put("value", buildJsonObject { put("type", "integer") }) })
        put("required", buildJsonArray { add("value") })
    }

    private fun descriptor(
        id: String,
        namespace: String = "mcode.local.repo",
        source: DescriptorOrigin = DescriptorOrigin.builtin(id, "1.0.0"),
        hash: String = "sha256:$id",
        caps: List<String> = emptyList(),
        fallback: String? = null,
        containsCode: Boolean = false,
        allow: List<Channel> = Channel.entries,
    ) = ToolDescriptor(
        id = id,
        namespace = namespace,
        source = source,
        capability = "CAP_$id",
        inputSchema = schema,
        definitionHash = hash,
        requiredCapabilities = caps,
        fallbackToolId = fallback,
        containsCode = containsCode,
        channelAllowlist = allow,
    )

    private val read = descriptor("mcode.local.repo.read")
    private val snapshot = CapabilitySnapshot(snapshotVersion = 3, capturedAt = 0L, granted = setOf("ui.tree"))

    private fun assemble(
        cands: List<ToolDescriptor>,
        channel: Channel = Channel.sideload,
        expected: Map<String, String> = emptyMap(),
        snap: CapabilitySnapshot = snapshot,
        constants: RkConstants = RkConstants.DEFAULT,
    ) = ToolAggregatorPlanner(constants).assemble(
        assemblyId = "asm-1",
        candidates = cands,
        snapshot = snap,
        channel = channel,
        protocolVersion = 2,
        planEpoch = 7,
        expectedHashes = expected,
    )

    @Test
    fun namespacePrefixFilterExcludesMismatchedIds() {
        val stray = descriptor("other.ns.write", namespace = "mcode.local.repo")
        val result = assemble(listOf(read, stray))
        assertEquals(listOf(read.id), result.plan.selected)
        assertEquals(mapOf(ExcludeReason.BAD_NAMESPACE to 1), result.plan.excludedReasons)
        assertEquals(1, result.plan.excludedCount)
        assertTrue(result.conflicts.isEmpty())
        assertTrue(result.plan.disabledByCapability.isEmpty())
        // The prefix must be the descriptor's own namespace; consistent pairs pass untouched.
        val own = descriptor("other.ns.write", namespace = "other.ns")
        assertEquals(listOf(read.id, own.id), assemble(listOf(read, own)).plan.selected)
    }

    @Test
    fun pinnedDefinitionHashMismatchExcludesTheDescriptor() {
        assertEquals(listOf(read.id), assemble(listOf(read), expected = mapOf(read.id to read.definitionHash)).plan.selected)
        val mismatch = assemble(listOf(read), expected = mapOf(read.id to "sha256:other"))
        assertTrue(mismatch.plan.selected.isEmpty())
        assertEquals(mapOf(ExcludeReason.DEFINITION_HASH_MISMATCH to 1), mismatch.plan.excludedReasons)
        assertTrue(mismatch.plan.descriptors.isEmpty())
        // An unrelated pin does not interfere.
        assertEquals(listOf(read.id), assemble(listOf(read), expected = mapOf("mcode.local.repo.absent" to "sha256:x")).plan.selected)
    }

    @Test
    fun idConflictIsResolvedByTrustDomainBuiltinBeatsMcp() {
        val builtin = descriptor("mcode.local.repo.read", hash = "sha256:v1")
        val mcp = descriptor("mcode.local.repo.read", source = DescriptorOrigin("mcp", "mcp-server", "1.0.0"), hash = "sha256:v2")
        for (order in listOf(listOf(mcp, builtin), listOf(builtin, mcp))) {
            val result = assemble(order)
            assertEquals(listOf(builtin.id), result.plan.selected)
            assertSame(builtin, result.plan.descriptors[builtin.id])
            assertEquals(1, result.conflicts.size)
            val c = result.conflicts[0]
            assertEquals(builtin.id, c.id)
            assertEquals(builtin.source.id, c.kept)
            assertEquals("mcp-server", c.dropped)
            assertEquals("sha256:v1", c.keptHash)
            assertEquals("sha256:v2", c.droppedHash)
            assertEquals(mapOf(ExcludeReason.ID_CONFLICT to 1), result.plan.excludedReasons)
            assertEquals(1, result.plan.excludedCount)
        }
        // bundle outranks skill as well.
        val bundle = descriptor("mcode.local.repo.read", source = DescriptorOrigin("bundle", "bundle-x", "1"), hash = "sha256:b")
        val skill = descriptor("mcode.local.repo.read", source = DescriptorOrigin("skill", "skill-y", "1"), hash = "sha256:s")
        assertEquals("bundle-x", assemble(listOf(skill, bundle)).conflicts.single().kept)
    }

    @Test
    fun identicalDuplicateIdsAreDeduplicatedWithoutAConflictRecord() {
        val result = assemble(listOf(read, read.copy()))
        assertEquals(listOf(read.id), result.plan.selected)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(mapOf(ExcludeReason.ID_CONFLICT to 1), result.plan.excludedReasons)
        assertEquals(1, result.plan.descriptors.size)
    }

    @Test
    fun missingCapabilityIsDisabledByCapabilityWithASelectedFallback() {
        val shell = descriptor("mcode.local.repo.shell", caps = listOf("shell.privileged"), fallback = read.id)
        val result = assemble(listOf(shell, read))
        assertEquals(listOf(read.id), result.plan.selected)
        assertEquals(
            listOf(DisabledEntry(shell.id, "missing capabilities: [shell.privileged]", read.id)),
            result.plan.disabledByCapability,
        )
        assertTrue(result.plan.disabledByChannel.isEmpty())
        assertEquals(mapOf(ExcludeReason.NOT_GRANTED_CAPABILITY to 1), result.plan.excludedReasons)
        assertEquals(read.id, planner().fallbackFor(result.plan, shell.id))
        assertNull(planner().fallbackFor(result.plan, read.id))
        assertNull(planner().fallbackFor(result.plan, "mcode.local.repo.unknown"))
        // The implied shell.self / none capabilities are always granted.
        val implied = descriptor("mcode.local.repo.self", caps = listOf("shell.self", "none"))
        assertEquals(listOf(read.id, implied.id), assemble(listOf(shell, read, implied)).plan.selected)
    }

    @Test
    fun fallbackIsResolvedOnlyWhenTheFallbackItselfIsSelected() {
        val absent = descriptor("mcode.local.repo.shell", caps = listOf("shell.privileged"), fallback = "mcode.local.repo.absent")
        val result = assemble(listOf(absent, read))
        assertEquals(listOf(DisabledEntry(absent.id, "missing capabilities: [shell.privileged]", null)), result.plan.disabledByCapability)
        assertNull(planner().fallbackFor(result.plan, absent.id))

        // A fallback pointing at another disabled tool is not a valid fallback either.
        val chained = descriptor("mcode.local.repo.root", caps = listOf("shell.root"), fallback = absent.id)
        val both = assemble(listOf(absent.copy(fallbackToolId = chained.id), chained, read))
        assertEquals(listOf(read.id), both.plan.selected)
        for (e in both.plan.disabledByCapability) assertNull(e.fallback)
        assertNull(planner().fallbackFor(both.plan, absent.id))
    }

    @Test
    fun playChannelRejectsContainsCodeAndHonoursTheChannelAllowlist() {
        val code = descriptor("mcode.local.repo.code", containsCode = true, fallback = read.id)
        val play = assemble(listOf(read, code), channel = Channel.play)
        assertEquals(listOf(read.id), play.plan.selected)
        assertEquals(listOf(DisabledEntry(code.id, "play channel rejects contains_code=true", read.id)), play.plan.disabledByChannel)
        assertEquals(mapOf(ExcludeReason.CHANNEL_REJECTED to 1), play.plan.excludedReasons)
        assertEquals(read.id, planner().fallbackFor(play.plan, code.id))
        assertEquals(Channel.play, play.plan.channel)
        // contains_code is only forbidden on the play channel.
        assertEquals(listOf(read.id, code.id), assemble(listOf(read, code), channel = Channel.sideload).plan.selected)

        val devOnly = descriptor("mcode.local.repo.dev", allow = listOf(Channel.sideload))
        val rejected = assemble(listOf(read, devOnly), channel = Channel.play)
        assertEquals(listOf(DisabledEntry(devOnly.id, "channel play not in allowlist", null)), rejected.plan.disabledByChannel)
        assertEquals(listOf(read.id, devOnly.id), assemble(listOf(read, devOnly), channel = Channel.sideload).plan.selected)
        assertEquals(2, assemble(listOf(read, code, devOnly), channel = Channel.play).plan.excludedCount)
    }

    @Test
    fun selectedIsCappedAtSelectedDescriptorMax() {
        val many = (1..21).map { descriptor("mcode.local.repo.t%02d".format(it)) }
        val result = assemble(many)
        assertEquals(RkConstants.DEFAULT.selectedDescriptorMax, 20)
        assertEquals(20, result.plan.selected.size)
        assertEquals(many.take(20).map { it.id }, result.plan.selected)
        assertEquals(mapOf(ExcludeReason.BUDGET_OVERFLOW to 1), result.plan.excludedReasons)
        assertEquals(1, result.plan.excludedCount)
        assertEquals(20, result.plan.descriptors.size)
        assertEquals("mcode.local.repo.t21", many.last().id)
        assertFalse(result.plan.isSelected(many.last().id))
        // The cap is an assembly-time constant.
        assertEquals(2, assemble(many, constants = RkConstants(selectedDescriptorMax = 2)).plan.selected.size)
    }

    @Test
    fun planCarriesAssemblyIdentityAndSortedReasonCounts() {
        val shell = descriptor("mcode.local.repo.shell", caps = listOf("shell.privileged"))
        val code = descriptor("mcode.local.repo.code", containsCode = true)
        val result = assemble(listOf(shell, code, read), channel = Channel.play)
        val plan = result.plan
        assertEquals("asm-1", plan.assemblyId)
        assertEquals(3, plan.capabilitySnapshotVersion)
        assertEquals(0, plan.slotGeneration)
        assertEquals(2, plan.protocolVersion)
        assertEquals(7, plan.planEpoch)
        assertEquals(Channel.play, plan.channel)
        assertEquals(listOf("disabled_by_capability", "disabled_by_channel"), plan.excludedReasons.keys.toList())
        assertEquals(2, plan.excludedCount)
        assertSame(read, plan.descriptor(read.id))
    }

    @Test
    fun resolveReturnsTheDescriptorOnlyForSelectedTools() {
        val result = assemble(listOf(read, descriptor("mcode.local.repo.code", containsCode = true)), channel = Channel.play)
        assertSame(read, planner().resolve(result.plan, read.id))
        assertNull(planner().resolve(result.plan, "mcode.local.repo.code"))
        assertNull(planner().resolve(result.plan, "mcode.local.repo.read.near"))
    }

    private fun planner() = ToolAggregatorPlanner()

    // ── ToolDescriptor.computeDefinitionHash ──────────────────────────────────

    @Test
    fun definitionHashIsDeterministicAndCoversCallSemantics() {
        val h1 = ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", schema, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.self", "ui.tree"))
        val h2 = ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", schema, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("ui.tree", "shell.self"))
        assertEquals(h1, h2)
        assertTrue(h1.matches(Regex("sha256:[0-9a-f]{64}")))

        val changedSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { put("value", buildJsonObject { put("type", "integer") }); put("extra", buildJsonObject { put("type", "string") }) })
            put("required", buildJsonArray { add("value") })
        }
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", changedSchema, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.self")))
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", schema, buildJsonObject { put("type", "object") }, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.self")))
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", schema, null, listOf("pre.a"), listOf("verify.y"), ToolDescriptor.SideEffect.none, listOf("shell.self")))
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", schema, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.irreversible, listOf("shell.self")))
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", schema, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.root")))
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", schema, null, listOf("pre.b"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.self")))
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("other", "ns", "CAP", schema, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.self")))
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns2", "CAP", schema, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.self")))
        assertNotEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns", "CAP2", schema, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.self")))

        // input_schema is canonicalised before hashing: key order does not matter.
        val reordered = buildJsonObject {
            put("required", buildJsonArray { add("value") })
            put("properties", buildJsonObject { put("value", buildJsonObject { put("type", "integer") }) })
            put("type", "object")
        }
        assertEquals(h1, ToolDescriptor.computeDefinitionHash("id", "ns", "CAP", reordered, null, listOf("pre.a"), listOf("verify.x"), ToolDescriptor.SideEffect.none, listOf("shell.self", "ui.tree")))
    }

    @Test
    fun verifyDefinitionHashIsAnExactPinComparison() {
        val pinned = read.copy(definitionHash = "sha256:pinned")
        assertTrue(ToolDescriptor.verifyDefinitionHash(pinned, "sha256:pinned"))
        assertFalse(ToolDescriptor.verifyDefinitionHash(pinned, "sha256:other"))
        assertFalse(ToolDescriptor.verifyDefinitionHash(pinned, "pinned"))
    }

    // ── ToolDescriptor helpers ────────────────────────────────────────────────

    @Test
    fun descriptorChannelFallbackAndTrustDomainHelpers() {
        val playOnly = descriptor("mcode.local.repo.play", allow = listOf(Channel.play))
        assertTrue(playOnly.allowedIn(Channel.play))
        assertFalse(playOnly.allowedIn(Channel.sideload))
        assertFalse(playOnly.allowedIn(Channel.enterprise))
        val code = descriptor("mcode.local.repo.code", containsCode = true)
        assertFalse(code.allowedIn(Channel.play))
        assertTrue(code.allowedIn(Channel.sideload))
        assertTrue(code.allowedIn(Channel.enterprise))
        assertTrue(read.allowedIn(Channel.play))

        assertNull(read.fallbackDescriptorId())
        assertNull(read.copy(fallbackToolId = read.id).fallbackDescriptorId())
        assertEquals("mcode.local.repo.other", read.copy(fallbackToolId = "mcode.local.repo.other").fallbackDescriptorId())

        assertEquals(DescriptorSource.builtin, read.trustDomain)
        assertEquals(DescriptorSource.mcp, descriptor("x", source = DescriptorOrigin("mcp", "m", "1")).trustDomain)
        assertEquals(DescriptorSource.builtin, descriptor("x", source = DescriptorOrigin("unknown-kind", "u", "1")).trustDomain)
        try {
            read.copy(id = " ")
            fail("blank id")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        try {
            read.copy(namespace = "")
            fail("blank namespace")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    // ── AssemblyPlan ──────────────────────────────────────────────────────────

    @Test
    fun assemblyPlanStalenessCoversSnapshotSlotAndProtocol() {
        val plan = assemble(listOf(read)).plan
        assertFalse(plan.isStaleAgainst(3, 0, 2))
        assertTrue(plan.isStaleAgainst(4, 0, 2))
        assertTrue(plan.isStaleAgainst(3, 1, 2))
        assertTrue(plan.isStaleAgainst(3, 0, 3))
        assertTrue(plan.isStaleAgainst(2, 0, 2))
    }

    @Test
    fun changedToolIdsReportsAddedChangedAndDeselectedDescriptors() {
        val plan = assemble(listOf(read)).plan
        assertEquals(setOf(read.id), plan.changedToolIds(null))

        val same = assemble(listOf(read)).plan
        assertTrue(plan.changedToolIds(same).isEmpty())

        val write = descriptor("mcode.local.repo.write")
        val withWrite = assemble(listOf(read, write)).plan
        assertEquals(setOf(write.id), plan.changedToolIds(withWrite))
        assertEquals(setOf(write.id), withWrite.changedToolIds(plan))

        val bumped = plan.copy(descriptors = mapOf(read.id to read.copy(definitionHash = "sha256:v2")))
        assertEquals(setOf(read.id), plan.changedToolIds(bumped))
        assertEquals(setOf(read.id), bumped.changedToolIds(plan))

        val deselected = plan.copy(selected = emptyList())
        assertEquals(setOf(read.id), plan.changedToolIds(deselected))
        assertTrue(deselected.changedToolIds(deselected).isEmpty())
    }

    @Test
    fun assemblyPlanValidatesSelectedAgainstDescriptorsAndTheCap() {
        try {
            AssemblyPlan("asm", selected = emptyList(), capabilitySnapshotVersion = 1, channel = Channel.sideload, slotGeneration = 0, protocolVersion = 1, planEpoch = 1, descriptors = mapOf(read.id to read))
                .copy(selected = listOf("mcode.local.repo.absent"))
            fail("selected id without descriptor")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("descriptor"))
        }
        val many = (1..AssemblyPlan.MAX_SELECTED + 1).map { descriptor("mcode.local.repo.t%02d".format(it)) }
        try {
            AssemblyPlan("asm", selected = many.map { it.id }, capabilitySnapshotVersion = 1, channel = Channel.sideload, slotGeneration = 0, protocolVersion = 1, planEpoch = 1, descriptors = many.associateBy { it.id })
            fail("selected exceeds P-12")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("P-12"))
        }
        assertEquals(20, AssemblyPlan.MAX_SELECTED)
        assertEquals(20, RkConstants.DEFAULT.selectedDescriptorMax)
    }
}
