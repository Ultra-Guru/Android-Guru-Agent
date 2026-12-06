package com.arox.agent.core.mcode.align

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.ConsentPolicy
import com.arox.agent.core.mcode.assembly.DescriptorOrigin
import com.arox.agent.core.mcode.assembly.DescriptorRisk
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.mcode.contract.CandidateAction
import com.arox.agent.core.mcode.contract.ConsentEntry
import com.arox.agent.core.mcode.contract.ConsentLedger
import com.arox.agent.core.mcode.contract.ConsentRisk
import com.arox.agent.core.mcode.contract.ConsentScope
import com.arox.agent.core.mcode.contract.ConsentState
import com.arox.agent.core.mcode.verdict.IntentConsistencyHint
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JsonArgs（参数 ↔ schema strict）与 Aligner 六判据 hint（卷02 §5 / 1.1 单一裁决点）。 */
class AlignerTest {

    private val schema: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("value", buildJsonObject { put("type", "boolean") })
            put("count", buildJsonObject { put("type", "integer") })
            put("note", buildJsonObject { put("type", "string"); put("nullable", true) })
            put("nested", buildJsonObject { put("type", "object"); put("properties", buildJsonObject { put("k", buildJsonObject { put("type", "string") }) }); put("required", buildJsonArray { add(JsonPrimitive2("k")) }) })
            put("items", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }) })
        })
        put("required", buildJsonArray { add("value") })
        put("additionalProperties", false)
    }

    private fun JsonPrimitive2(v: Any): kotlinx.serialization.json.JsonPrimitive = when (v) {
        is String -> kotlinx.serialization.json.JsonPrimitive(v)
        is Int -> kotlinx.serialization.json.JsonPrimitive(v)
        is Boolean -> kotlinx.serialization.json.JsonPrimitive(v)
        else -> throw IllegalArgumentException("unsupported $v")
    }

    private fun args(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>) = JsonObject(pairs.toMap())

    @Test
    fun `valid args pass`() {
        assertNull(JsonArgs.validate(schema, args("value" to kotlinx.serialization.json.JsonPrimitive(true))))
        assertNull(
            JsonArgs.validate(
                schema,
                args(
                    "value" to kotlinx.serialization.json.JsonPrimitive(false),
                    "count" to kotlinx.serialization.json.JsonPrimitive(3),
                    "note" to JsonNull,
                    "nested" to buildJsonObject { put("k", kotlinx.serialization.json.JsonPrimitive("v")) },
                    "items" to buildJsonArray { add(JsonPrimitive2("a")); add(JsonPrimitive2("b")) },
                ),
            ),
        )
    }

    @Test
    fun `missing required is reported with the key as path`() {
        val err = JsonArgs.validate(schema, args("count" to kotlinx.serialization.json.JsonPrimitive(1)))
        assertEquals("value", err?.path)
        assertEquals("required", err?.expected)
    }

    @Test
    fun `additionalProperties false rejects unexpected keys`() {
        val err = JsonArgs.validate(schema, args("value" to kotlinx.serialization.json.JsonPrimitive(true), "extra" to kotlinx.serialization.json.JsonPrimitive(1)))
        assertEquals("extra", err?.path)
        assertEquals("additionalProperties:false", err?.expected)
    }

    @Test
    fun `type mismatches name the declared and the actual type`() {
        assertEquals("boolean", JsonArgs.validate(schema, args("value" to kotlinx.serialization.json.JsonPrimitive("yes")))?.expected)
        assertEquals("string", JsonArgs.validate(schema, args("value" to kotlinx.serialization.json.JsonPrimitive(true), "count" to kotlinx.serialization.json.JsonPrimitive("1")))?.actual)
        assertEquals("non-null", JsonArgs.validate(schema, args("value" to JsonNull))?.expected)
    }

    @Test
    fun `nested object and array item errors carry full paths`() {
        assertEquals("nested.k", JsonArgs.validate(schema, args("value" to kotlinx.serialization.json.JsonPrimitive(true), "nested" to buildJsonObject { }))?.path)
        assertEquals("items[1]", JsonArgs.validate(schema, args("value" to kotlinx.serialization.json.JsonPrimitive(true), "items" to buildJsonArray { add(JsonPrimitive2("a")); add(JsonPrimitive2(1)) }))?.path)
    }

    @Test
    fun `top level must be an object and nullable null is allowed`() {
        assertEquals("$", JsonArgs.validate(buildJsonObject { put("type", "string") }, args())?.path)
        assertNull(JsonArgs.validate(schema, args("value" to kotlinx.serialization.json.JsonPrimitive(true), "note" to JsonNull)))
        assertTrue(JsonArgs.isBoolean(kotlinx.serialization.json.JsonPrimitive(true)))
        assertFalse(JsonArgs.isBoolean(kotlinx.serialization.json.JsonPrimitive("true")))
    }

    // ── Aligner ────────────────────────────────────────────────────────────────

    private val toggle = ToolDescriptor(
        id = "mcode.local.device.toggle",
        namespace = "mcode.local.device",
        source = DescriptorOrigin.builtin("toggle", "1.0.0"),
        capability = "DEVICE_WRITE",
        inputSchema = schema,
        definitionHash = "sha256:toggle",
        requiredCapabilities = listOf("a11y.enabled"),
        risk = DescriptorRisk.write,
        consent = ConsentPolicy.per_call,
    )
    private val playOnly = toggle.copy(id = "mcode.local.device.playToggle", channelAllowlist = listOf(Channel.play))
    private val read = toggle.copy(id = "mcode.local.device.read", risk = DescriptorRisk.read, consent = ConsentPolicy.never, requiredCapabilities = emptyList())

    private fun assembly(vararg tools: ToolDescriptor, channel: Channel = Channel.sideload, epoch: Int = 17) = AssemblyPlan(
        assemblyId = "asm-9",
        selected = tools.map { it.id },
        capabilitySnapshotVersion = 17,
        channel = channel,
        slotGeneration = 42,
        protocolVersion = 3,
        planEpoch = epoch,
        descriptors = tools.associateBy { it.id },
    )

    private fun candidate(tool: String, args: JsonObject = buildJsonObject { put("value", true) }, consent: Boolean = true) =
        CandidateAction(toolId = tool, args = args, consentRequired = consent)

    private fun grantedLedger(tool: String, consentId: String) = ConsentLedger(
        ledgerId = "cl-1", runId = "run-1",
        entries = listOf(
            ConsentEntry(
                requestId = "cr-1", idempotencyKey = ConsentEntry.idempotencyKey("run-1", "n", tool, "{}"),
                scope = ConsentScope.one_shot, risk = ConsentRisk.write, ttlMs = 0,
                issuer = com.arox.agent.core.mcode.contract.ConsentIssuer.PlanGraph_user_confirm,
                state = ConsentState.granted, consumed = false, consentId = consentId,
            ),
        ),
    )

    @Test
    fun `all six checks pass for an assembled tool with a valid consent`() {
        val aligner = Aligner(RkConstants.DEFAULT)
        val check = aligner.align("al-1", "belief-1", "toggle", candidate(toggle.id), assembly(toggle), 17, grantedLedger(toggle.id, "cs-1"), true, consentId = "cs-1")
        assertTrue(check.checks.allOk())
        assertNull(check.acaCorrection)
        assertEquals(AlignmentCheck.RESULT_HINT_ONLY, check.result)
        assertNull(check.checks.firstFailingHint())
    }

    @Test
    fun `tool outside selected yields intent tool hint and SWITCH_TOOL`() {
        val check = Aligner().align("al-1", "belief-1", "toggle", candidate("mcode.local.device.wipe"), assembly(toggle), 17, null, false)
        assertFalse(check.checks.intentTool.ok)
        assertEquals(IntentConsistencyHint.INTENT_TOOL_MATCH, check.checks.firstFailingHint())
        assertEquals(AcaCorrection.SWITCH_TOOL, check.acaCorrection)
    }

    @Test
    fun `schema violation yields schema hint and FIX_ARGS`() {
        val check = Aligner().align("al-1", "belief-1", "toggle", candidate(toggle.id, buildJsonObject { put("value", "not_a_boolean") }), assembly(toggle), 17, grantedLedger(toggle.id, "cs-1"), true, "cs-1")
        assertFalse(check.checks.argsSchema.ok)
        assertEquals(IntentConsistencyHint.SCHEMA_HINT, check.checks.firstFailingHint())
        assertEquals(AcaCorrection.FIX_ARGS, check.acaCorrection)
    }

    @Test
    fun `capability is checked against the injected grant oracle`() {
        val check = Aligner(RkConstants.DEFAULT) { it == "shell.self" }
            .align("al-1", "belief-1", "toggle", candidate(toggle.id), assembly(toggle), 17, grantedLedger(toggle.id, "cs-1"), true, "cs-1")
        assertFalse(check.checks.capability.ok)
        assertEquals(IntentConsistencyHint.CAPABILITY_HINT, check.checks.firstFailingHint())
        assertEquals(AcaCorrection.ASK_CLARIFICATION, check.acaCorrection)
        assertTrue(Aligner(RkConstants.DEFAULT) { true }.align("al-1", "belief-1", "toggle", candidate(toggle.id), assembly(toggle), 17, grantedLedger(toggle.id, "cs-1"), true, "cs-1").checks.capability.ok)
    }

    @Test
    fun `channel allowlist rejects a play only tool on sideload`() {
        val check = Aligner().align("al-1", "belief-1", "toggle", candidate(playOnly.id), assembly(playOnly), 17, grantedLedger(playOnly.id, "cs-1"), true, "cs-1")
        assertFalse(check.checks.channel.ok)
        assertEquals(IntentConsistencyHint.CHANNEL_HINT, check.checks.firstFailingHint())
    }

    @Test
    fun `consent must come from the single ledger`() {
        val noLedger = Aligner().align("al-1", "belief-1", "toggle", candidate(toggle.id), assembly(toggle), 17, null, true)
        assertFalse(noLedger.checks.consent.ok)
        assertEquals(IntentConsistencyHint.CONSENT_HINT, noLedger.checks.firstFailingHint())
        val wrongId = Aligner().align("al-1", "belief-1", "toggle", candidate(toggle.id), assembly(toggle), 17, grantedLedger(toggle.id, "cs-1"), true, consentId = "cs-other")
        assertFalse(wrongId.checks.consent.ok)
        val readNoConsent = Aligner().align("al-1", "belief-1", "read", candidate(read.id, consent = false), assembly(read), 17, null, false)
        assertTrue(readNoConsent.checks.allOk())
    }

    @Test
    fun `slot and epoch mismatch yields slot hint`() {
        val check = Aligner().align("al-1", "belief-1", "toggle", candidate(toggle.id), assembly(toggle, epoch = 18), 17, grantedLedger(toggle.id, "cs-1"), true, "cs-1")
        assertFalse(check.checks.slot.ok)
        assertEquals(IntentConsistencyHint.SLOT_HINT, check.checks.firstFailingHint())
    }

    @Test
    fun `minimal plan delta strips actions and consent`() {
        val delta = com.arox.agent.core.mcode.contract.PlanDelta(
            planDeltaId = "pd-1", runId = "run-1", step = 1, planEpoch = 17, assemblyId = "asm-9",
            groundSnapshotRef = "gs-1", intent = "x", candidateActions = listOf(candidate(toggle.id)), consentRequired = true,
        )
        val minimal = AlignmentCheck.minimal(delta)
        assertTrue(minimal.candidateActions.isEmpty())
        assertFalse(minimal.consentRequired)
        assertEquals("x", minimal.intent)
    }
}
