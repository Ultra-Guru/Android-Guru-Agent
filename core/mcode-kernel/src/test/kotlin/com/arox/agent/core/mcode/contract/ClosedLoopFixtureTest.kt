package com.arox.agent.core.mcode.contract

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.plan.PlanDeltaValidator
import com.arox.agent.core.mcode.plan.ValidatorContext
import com.arox.agent.core.mcode.plan.ValidatorDecisionKind
import com.arox.agent.core.mcode.plan.ValidatorLayer
import com.arox.agent.core.mcode.stream.AdapterProfile
import com.arox.agent.core.mcode.stream.StreamAccumulator
import com.arox.agent.core.mcode.stream.StreamStatus
import com.arox.agent.core.mcode.stream.ThinkingBlocks
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RK-Spec 1.2.1 闭环契约夹具（Python `tests/run_all.py` 的移植，Q-07 续跑重放部分归 4-B，不在此列）：
 *
 * 1. 7 份 schema（类路径 `rk/schemas` 目录下的全部 JSON）：自身是 strict 对象 schema、required ⊆ properties、INV-01 无命名档位键；
 * 2. 样例实例：与 run_all.py SAMPLES 同款对象，`RkJson.strict` 编码 → 解码往返，且**每个被写出的键都声明在
 *    schema 的 properties 里**（等价于 `additionalProperties:false`）。`RkJson.strict` 的 explicitNulls=true 会把
 *    null 也写出来；schema 可能把该键声明为不可空（model_request.cognitive_context_ref）或根本没有该键
 *    （RunEvent.payload 是 schema 之外的可选字段），所以「键必须已声明」断言**跳过值为 JSON null 的键**；
 *    同时断言 schema 的每个 required 键都出现在序列化结果里；
 * 3. Q-01 流累积 / thinking 配对、Q-02 PlanDelta 三层校验的夹具级复述（完整矩阵见各自的专属测试）；
 * 4. C1 静态复核：schema JSON 键名不得出现注入 / 风险指标词表。
 *
 * 资源经类路径加载（main：`rk/schemas/`，test：`rk/`）。
 */
class ClosedLoopFixtureTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val schemaNames = listOf(
        "consent_ledger", "model_call_record", "model_request", "model_response", "plan_delta", "resume_bundle", "run_event",
    )

    private fun resourceText(path: String): String =
        javaClass.classLoader!!.getResourceAsStream(path)?.readBytes()?.decodeToString()
            ?: throw IllegalStateException("missing test resource $path")

    private fun parseObject(text: String): JsonObject = json.parseToJsonElement(text) as JsonObject

    private fun schemaText(name: String): String = resourceText("rk/schemas/$name.schema.json")

    private fun schema(name: String): JsonObject = parseObject(schemaText(name))

    private fun strings(el: JsonArray?): List<String> = el.orEmpty().map { it.jsonPrimitive.content }

    // ── 1. schema 自身 ──────────────────────────────────────────────────────────

    private fun checkSelfValid(name: String) {
        val s = schema(name)
        assertEquals("$name: type", "object", s["type"]!!.jsonPrimitive.content)
        assertFalse("$name: additionalProperties must be false (INV-01 护栏)", s["additionalProperties"]!!.jsonPrimitive.boolean)
        assertNotNull("$name: properties", s["properties"])
        assertTrue("$name: required must be an array", s["required"] is JsonArray)
        assertRequiredSubsetOfProperties("$name", s)
        val defs = s["\$defs"] as? JsonObject ?: return
        for ((defName, def) in defs) assertRequiredSubsetOfProperties("$name#$defName", def as JsonObject)
    }

    private fun assertRequiredSubsetOfProperties(label: String, node: JsonObject) {
        val props = (node["properties"] as? JsonObject)?.keys ?: return
        for (r in strings(node["required"] as? JsonArray)) {
            assertTrue("$label: required '$r' is not declared in properties", r in props)
        }
    }

    private fun checkNoTierKeys(name: String) {
        assertFalse("$name: INV-01 命中命名档位键", Inv01Guard.scanTextForTierKeys(schemaText(name)))
    }

    @Test
    fun `schema self valid consent_ledger`() = checkSelfValid("consent_ledger")

    @Test
    fun `schema self valid model_call_record`() = checkSelfValid("model_call_record")

    @Test
    fun `schema self valid model_request`() = checkSelfValid("model_request")

    @Test
    fun `schema self valid model_response`() = checkSelfValid("model_response")

    @Test
    fun `schema self valid plan_delta`() = checkSelfValid("plan_delta")

    @Test
    fun `schema self valid resume_bundle`() = checkSelfValid("resume_bundle")

    @Test
    fun `schema self valid run_event`() = checkSelfValid("run_event")

    @Test
    fun `INV-01 no tier keys consent_ledger`() = checkNoTierKeys("consent_ledger")

    @Test
    fun `INV-01 no tier keys model_call_record`() = checkNoTierKeys("model_call_record")

    @Test
    fun `INV-01 no tier keys model_request`() = checkNoTierKeys("model_request")

    @Test
    fun `INV-01 no tier keys model_response`() = checkNoTierKeys("model_response")

    @Test
    fun `INV-01 no tier keys plan_delta`() = checkNoTierKeys("plan_delta")

    @Test
    fun `INV-01 no tier keys resume_bundle`() = checkNoTierKeys("resume_bundle")

    @Test
    fun `INV-01 no tier keys run_event`() = checkNoTierKeys("run_event")

    @Test
    fun `schema plan delta stays in sync with PlanDeltaShape`() {
        val s = schema("plan_delta")
        assertEquals(PlanDeltaShape.planDelta.required.toSet(), strings(s["required"] as JsonArray).toSet())
        assertEquals(PlanDeltaShape.planDelta.props.keys, (s["properties"] as JsonObject).keys)
        val candidate = (s["\$defs"] as JsonObject)["CandidateAction"] as JsonObject
        assertEquals(PlanDeltaShape.candidateAction.required.toSet(), strings(candidate["required"] as JsonArray).toSet())
        assertEquals(PlanDeltaShape.candidateAction.props.keys, (candidate["properties"] as JsonObject).keys)
    }

    // ── 2. 样例实例（run_all.py SAMPLES） ──────────────────────────────────────

    /** Python `NULL_USAGE` 的 Kotlin 等价物：provider 未给 usage 时的唯一合法形态。 */
    private val nullUsage = RunUsage(usageComplete = false)

    private val modelRequestSample = ModelRequest(
        callId = "mc-1",
        runId = "run-1",
        step = 1,
        purpose = Purpose.PRIMARY,
        provider = "openai_like",
        modelActualId = "gpt-x",
        layout = ModelLayout(
            systemConstraintsRef = "rk://constraints/mcc@1",
            assemblyRef = "asm-9",
            planEpoch = 17,
            groundSnapshotRef = "gs-1",
            cognitiveContextRef = null,
            planDeltaSchemaRef = "rk://schema/plan_delta@1",
            dataEnvelopes = emptyList(),
        ),
        paramsFingerprint = ParamsFingerprint(
            temperature = JsonPrimitive("fixed_by_run"),
            topP = null,
            seedEffective = false,
            toolsHash = "sha256:abc",
        ),
        responseContract = ResponseContract(strictSchema = StrictSchema.NEGOTIATED, streaming = true),
    )

    private val modelResponseSample = ModelResponse(
        callId = "mc-1",
        contentBlocksRaw = JsonArray(emptyList()),
        toolCallsAssembled = listOf(
            ToolCall(index = 0, id = "call_A", name = "mcode.local.device.read", argumentsComplete = true, arguments = JsonPrimitive("{}")),
        ),
        finishReason = "tool_calls",
        runUsage = nullUsage,
        errorClass = null,
        truncated = false,
        thinkingSignaturePresent = false,
    )

    private val runEventSample = RunEvent(
        eventId = "rev-1",
        runId = "run-1",
        seq = 1,
        type = RunEventType.CANCEL,
        version = 8,
        reasonCode = "USER_CANCELLED",
        atStep = 17,
        payloadRef = null,
        supersedes = emptyList(),
        consentImpacting = true,
        recordedAt = "2026-12-05T09:12:03+08:00",
        payload = null,
    )

    private val consentLedgerSample = ConsentLedger(
        ledgerId = "cl-42",
        runId = "run-1",
        dirty = false,
        entries = listOf(
            ConsentEntry(
                requestId = "cr-42-07",
                idempotencyKey = listOf("run-1", "pn-07", "mcode.local.device.toggle", "sha256:args"),
                scope = ConsentScope.one_shot,
                risk = ConsentRisk.write,
                ttlMs = 60_000L,
                issuer = ConsentIssuer.PlanGraph_user_confirm,
                state = ConsentState.granted,
                consumed = false,
                consentId = "cs-73",
            ),
        ),
    )

    /** strict 编码 → strict 解码往返；再按 [node]（根或 $defs 子 schema）校验键集与 required。 */
    private fun <T> assertRoundTrip(schemaName: String, node: JsonObject, serializer: KSerializer<T>, obj: T): JsonObject {
        val text = RkJson.strict.encodeToString(serializer, obj)
        val back = RkJson.strict.decodeFromString(serializer, text)
        assertEquals("round-trip of $schemaName", obj, back)
        val element = RkJson.strict.parseToJsonElement(text) as JsonObject
        assertObjectMatchesSchema(schema(schemaName), node, element, schemaName)
        return element
    }

    private fun <T> assertRoundTrip(schemaName: String, serializer: KSerializer<T>, obj: T): JsonObject =
        assertRoundTrip(schemaName, schema(schemaName), serializer, obj)

    /** 等价于 additionalProperties:false：非 null 键必须已声明；required 键必须全部出现。 */
    private fun assertObjectMatchesSchema(root: JsonObject, node: JsonObject, element: JsonObject, label: String) {
        // 没有 properties 的节点是 schema 刻意的宽松对象（如 subgoals.items = {type: object}），不做键集约束
        val props = node["properties"] as? JsonObject ?: return
        for ((key, value) in element) {
            if (value is JsonNull) continue   // explicitNulls 写出的 null：见类注释
            assertNotNull("$label: key '$key' is not declared in schema properties", props[key])
            assertKeysDeclaredInSchema(props.getValue(key), value, root, "$label.$key")
        }
        for (r in strings(node["required"] as? JsonArray)) {
            assertTrue("$label: required '$r' missing in serialized object", r in element)
        }
    }

    private fun assertKeysDeclaredInSchema(node: JsonElement, element: JsonElement, root: JsonObject, path: String) {
        val schemaNode = resolveRef(node, root) ?: return
        when (element) {
            is JsonObject -> assertObjectMatchesSchema(root, schemaNode, element, path)
            is JsonArray -> {
                val items = schemaNode["items"] ?: return
                element.forEachIndexed { i, item -> assertKeysDeclaredInSchema(items, item, root, "$path[$i]") }
            }
            else -> Unit
        }
    }

    /** 解析 `{"$ref": "#/$defs/X"}`；非引用节点原样返回。 */
    private fun resolveRef(node: JsonElement, root: JsonObject): JsonObject? {
        val obj = node as? JsonObject ?: return null
        val ref = (obj["\$ref"] as? JsonPrimitive)?.content ?: return obj
        var cur: JsonElement = root
        for (part in ref.removePrefix("#/").split('/')) {
            cur = (cur as? JsonObject)?.get(part) ?: return null
        }
        return cur as? JsonObject
    }

    @Test
    fun `sample instance model_request`() {
        val element = assertRoundTrip("model_request", ModelRequest.serializer(), modelRequestSample)
        assertEquals("mcc@1", element["contract_version"]!!.jsonPrimitive.content)
        assertEquals(17, (element["layout"] as JsonObject)["plan_epoch"]!!.jsonPrimitive.int)
    }

    @Test
    fun `sample instance model_response`() {
        val element = assertRoundTrip("model_response", ModelResponse.serializer(), modelResponseSample)
        assertFalse(element["truncated"]!!.jsonPrimitive.boolean)
        assertTrue(element.containsKey("error_class"))     // required 且显式 null 落盘
    }

    @Test
    fun `sample instance run_event`() {
        // RunEvent 多一个 schema 之外的可选 payload 字段：样例里为 null，explicitNulls 会写出 "payload": null；
        // 键集断言跳过 null 值，所以不与 run_event.schema.json 冲突。
        val element = assertRoundTrip("run_event", RunEvent.serializer(), runEventSample)
        assertEquals("CANCEL", element["type"]!!.jsonPrimitive.content)
        assertTrue(element.containsKey("payload"))
        assertTrue(element["payload"] is JsonNull)
    }

    @Test
    fun `sample instance consent_ledger`() {
        val element = assertRoundTrip("consent_ledger", ConsentLedger.serializer(), consentLedgerSample)
        val entries = element["entries"] as JsonArray
        assertEquals(1, entries.size)
        assertEquals(4, ((entries[0] as JsonObject)["idempotency_key"] as JsonArray).size)
    }

    @Test
    fun `INV-05 null usage sample matches Python fixture and keeps all fields null`() {
        val pythonNullUsage = parseObject(
            """{"usage_complete": false, "usage_raw": null, "input_tokens": null, "output_tokens": null,
                "reasoning_tokens": null, "cache_tokens": null, "provider": null, "model_actual_id": null, "model_version": null}""",
        )
        assertTrue(nullUsage.obeysNullPolicy())
        val element = assertRoundTrip(
            "model_response",
            (schema("model_response")["\$defs"] as JsonObject).getValue("RunUsage") as JsonObject,
            RunUsage.serializer(),
            nullUsage,
        )
        assertEquals(pythonNullUsage, element)
        assertEquals(RunUsage.NOT_PROVIDED, RkJson.strict.decodeFromString(RunUsage.serializer(), element.toString()))
        // model_call_record 里的 RunUsage 定义与之逐字一致
        val mcrRunUsage = (schema("model_call_record")["\$defs"] as JsonObject).getValue("RunUsage")
        assertEquals((schema("model_response")["\$defs"] as JsonObject).getValue("RunUsage"), mcrRunUsage)
    }

    // ── 3. Q-01 流累积 / thinking 配对 ────────────────────────────────────────

    private fun streamFixture(): JsonObject = parseObject(resourceText("rk/stream_cases.json"))

    private fun runStream(c: JsonObject): com.arox.agent.core.mcode.stream.StreamResult {
        val acc = StreamAccumulator(AdapterProfile.fromJson(c["profile"] as JsonObject))
        for (chunk in c["chunks"] as JsonArray) acc.feed(chunk as JsonObject)
        acc.close(c["stream_end"]!!.jsonPrimitive.boolean)
        return acc.result()
    }

    @Test
    fun `Q-01 stream cases reproduce expected statuses`() {
        val cases = streamFixture()["cases"] as JsonArray
        assertEquals(3, cases.size)
        val statuses = mutableListOf<String>()
        for (c in cases) {
            val case = c as JsonObject
            val name = case["name"]!!.jsonPrimitive.content
            val r = runStream(case)
            assertEquals("Q-01 $name", case["expected"]!!.jsonPrimitive.content, r.status.name)
            statuses += r.status.name
            if (r.status == StreamStatus.PASS) {
                assertEquals(2, r.toolCalls.size)
                assertTrue(r.toolCalls.all { it.argumentsComplete })
            }
            if (name == "openai_like_normal_late_id") {
                assertEquals("call_A", r.toolCalls[0].id)                      // id 迟到回填
                assertTrue(r.runUsage.usageComplete)
                // 与 run_all.py 的 dict 相等同语义（键序无关）：usage_raw 原样透传
                assertEquals(
                    parseObject("""{"prompt_tokens": 10, "completion_tokens": 5}"""),
                    r.runUsage.usageRaw,
                )
            }
            if (name == "out_of_order_index") {
                assertEquals(listOf(0, 1), r.toolCalls.map { it.index })
                assertEquals("stop", r.finishReason)
            }
            if (name == "truncated_no_termination") {
                assertEquals("NO_TERMINATION_SIGNAL", r.reason)
            }
        }
        assertEquals(listOf("PASS", "PASS", "TRUNCATED"), statuses)
    }

    @Test
    fun `Q-01 thinking and pairing checks`() {
        val payload = streamFixture()["anthropic_blocks"] as JsonObject
        val checks = ThinkingBlocks.verifyAnthropic(payload)
        assertTrue(checks.signatureByteIdentical)
        assertTrue(checks.signatureNeverModified)
        assertTrue(checks.wholeBlockDropped)
        assertTrue(checks.toolUseResultPairing)
        assertEquals(payload["expected_signature"]!!.jsonPrimitive.content, checks.droppedSignature)
    }

    // ── 3. Q-02 PlanDelta 三层校验 ─────────────────────────────────────────────

    @Test
    fun `Q-02 valid delta passes and strict round-trips within plan_delta schema`() {
        val fx = parseObject(resourceText("rk/invalid_plan_deltas.json"))
        val ctxObj = fx["context"] as JsonObject
        val ctx = ValidatorContext(
            assemblySelected = strings(ctxObj["assembly_selected"] as JsonArray).toSet(),
            deviceEpoch = ctxObj["device_epoch"]!!.jsonPrimitive.int,
            argConstraints = (ctxObj["arg_constraints"] as JsonObject).mapValues { (_, v) ->
                (v as JsonObject).mapValues { (_, t) -> t.jsonPrimitive.content }
            },
            consentLedger = (ctxObj["consent_ledger"] as JsonObject).mapValues { (_, v) -> v.jsonPrimitive.content },
            budgetLeft = ctxObj["budget_left"]!!.jsonPrimitive.int,
            channelAllowlist = strings(ctxObj["channel_allowlist"] as JsonArray),
        )
        val base = fx["valid_delta"] as JsonObject
        assertEquals(ValidatorDecisionKind.PASS, PlanDeltaValidator.validate(base, ctx).decision)

        val typed = PlanDeltaValidator.parse(base)
        assertNotNull(typed)
        assertRoundTrip("plan_delta", PlanDelta.serializer(), typed!!)

        for (c in fx["cases"] as JsonArray) {
            val case = c as JsonObject
            val name = case["name"]!!.jsonPrimitive.content
            val delta = JsonObject(base + (case["patch"] as JsonObject))
            val d = PlanDeltaValidator.validate(delta, ctx)
            assertNotEquals("Q-02 $name: must not PASS", ValidatorDecisionKind.PASS, d.decision)
            assertEquals("Q-02 $name: layer", ValidatorLayer.valueOf(case["expected_layer"]!!.jsonPrimitive.content), d.layer)
            if (case["inv01_hit"]?.let { it.jsonPrimitive.boolean } == true) {
                assertTrue("Q-02 $name: inv01_hit", d.inv01Hit)
            }
        }
    }

    // ── 4. C1 静态复核 ─────────────────────────────────────────────────────────

    @Test
    fun `C1 no injection metrics in schema keys`() {
        val bad = setOf("asr", "bu", "ua", "jailbreak", "risk_score", "sanitizer", "attack_detect", "injection_score", "prompt_guard")
        val hits = mutableListOf<String>()
        for (name in schemaNames) {
            collectKeys(schema(name), bad, hits, name)
        }
        assertTrue("C1 hits: $hits", hits.isEmpty())
    }

    private fun collectKeys(element: JsonElement, bad: Set<String>, hits: MutableList<String>, label: String) {
        when (element) {
            is JsonObject -> for ((k, v) in element) {
                if (k.lowercase() in bad) hits += "$label:key=$k"
                collectKeys(v, bad, hits, label)
            }
            is JsonArray -> for (v in element) collectKeys(v, bad, hits, label)
            else -> Unit
        }
    }

    @Test
    fun `all seven schemas are present on the classpath`() {
        assertEquals(7, schemaNames.size)
        assertEquals(7, schemaNames.map { schema(it)["type"]!!.jsonPrimitive.content }.count { it == "object" })
    }
}
