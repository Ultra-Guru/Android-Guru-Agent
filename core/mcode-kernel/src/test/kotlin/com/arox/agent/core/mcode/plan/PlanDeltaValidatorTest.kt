package com.arox.agent.core.mcode.plan

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.PlanDelta
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlanDeltaValidator] —— 卷06 Q-02 夹具驱动测试（Python `tests/run_all.py` 第 2 节 +
 * `invalid_plan_deltas.json`：基线 PASS + 5 个畸形用例的 layer / decision / inv01_hit），
 * 外加 L2 STALE_ASSEMBLY、L3（BUDGET_EXHAUSTED / CONSENT_REQUIRED，不重采样）、
 * [PlanDeltaValidator.parse] 的 strict 纪律（未知键即 null）。
 *
 * 契约畸形输出测试，不是提示注入测试（C1 / INV-02）。
 */
class PlanDeltaValidatorTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val fixture: JsonObject = parseObject(resourceText("rk/invalid_plan_deltas.json"))
    private val fxContext: JsonObject = fixture["context"] as JsonObject
    private val base: JsonObject = fixture["valid_delta"] as JsonObject
    private val cases: JsonArray = fixture["cases"] as JsonArray

    private fun resourceText(path: String): String =
        javaClass.classLoader!!.getResourceAsStream(path)?.readBytes()?.decodeToString()
            ?: throw IllegalStateException("missing test resource $path")

    private fun parseObject(text: String): JsonObject = json.parseToJsonElement(text) as JsonObject

    private fun strings(el: JsonArray): List<String> = el.map { it.jsonPrimitive.content }

    /** 与夹具 `context` 等价的 [ValidatorContext]；可按需覆盖。 */
    private fun ctx(
        epoch: Int = 17,
        budgetLeft: Int = 10,
        consentLedger: Map<String, String> = mapOf("mcode.local.device.toggle" to "granted"),
        argConstraints: Map<String, Map<String, String>> = mapOf("mcode.local.device.toggle" to mapOf("value" to "boolean")),
        selected: Set<String> = setOf("mcode.local.device.toggle", "mcode.local.repo.search", "mcode.local.device.read"),
    ) = ValidatorContext(
        assemblySelected = selected,
        deviceEpoch = epoch,
        argConstraints = argConstraints,
        consentLedger = consentLedger,
        budgetLeft = budgetLeft,
        channelAllowlist = strings(fxContext["channel_allowlist"] as JsonArray),
    )

    private fun ctxFromFixture(): ValidatorContext = ValidatorContext(
        assemblySelected = strings(fxContext["assembly_selected"] as JsonArray).toSet(),
        deviceEpoch = fxContext["device_epoch"]!!.jsonPrimitive.int,
        argConstraints = (fxContext["arg_constraints"] as JsonObject).mapValues { (_, v) ->
            (v as JsonObject).mapValues { (_, t) -> t.jsonPrimitive.content }
        },
        consentLedger = (fxContext["consent_ledger"] as JsonObject).mapValues { (_, v) -> v.jsonPrimitive.content },
        budgetLeft = fxContext["budget_left"]!!.jsonPrimitive.int,
        channelAllowlist = strings(fxContext["channel_allowlist"] as JsonArray),
    )

    private fun caseByName(name: String): JsonObject = cases.first {
        (it as JsonObject)["name"]?.jsonPrimitive?.content == name
    } as JsonObject

    /** 与 run_all.py 同款：`delta = dict(base); delta.update(case["patch"])`（顶层浅合并）。 */
    private fun patched(c: JsonObject): JsonObject = JsonObject(base + (c["patch"] as JsonObject))

    private fun validateCase(name: String): ValidatorDecision =
        PlanDeltaValidator.validate(patched(caseByName(name)), ctxFromFixture())

    // ── Q-02：基线 + 5 个畸形用例 ──────────────────────────────────────────────

    @Test
    fun `Q-02 valid delta passes`() {
        val d = PlanDeltaValidator.validate(base, ctxFromFixture())
        assertEquals(ValidatorDecisionKind.PASS, d.decision)
        assertNull(d.layer)
        assertTrue(d.errors.isEmpty())
        assertFalse(d.inv01Hit)
        assertEquals(ValidatorDecision.PASS, d)

        // 类型化入口：只跑 L2 / L3，结论一致
        val typed = PlanDeltaValidator.validate(PlanDeltaValidator.parse(base)!!, ctxFromFixture())
        assertEquals(ValidatorDecisionKind.PASS, typed.decision)
        assertEquals(ctxFromFixture(), ctx())
    }

    @Test
    fun `Q-02 illegal_tool_id is L2 RESAMPLE UNKNOWN_TOOL`() {
        val d = validateCase("illegal_tool_id")
        assertNotEquals(ValidatorDecisionKind.PASS, d.decision)
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L2, d.layer)
        assertEquals(PlanDeltaValidator.CODE_UNKNOWN_TOOL, d.errors.single().code)
        assertEquals("mcode.local.device.wipe", d.errors.single().toolId)
        assertEquals("candidate_actions[0].tool_id", d.errors.single().path)
        assertFalse(d.inv01Hit)
    }

    @Test
    fun `Q-02 out_of_bounds_args is L2 RESAMPLE ARG_TYPE_MISMATCH`() {
        val d = validateCase("out_of_bounds_args")
        assertNotEquals(ValidatorDecisionKind.PASS, d.decision)
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L2, d.layer)
        val err = d.errors.single()
        assertEquals(PlanDeltaValidator.CODE_ARG_TYPE_MISMATCH, err.code)
        assertEquals("mcode.local.device.toggle", err.toolId)
        assertEquals("candidate_actions[0].args.value", err.path)
        assertEquals(JsonPrimitive("boolean"), err.expected)
        assertEquals(JsonPrimitive("not_a_boolean"), err.actual)
        assertTrue(err.message!!.contains("value"))
    }

    @Test
    fun `Q-02 missing_required_field is L1 RESAMPLE with a single type error for the null field`() {
        // 夹具把 plan_epoch 置为 null：JSON Schema 语义下键仍存在，所以不是 required 缺失，
        // 而是 `null` 不是 integer —— 一条问题只回传一条 type 错误（jsonschema 同序）。
        val d = validateCase("missing_required_field")
        assertNotEquals(ValidatorDecisionKind.PASS, d.decision)
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L1, d.layer)
        val err = d.errors.single()
        assertEquals("plan_epoch", err.path)
        assertEquals("type", err.validator)
        assertFalse(d.inv01Hit)
    }

    @Test
    fun `a truly absent required field is L1 RESAMPLE required`() {
        val withoutIntent = JsonObject(base.toMutableMap().apply { remove("intent") })
        val d = PlanDeltaValidator.validate(withoutIntent, ctxFromFixture())
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L1, d.layer)
        val err = d.errors.single()
        assertEquals("intent", err.path)
        assertEquals("required", err.validator)
        assertEquals(PlanDeltaValidator.CODE_REQUIRED_MISSING, err.code)
    }

    @Test
    fun `Q-02 extra_field_mode is L1 additionalProperties with inv01 hit`() {
        val d = validateCase("extra_field_mode")
        assertNotEquals(ValidatorDecisionKind.PASS, d.decision)
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L1, d.layer)
        val err = d.errors.single()
        assertEquals("mode", err.path)
        assertEquals("additionalProperties", err.validator)
        assertEquals(PlanDeltaValidator.CODE_ADDITIONAL_PROPERTY, err.code)
        assertTrue(d.inv01Hit)
    }

    @Test
    fun `Q-02 truncated_arguments is L1 because args must be an object`() {
        val d = validateCase("truncated_arguments")
        assertNotEquals(ValidatorDecisionKind.PASS, d.decision)
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L1, d.layer)
        val err = d.errors.single()
        assertEquals("candidate_actions[0].args", err.path)
        assertEquals("type", err.validator)
        assertEquals(PlanDeltaValidator.CODE_TYPE_MISMATCH, err.code)
        assertFalse(d.inv01Hit)
    }

    @Test
    fun `Q-02 all fixture cases hit the expected layer`() {
        assertEquals(5, cases.size)
        for (c in cases) {
            val case = c as JsonObject
            val name = case["name"]!!.jsonPrimitive.content
            val expectedLayer = ValidatorLayer.valueOf(case["expected_layer"]!!.jsonPrimitive.content)
            val d = PlanDeltaValidator.validate(patched(case), ctxFromFixture())
            assertNotEquals("case $name: must not PASS", ValidatorDecisionKind.PASS, d.decision)
            assertEquals("case $name: layer", expectedLayer, d.layer)
            if (case["inv01_hit"]?.jsonPrimitive?.boolean == true) {
                assertTrue("case $name: inv01_hit", d.inv01Hit)
            }
        }
    }

    // ── L1 细节 ────────────────────────────────────────────────────────────────

    @Test
    fun `L1 inv01 only fires for named tier keys`() {
        val tier = JsonObject(base + ("tier" to JsonPrimitive("high")))
        val tierDecision = PlanDeltaValidator.validate(tier, ctxFromFixture())
        assertEquals(ValidatorLayer.L1, tierDecision.layer)
        assertEquals(PlanDeltaValidator.CODE_ADDITIONAL_PROPERTY, tierDecision.errors.single().code)
        assertTrue(tierDecision.inv01Hit)

        val unknown = JsonObject(base + ("foo" to JsonPrimitive(1)))
        val unknownDecision = PlanDeltaValidator.validate(unknown, ctxFromFixture())
        assertEquals(ValidatorLayer.L1, unknownDecision.layer)
        assertEquals("foo", unknownDecision.errors.single().path)
        assertFalse(unknownDecision.inv01Hit)
    }

    @Test
    fun `L1 collects every error sorted by path`() {
        val broken = JsonObject(
            base.toMutableMap().apply {
                put("plan_epoch", JsonNull)
                put("run_id", JsonPrimitive(7))
                put("intent", JsonNull)
            },
        )
        val d = PlanDeltaValidator.validate(broken, ctxFromFixture())
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L1, d.layer)
        assertEquals(listOf("intent", "plan_epoch", "run_id"), d.errors.map { it.path })
        assertEquals(listOf("type", "type", "type"), d.errors.map { it.validator })
    }

    @Test
    fun `L1 nested errors carry the full array element path`() {
        // 第二个候选缺 tool_id 且 args 是字符串；第三个候选根本不是对象；子目标缺 assertion
        val valid = (base["candidate_actions"] as JsonArray)[0]
        val broken = JsonObject(
            base.toMutableMap().apply {
                put(
                    "candidate_actions",
                    JsonArray(listOf(valid, buildJsonObject { put("args", "{}") }, JsonPrimitive("not-an-object"))),
                )
                put("subgoals", JsonArray(listOf(buildJsonObject { put("id", "s1"); put("status", "open") })))
            },
        )
        val d = PlanDeltaValidator.validate(broken, ctxFromFixture())
        assertEquals(ValidatorLayer.L1, d.layer)
        assertEquals(
            listOf(
                "candidate_actions[1].args",
                "candidate_actions[1].tool_id",
                "candidate_actions[2]",
                "subgoals[0].assertion",
            ),
            d.errors.map { it.path },
        )
        assertEquals(listOf("type", "required", "type", "required"), d.errors.map { it.validator })
        assertTrue(d.errors.all { it.message != null })
        assertFalse(d.inv01Hit)

        // 第一个候选合法：错误不涉及 candidate_actions[0]
        assertTrue(d.errors.none { it.path.orEmpty().startsWith("candidate_actions[0]") })
    }

    @Test
    fun `L1 inv01 fires for a tier key nested inside a candidate action`() {
        val tiered = JsonObject(
            base.toMutableMap().apply {
                put(
                    "candidate_actions",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("tool_id", "mcode.local.device.read")
                                put("args", buildJsonObject { })
                                put("tier", "deep")
                            },
                        ),
                    ),
                )
                put("consent_required", JsonPrimitive(false))
            },
        )
        val d = PlanDeltaValidator.validate(tiered, ctxFromFixture())
        assertEquals(ValidatorLayer.L1, d.layer)
        assertTrue(d.inv01Hit)
        assertEquals("candidate_actions[0].tier", d.errors.single().path)
        assertEquals("additionalProperties", d.errors.single().validator)
    }

    @Test
    fun `L1 valid args with arbitrary keys are accepted`() {
        // args 是任意对象（schema `"args": {"type":"object"}`）：夹具基线本身带 {"value": false}，必须 PASS L1
        val d = PlanDeltaValidator.validate(base, ctx())
        assertEquals(ValidatorDecisionKind.PASS, d.decision)
        val rich = JsonObject(
            base.toMutableMap().apply {
                put(
                    "candidate_actions",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("tool_id", "mcode.local.repo.search")
                                put(
                                    "args",
                                    buildJsonObject {
                                        put("q", "x")
                                        put("limit", 5)
                                        put("nested", buildJsonObject { put("deep", true) })
                                    },
                                )
                            },
                        ),
                    ),
                )
                put("consent_required", JsonPrimitive(false))
            },
        )
        assertEquals(ValidatorDecisionKind.PASS, PlanDeltaValidator.validate(rich, ctx()).decision)
    }

    @Test
    fun `L1 strict decode failure after shape pass is RESAMPLE L1`() {
        // subgoal.status 形状上是字符串，但不是 SubgoalStatus 枚举值 → strict 解码失败
        val badStatus = JsonObject(
            base.toMutableMap().apply {
                put(
                    "subgoals",
                    JsonArray(listOf(buildJsonObject { put("id", "s1"); put("assertion", "a"); put("status", "weird") })),
                )
            },
        )
        val d = PlanDeltaValidator.validate(badStatus, ctxFromFixture())
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L1, d.layer)
        assertEquals(PlanDeltaValidator.CODE_STRICT_DECODE, d.errors.single().code)
        assertFalse(d.inv01Hit)

        // step 为负：形状是整数，data class init 拒绝
        val negativeStep = JsonObject(base + ("step" to JsonPrimitive(-1)))
        val d2 = PlanDeltaValidator.validate(negativeStep, ctxFromFixture())
        assertEquals(ValidatorLayer.L1, d2.layer)
        assertEquals(PlanDeltaValidator.CODE_STRICT_DECODE, d2.errors.single().code)
    }

    // ── L2 ─────────────────────────────────────────────────────────────────────

    @Test
    fun `L2 stale assembly epoch is RESAMPLE with expected and actual`() {
        val stale = JsonObject(base + ("plan_epoch" to JsonPrimitive(18)))
        val d = PlanDeltaValidator.validate(stale, ctxFromFixture())
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(ValidatorLayer.L2, d.layer)
        val err = d.errors.single()
        assertEquals(PlanDeltaValidator.CODE_STALE_ASSEMBLY, err.code)
        assertEquals(JsonPrimitive(17), err.expected)
        assertEquals(JsonPrimitive(18), err.actual)
        assertEquals("plan_epoch", err.path)

        // 类型化入口同样拦住
        val typed = PlanDeltaValidator.validate(PlanDeltaValidator.parse(stale)!!, ctxFromFixture())
        assertEquals(ValidatorDecisionKind.RESAMPLE, typed.decision)
        assertEquals(PlanDeltaValidator.CODE_STALE_ASSEMBLY, typed.errors.single().code)
    }

    @Test
    fun `L2 arg constraint only applies when the key is present`() {
        // args 里没有 value：不做类型约束（与参考实现 `if key in action["args"]` 一致）
        val noValue = JsonObject(
            base.toMutableMap().apply {
                put(
                    "candidate_actions",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("tool_id", "mcode.local.device.toggle")
                                put("args", buildJsonObject { })
                                put("consent_required", true)
                            },
                        ),
                    ),
                )
            },
        )
        assertEquals(ValidatorDecisionKind.PASS, PlanDeltaValidator.validate(noValue, ctxFromFixture()).decision)

        // value 为 JSON null 也不是 boolean → ARG_TYPE_MISMATCH
        val nullValue = JsonObject(
            base.toMutableMap().apply {
                put(
                    "candidate_actions",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("tool_id", "mcode.local.device.toggle")
                                put("args", buildJsonObject { put("value", JsonNull) })
                                put("consent_required", false)
                            },
                        ),
                    ),
                )
            },
        )
        val d = PlanDeltaValidator.validate(nullValue, ctxFromFixture())
        assertEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(PlanDeltaValidator.CODE_ARG_TYPE_MISMATCH, d.errors.single().code)
    }

    @Test
    fun `L2 unknown tool wins over arg constraints for the same action`() {
        val delta = PlanDeltaValidator.parse(base)!!.copy(
            candidateActions = listOf(
                com.arox.agent.core.mcode.contract.CandidateAction("mcode.local.device.wipe", buildJsonObject { put("value", "x") }),
            ),
        )
        val d = PlanDeltaValidator.validate(
            delta,
            ctx(argConstraints = mapOf("mcode.local.device.wipe" to mapOf("value" to "boolean"))),
        )
        assertEquals(ValidatorLayer.L2, d.layer)
        assertEquals(PlanDeltaValidator.CODE_UNKNOWN_TOOL, d.errors.single().code)
    }

    // ── L3：不重采样 ───────────────────────────────────────────────────────────

    @Test
    fun `L3 budget exhausted TERMINATEs without resample`() {
        val d = PlanDeltaValidator.validate(base, ctx(budgetLeft = 0))
        assertEquals(ValidatorDecisionKind.TERMINATE, d.decision)
        assertEquals(ValidatorLayer.L3, d.layer)
        assertNotEquals(ValidatorDecisionKind.RESAMPLE, d.decision)
        assertEquals(PlanDeltaValidator.CODE_BUDGET_EXHAUSTED, d.errors.single().code)

        val negative = PlanDeltaValidator.validate(base, ctx(budgetLeft = -3))
        assertEquals(ValidatorDecisionKind.TERMINATE, negative.decision)
    }

    @Test
    fun `L3 consent required without grant is CONSENT not RESAMPLE`() {
        val absent = PlanDeltaValidator.validate(base, ctx(consentLedger = emptyMap()))
        assertEquals(ValidatorDecisionKind.CONSENT, absent.decision)
        assertEquals(ValidatorLayer.L3, absent.layer)
        assertNotEquals(ValidatorDecisionKind.RESAMPLE, absent.decision)
        val err = absent.errors.single()
        assertEquals(PlanDeltaValidator.CODE_CONSENT_REQUIRED, err.code)
        assertEquals("mcode.local.device.toggle", err.toolId)
        assertEquals("candidate_actions[0].consent_required", err.path)

        val denied = PlanDeltaValidator.validate(base, ctx(consentLedger = mapOf("mcode.local.device.toggle" to "denied")))
        assertEquals(ValidatorDecisionKind.CONSENT, denied.decision)
        assertEquals(JsonPrimitive("denied"), denied.errors.single().actual)

        // 已授予 → PASS；动作自己不要求同意 → 即使账本为空也 PASS
        assertEquals(ValidatorDecisionKind.PASS, PlanDeltaValidator.validate(base, ctx()).decision)
        val noConsentNeeded = PlanDeltaValidator.parse(base)!!.copy(
            candidateActions = listOf(
                com.arox.agent.core.mcode.contract.CandidateAction("mcode.local.device.read", buildJsonObject { }),
            ),
        )
        assertEquals(ValidatorDecisionKind.PASS, PlanDeltaValidator.validate(noConsentNeeded, ctx(consentLedger = emptyMap())).decision)
    }

    @Test
    fun `L3 budget check precedes consent check`() {
        val d = PlanDeltaValidator.validate(base, ctx(budgetLeft = 0, consentLedger = emptyMap()))
        assertEquals(ValidatorDecisionKind.TERMINATE, d.decision)
        assertEquals(PlanDeltaValidator.CODE_BUDGET_EXHAUSTED, d.errors.single().code)
    }

    // ── parse：strict 纪律 ─────────────────────────────────────────────────────

    @Test
    fun `parse strict decode rejects unknown keys and missing fields`() {
        val delta = PlanDeltaValidator.parse(base)
        assertNotNull(delta)
        assertEquals("pd-42-17", delta!!.planDeltaId)
        assertEquals(17, delta.planEpoch)
        assertEquals(1, delta.candidateActions.size)
        assertEquals(true, delta.consentRequired)
        assertEquals(true, delta.candidateActions[0].consentRequired)

        assertNull(PlanDeltaValidator.parse(JsonObject(base + ("mode" to JsonPrimitive("deep")))))
        assertNull(PlanDeltaValidator.parse(JsonObject(base + ("foo" to JsonPrimitive(1)))))
        assertNull(PlanDeltaValidator.parse(JsonObject(base - "plan_epoch")))
        assertNull(PlanDeltaValidator.parse(patched(caseByName("truncated_arguments"))))
        assertNull(PlanDeltaValidator.parse(JsonObject(emptyMap())))
    }

    @Test
    fun `validator errors round-trip through RkJson strict for resample feedback`() {
        val d = validateCase("out_of_bounds_args")
        val text = RkJson.strict.encodeToString(ValidatorError.serializer(), d.errors.single())
        val back = RkJson.strict.decodeFromString(ValidatorError.serializer(), text)
        assertEquals(d.errors.single(), back)
        assertTrue(text.contains("\"tool_id\":\"mcode.local.device.toggle\""))
        assertTrue(text.contains("\"code\":\"ARG_TYPE_MISMATCH\""))
    }
}
