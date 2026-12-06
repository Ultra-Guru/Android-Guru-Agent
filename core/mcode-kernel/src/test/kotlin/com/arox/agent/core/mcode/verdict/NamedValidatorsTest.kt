package com.arox.agent.core.mcode.verdict

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.DescriptorOrigin
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.mcode.contract.DataEnvelope
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.contract.ValidatorResult
import com.arox.agent.core.mcode.grounding.BeliefAssertion
import com.arox.agent.core.mcode.grounding.StateBelief
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 六命名验证器 + 注册表：每层每个分支的通过 / 失败，失败 detail 必须点名缺失或不匹配的字段。
 */
class NamedValidatorsTest {

    private val registry = ValidatorRegistry.defaults()
    private val envelopeValidator = DataEnvelopeValidator()
    private val pageStateValidator = PageStateValidator()
    private val aciValidator = AciExecutionValidator()
    private val skillValidator = SkillManifestValidator()
    private val mcpValidator = McpBindingValidator()
    private val consolidationValidator = ConsolidationValidator()

    private val body = buildJsonObject {
        put("screen", "home")
        put("tab", 1)
    }

    private fun belief(vararg pairs: Pair<String, JsonElement>): StateBelief = StateBelief(
        stateBeliefId = "sb-1",
        runId = "run-1",
        step = 0,
        assemblyId = "asm-1",
        capabilitySnapshotVersion = 1,
        slotGeneration = 0,
        protocolVersion = 1,
        assertions = pairs.map { BeliefAssertion(it.first, it.second) },
        beliefHash = "sha256:belief",
        createdAt = 0,
    )

    private fun spec(vararg assertions: StateAssertion, verifierSet: List<String> = emptyList()): TerminalSpec = TerminalSpec(
        specId = "spec-1",
        taskFamily = "tf",
        stateAssertions = assertions.toList(),
        validatorSet = verifierSet,
        budget = RunBudgetSpec.fromConstants(RkConstants.DEFAULT),
    )

    private fun envelope(
        body: JsonElement = this.body,
        sha256: String = RkJson.hashRef(RkJson.canonical(body)),
        schema: String = "rk://schema/ui@1",
        fetchedAt: Long = 1L,
    ) = DataEnvelope(source = "ui.tree", schema = schema, fetchedAt = fetchedAt, sha256 = sha256, sourceId = "env-1", body = body)

    private fun descriptor(verify: List<String>) = ToolDescriptor(
        id = "repo.edit",
        namespace = "mcode.local",
        source = DescriptorOrigin.builtin("repo.edit", "1"),
        capability = "edit",
        inputSchema = JsonObject(emptyMap()),
        definitionHash = "sha256:def",
        verify = verify,
    )

    private fun input(
        belief: StateBelief = belief(),
        spec: TerminalSpec = spec(),
        observation: Observation? = null,
        descriptor: ToolDescriptor? = null,
        envelope: DataEnvelope? = null,
        mcp: McpBindingFacts? = null,
        consolidation: ConsolidationFacts? = null,
        skillManifest: SkillManifestFacts? = null,
    ) = ValidatorInput(belief, spec, observation, descriptor, envelope, mcp, consolidation, skillManifest)

    private fun okObservation(vararg validators: ValidatorResult) = Observation.success("rcpt-1", 10, validators.toList())

    private fun manifest(
        schemaVersion: String = "mcode-skill-v1",
        id: String = "skill-1",
        name: String = "Deploy",
        version: String = "1.0.0",
        tools: List<String> = listOf("repo.edit"),
        containsScripts: Boolean = false,
        channel: Channel = Channel.sideload,
        signed: Boolean = true,
    ) = SkillManifestFacts(schemaVersion, id, name, version, tools, containsScripts, channel, signed)

    // ── L0 validate.data_envelope ─────────────────────────────────────────────

    @Test
    fun `data envelope passes with canonical hash and complete metadata`() = runTest {
        val outcome = envelopeValidator.verify(input(envelope = envelope()))
        assertTrue(outcome.detail, outcome.passed)
        assertEquals("validate.data_envelope", outcome.verifier)
        assertEquals(CapabilityLayer.L0, envelopeValidator.layer)
    }

    @Test
    fun `data envelope accepts the raw string body hash`() = runTest {
        val raw = JsonPrimitive("hello")
        val prefixed = envelopeValidator.verify(input(envelope = envelope(body = raw, sha256 = RkJson.hashRef("hello"))))
        assertTrue(prefixed.detail, prefixed.passed)
        val bare = envelopeValidator.verify(input(envelope = envelope(body = raw, sha256 = RkJson.sha256Hex("hello"))))
        assertTrue(bare.detail, bare.passed)
        val bareCanonical = envelopeValidator.verify(input(envelope = envelope(sha256 = RkJson.sha256Hex(RkJson.canonical(body)))))
        assertTrue(bareCanonical.detail, bareCanonical.passed)
    }

    @Test
    fun `data envelope fails when the envelope is missing`() = runTest {
        val outcome = envelopeValidator.verify(input(envelope = null))
        assertFalse(outcome.passed)
        assertEquals("envelope missing", outcome.detail)
    }

    @Test
    fun `data envelope fails naming the mismatched and missing fields`() = runTest {
        val outcome = envelopeValidator.verify(input(envelope = envelope(sha256 = "sha256:deadbeef", schema = "  ", fetchedAt = 0)))
        val detail = outcome.detail ?: ""
        assertFalse(outcome.passed)
        assertTrue(detail, detail.contains("schema missing"))
        assertTrue(detail, detail.contains("fetched_at missing"))
        assertTrue(detail, detail.contains("sha256 mismatch"))
        assertTrue(detail, detail.contains("sha256:deadbeef"))
    }

    // ── L1 validate.page_state ────────────────────────────────────────────────

    @Test
    fun `page state evaluates unowned and own-verifier required assertions`() = runTest {
        val s = spec(
            StateAssertion("screen", AssertionOp.eq, JsonPrimitive("home")),
            StateAssertion("tab", AssertionOp.gte, JsonPrimitive(1), verifier = PageStateValidator.NAME),
            StateAssertion("optional", AssertionOp.eq, JsonPrimitive("x"), required = false),
            StateAssertion("types", AssertionOp.exists, null, verifier = AciExecutionValidator.NAME),
        )
        val outcome = pageStateValidator.verify(input(belief("screen" to JsonPrimitive("home"), "tab" to JsonPrimitive(2)), s))
        assertTrue(outcome.detail, outcome.passed)
        assertEquals("validate.page_state", outcome.verifier)
        assertEquals(CapabilityLayer.L1, pageStateValidator.layer)
    }

    @Test
    fun `page state ignores assertions owned by other verifiers`() = runTest {
        val s = spec(StateAssertion("types", AssertionOp.exists, null, verifier = AciExecutionValidator.NAME))
        assertTrue(pageStateValidator.verify(input(belief(), s)).passed)
    }

    @Test
    fun `page state fails when required evidence is missing or mismatched`() = runTest {
        val s = spec(
            StateAssertion("screen", AssertionOp.eq, JsonPrimitive("home")),
            StateAssertion("tab", AssertionOp.exists, null),
        )
        val outcome = pageStateValidator.verify(input(belief("screen" to JsonPrimitive("settings")), s))
        val detail = outcome.detail ?: ""
        assertFalse(outcome.passed)
        assertTrue(detail, detail.contains("assertion screen"))
        assertTrue(detail, detail.contains("observed=\"settings\""))
        assertTrue(detail, detail.contains("assertion tab: evidence missing"))
    }

    // ── L2 validate.aci ───────────────────────────────────────────────────────

    @Test
    fun `aci passes when the observation is ok and every named verifier receipt passed`() = runTest {
        val outcome = aciValidator.verify(
            input(
                observation = okObservation(ValidatorResult("validate.types", true), ValidatorResult("validate.unit", true)),
                descriptor = descriptor(listOf("validate.types", "validate.unit")),
            ),
        )
        assertTrue(outcome.detail, outcome.passed)
        assertEquals("validate.aci", outcome.verifier)
        assertEquals(CapabilityLayer.L2, aciValidator.layer)
    }

    @Test
    fun `aci passes without named verifiers when the descriptor verify list is empty`() = runTest {
        assertTrue(aciValidator.verify(input(observation = okObservation(), descriptor = descriptor(emptyList()))).passed)
        assertTrue(aciValidator.verify(input(observation = okObservation())).passed)
    }

    @Test
    fun `aci fails on missing observation failed observation and non-zero exit code`() = runTest {
        assertEquals("observation missing", aciValidator.verify(input()).detail)

        val failed = aciValidator.verify(input(observation = Observation.failure("rcpt-2", ReasonCode.PRECONDITION_FAILED, exitCode = 2)))
        val failedDetail = failed.detail ?: ""
        assertFalse(failed.passed)
        assertTrue(failedDetail, failedDetail.contains("observation.ok=false"))
        assertTrue(failedDetail, failedDetail.contains("PRECONDITION_FAILED"))

        val nonZeroExit = Observation(
            ok = true,
            exitCode = 3,
            receiptId = "rcpt-3",
            finalReasonCode = ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED,
            durationMs = 1,
        )
        assertEquals("exit_code=3", aciValidator.verify(input(observation = nonZeroExit)).detail)
    }

    @Test
    fun `aci fails on missing and failing named verifier receipts`() = runTest {
        val missing = aciValidator.verify(
            input(
                observation = okObservation(ValidatorResult("validate.types", true)),
                descriptor = descriptor(listOf("validate.types", "validate.unit")),
            ),
        )
        assertEquals("missing verifier receipts: validate.unit", missing.detail)

        val failing = aciValidator.verify(
            input(
                observation = okObservation(ValidatorResult("validate.types", false, "tsc error")),
                descriptor = descriptor(listOf("validate.types")),
            ),
        )
        assertFalse(failing.passed)
        assertEquals("verifier failed: validate.types", failing.detail)
    }

    // ── L3 validate.skill_manifest ────────────────────────────────────────────

    @Test
    fun `skill manifest accepts both schema versions and signed skills on every channel`() = runTest {
        assertTrue(skillValidator.verify(input(skillManifest = manifest())).passed)
        assertTrue(skillValidator.verify(input(skillManifest = manifest(schemaVersion = "apex-skill-v1"))).passed)
        assertTrue(skillValidator.verify(input(skillManifest = manifest(channel = Channel.play, signed = true))).passed)
        assertTrue(skillValidator.verify(input(skillManifest = manifest(channel = Channel.enterprise, signed = true))).passed)
        assertTrue(skillValidator.verify(input(skillManifest = manifest(channel = Channel.sideload, signed = false))).passed)
        assertEquals("validate.skill_manifest", skillValidator.name)
        assertEquals(CapabilityLayer.L3, skillValidator.layer)
    }

    @Test
    fun `skill manifest rejects scripts unsigned bad schema blanks and empty tools`() = runTest {
        val scripts = skillValidator.verify(input(skillManifest = manifest(channel = Channel.play, containsScripts = true)))
        assertEquals("scripts not allowed in play channel", scripts.detail)

        val unsignedEnterprise = skillValidator.verify(input(skillManifest = manifest(channel = Channel.enterprise, signed = false)))
        assertEquals("unsigned skill not allowed in enterprise channel", unsignedEnterprise.detail)

        val unsignedPlay = skillValidator.verify(input(skillManifest = manifest(channel = Channel.play, signed = false)))
        assertEquals("unsigned skill not allowed in play channel", unsignedPlay.detail)

        val broken = skillValidator.verify(
            input(skillManifest = manifest(schemaVersion = "mcode-skill-v2", id = " ", name = " ", version = " ", tools = emptyList())),
        )
        val detail = broken.detail ?: ""
        assertFalse(broken.passed)
        for (piece in listOf("schema_version=mcode-skill-v2", "id blank", "name blank", "version blank", "tools empty")) {
            assertTrue(detail, detail.contains(piece))
        }

        assertEquals("skill_manifest missing", skillValidator.verify(input(skillManifest = null)).detail)
    }

    // ── L4 validate.mcp_binding ───────────────────────────────────────────────

    @Test
    fun `mcp binding passes when the hash matches the handle is live and capabilities are allowed`() = runTest {
        val facts = McpBindingFacts(
            serverId = "srv-1",
            expectedDefinitionHash = "sha256:a",
            actualDefinitionHash = "sha256:a",
            handleExpiresAtMs = 5_000,
            nowMs = 4_999,
            allowedCapabilities = listOf("fs.read", "net"),
            toolCapabilities = listOf("fs.read"),
        )
        assertTrue(mcpValidator.verify(input(mcp = facts)).passed)
        assertTrue(mcpValidator.verify(input(mcp = facts.copy(handleExpiresAtMs = null, nowMs = 10_000))).passed)
        assertEquals("validate.mcp_binding", mcpValidator.name)
        assertEquals(CapabilityLayer.L4, mcpValidator.layer)
    }

    @Test
    fun `mcp binding fails on hash mismatch expired handle and disallowed capability`() = runTest {
        val facts = McpBindingFacts(
            serverId = "srv-1",
            expectedDefinitionHash = "sha256:a",
            actualDefinitionHash = "sha256:b",
            handleExpiresAtMs = 1_000,
            nowMs = 1_000,
            allowedCapabilities = listOf("fs.read"),
            toolCapabilities = listOf("fs.read", "shell.exec"),
        )
        val outcome = mcpValidator.verify(input(mcp = facts))
        val detail = outcome.detail ?: ""
        assertFalse(outcome.passed)
        assertTrue(detail, detail.contains("definition_hash mismatch"))
        assertTrue(detail, detail.contains("handle expired"))
        assertTrue(detail, detail.contains("capabilities not allowed: shell.exec"))
        assertEquals("mcp_binding facts missing", mcpValidator.verify(input(mcp = null)).detail)
    }

    // ── L5 validate.consolidation ─────────────────────────────────────────────

    @Test
    fun `consolidation only accepts terminal-verified success`() = runTest {
        val ok = ConsolidationFacts("run-1", Verdict.SUCCESS, validatorsPassed = true, receiptsPresent = true, traceRef = "trace-1")
        assertTrue(consolidationValidator.verify(input(consolidation = ok)).passed)

        val bad = ConsolidationFacts("run-1", Verdict.INCOMPLETE, validatorsPassed = false, receiptsPresent = false, traceRef = null)
        val outcome = consolidationValidator.verify(input(consolidation = bad))
        val detail = outcome.detail ?: ""
        assertFalse(outcome.passed)
        assertTrue(detail, detail.contains("verdict=INCOMPLETE"))
        assertTrue(detail, detail.contains("validators_passed=false"))
        assertTrue(detail, detail.contains("receipts missing"))

        val missingReceipts = consolidationValidator.verify(input(consolidation = ok.copy(receiptsPresent = false)))
        assertEquals("receipts missing", missingReceipts.detail)
        assertEquals("consolidation facts missing", consolidationValidator.verify(input(consolidation = null)).detail)
        assertEquals("validate.consolidation", consolidationValidator.name)
        assertEquals(CapabilityLayer.L5, consolidationValidator.layer)
    }

    // ── registry ──────────────────────────────────────────────────────────────

    @Test
    fun `defaults registers six validators one per layer in layer order`() {
        assertEquals(6, registry.all.size)
        assertEquals(CapabilityLayer.entries, registry.all.map { it.layer })
        for (layer in CapabilityLayer.entries) {
            assertEquals(layer, registry.forLayer(layer).single().layer)
        }
        assertEquals(
            setOf(
                "validate.data_envelope",
                "validate.page_state",
                "validate.aci",
                "validate.skill_manifest",
                "validate.mcp_binding",
                "validate.consolidation",
            ),
            registry.names.toSet(),
        )
        assertEquals(
            listOf("evidence", "interaction", "execution", "knowledge", "boundary", "memory"),
            CapabilityLayer.entries.map { it.label },
        )
    }

    @Test
    fun `registry lookup honours validator_set order and reports missing names`() {
        val set = listOf("validate.build", "validate.aci", "validate.page_state", "validate.aci")
        assertEquals(listOf("validate.aci", "validate.page_state"), registry.forSet(set).map { it.name })
        assertEquals(listOf("validate.build"), registry.missingFrom(set))
        assertEquals(listOf("validate.build"), registry.missingFrom(listOf("validate.build", "validate.build")))
        assertEquals(emptyList<NamedValidator>(), registry.forSet(listOf("validate.build")))
        assertNull(registry.byName("validate.nope"))
        assertEquals(CapabilityLayer.L4, registry.byName("validate.mcp_binding")!!.layer)
        assertEquals("validate.aci", registry.byName("validate.aci")!!.name)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `registry rejects duplicate validator names`() {
        ValidatorRegistry(listOf(DataEnvelopeValidator(), DataEnvelopeValidator()))
    }
}
