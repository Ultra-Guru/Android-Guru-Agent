package com.arox.agent.core.mcode.stream

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [StreamAccumulator] / [AdapterProfile] / [ThinkingBlocks] —— 卷06 Q-01 夹具驱动测试
 * （Python `tests/run_all.py` 第 3 节 + `stream_cases.json` 的同款断言），外加边界补充：
 * ID_CONFLICT、ARGUMENTS_INCOMPLETE、迟到 id 冲突、显式流结束、Anthropic content_blocks 流、
 * 字段名只来自档案、finish 不比较枚举。
 *
 * 契约畸形 / 协议一致性测试，不是提示注入测试（C1）。夹具经类路径加载（`rk/stream_cases.json`）。
 */
class StreamAccumulatorTest {

    // json 必须先于 fixture 初始化：属性初始化按声明顺序执行，fixture 解析依赖 json。
    private val json = Json { ignoreUnknownKeys = true }
    private val fixture: JsonObject = parseObject(resourceText("rk/stream_cases.json"))
    private val cases: JsonArray = fixture["cases"] as JsonArray

    // ── 夹具加载 ───────────────────────────────────────────────────────────────

    private fun resourceText(path: String): String =
        javaClass.classLoader!!.getResourceAsStream(path)?.readBytes()?.decodeToString()
            ?: throw IllegalStateException("missing test resource $path")

    private fun parseObject(text: String): JsonObject = json.parseToJsonElement(text) as JsonObject

    private fun caseByName(name: String): JsonObject = cases.first {
        (it as JsonObject)["name"]?.jsonPrimitive?.content == name
    } as JsonObject

    private fun runCase(c: JsonObject): StreamResult {
        val profile = AdapterProfile.fromJson(c["profile"] as JsonObject)
        val acc = StreamAccumulator(profile)
        for (chunk in c["chunks"] as JsonArray) acc.feed(chunk as JsonObject)
        acc.close(c["stream_end"]!!.jsonPrimitive.boolean)
        return acc.result()
    }

    private fun openAiProfile(): AdapterProfile =
        AdapterProfile.fromJson((cases[0] as JsonObject)["profile"] as JsonObject)

    private fun openAiChunks(vararg chunks: JsonObject): StreamAccumulator =
        StreamAccumulator(openAiProfile()).also { acc -> chunks.forEach(acc::feed) }

    /** 构造一片 OpenAI 风格 tool_calls chunk（字段名即夹具档案里的字段名）。 */
    private fun toolCallChunk(index: Int, id: String?, name: String?, args: String?): JsonObject = buildJsonObject {
        put(
            "choices",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put(
                            "delta",
                            buildJsonObject {
                                put(
                                    "tool_calls",
                                    JsonArray(
                                        listOf(
                                            buildJsonObject {
                                                put("index", index)
                                                id?.let { put("id", it) }
                                                (name ?: args)?.let {
                                                    put(
                                                        "function",
                                                        buildJsonObject {
                                                            name?.let { n -> put("name", n) }
                                                            args?.let { a -> put("arguments", a) }
                                                        },
                                                    )
                                                }
                                            },
                                        ),
                                    ),
                                )
                            },
                        )
                        put("finish_reason", JsonNull)
                    },
                ),
            ),
        )
    }

    private fun finishChunk(reason: String?): JsonObject = buildJsonObject {
        put("choices", JsonArray(listOf(buildJsonObject { put("finish_reason", reason?.let { JsonPrimitive(it) } ?: JsonNull) })))
    }

    // ── Q-01：夹具三条流 ───────────────────────────────────────────────────────

    @Test
    fun `Q-01 stream openai_like_normal_late_id`() {
        val r = runCase(caseByName("openai_like_normal_late_id"))
        assertEquals(StreamStatus.PASS, r.status)
        assertNull(r.reason)
        assertEquals(2, r.toolCalls.size)
        assertTrue(r.toolCalls.all { it.argumentsComplete })

        // id 迟到回填：第一片没有 id，第二片才给 call_A
        assertEquals("call_A", r.toolCalls[0].id)
        assertEquals("mcode.local.device.toggle", r.toolCalls[0].name)
        assertEquals(parseObject("{\"value\":false}"), r.toolCalls[0].arguments)
        assertEquals("call_B", r.toolCalls[1].id)
        assertEquals("mcode.local.repo.search", r.toolCalls[1].name)
        assertEquals(parseObject("{\"q\":\"x\"}"), r.toolCalls[1].arguments)
        assertEquals(listOf(0, 1), r.toolCalls.map { it.index })

        // usage 原样透传，细分字段不估算（INV-05 / S-23）
        assertTrue(r.runUsage.usageComplete)
        assertEquals(parseObject("{\"prompt_tokens\":10,\"completion_tokens\":5}"), r.runUsage.usageRaw)
        assertNull(r.runUsage.inputTokens)
        assertNull(r.runUsage.outputTokens)
        assertNull(r.runUsage.reasoningTokens)
        assertNull(r.runUsage.cacheTokens)
        assertEquals("openai_like", r.runUsage.provider)
        assertTrue(r.runUsage.obeysNullPolicy())

        // finish 不比较枚举：provider 给什么记什么
        assertEquals("tool_calls", r.finishReason)
        assertFalse(r.thinkingSignaturePresent)
        assertTrue(r.thinkingSignaturesVerbatim.isEmpty())
        assertTrue(r.errors.isEmpty())
        assertFalse(r.truncatedFlag())

        val response = r.toModelResponse("mc-1")
        assertFalse(response.truncated)
        assertEquals(2, response.toolCallsAssembled.size)
        assertTrue(response.dispatchable())
        assertNull(response.errorClass)
    }

    @Test
    fun `Q-01 stream out_of_order_index`() {
        val r = runCase(caseByName("out_of_order_index"))
        assertEquals(StreamStatus.PASS, r.status)
        assertEquals(2, r.toolCalls.size)
        assertTrue(r.toolCalls.all { it.argumentsComplete })
        assertEquals(listOf(0, 1), r.toolCalls.map { it.index })   // 按 index 定序，不按到达顺序
        assertEquals("call_A", r.toolCalls[0].id)
        assertEquals("mcode.local.device.read", r.toolCalls[0].name)
        assertEquals("stop", r.finishReason)                         // finish 不硬编码枚举
        assertFalse(r.runUsage.usageComplete)                       // 没有 usage 片段
        assertNull(r.runUsage.usageRaw)
    }

    @Test
    fun `Q-01 stream truncated_no_termination`() {
        val r = runCase(caseByName("truncated_no_termination"))
        assertEquals(StreamStatus.TRUNCATED, r.status)
        assertEquals(StreamResult.REASON_NO_TERMINATION_SIGNAL, r.reason)
        assertTrue(r.toolCalls.isEmpty())
        assertTrue(r.truncatedFlag())

        val response = r.toModelResponse("mc-1")
        assertTrue(response.truncated)
        assertTrue(response.toolCallsAssembled.isEmpty())
        assertFalse(response.dispatchable())
    }

    @Test
    fun `Q-01 all fixture cases match expected status`() {
        assertEquals(3, cases.size)
        for (c in cases) {
            val case = c as JsonObject
            val name = case["name"]!!.jsonPrimitive.content
            val r = runCase(case)
            assertEquals("case $name", StreamStatus.valueOf(case["expected"]!!.jsonPrimitive.content), r.status)
            if (r.status == StreamStatus.PASS) {
                assertEquals("case $name: two calls assembled", 2, r.toolCalls.size)
                assertTrue("case $name: arguments_complete", r.toolCalls.all { it.argumentsComplete })
            }
        }
    }

    @Test
    fun `Q-01 thinking and pairing checks`() {
        val payload = fixture["anthropic_blocks"] as JsonObject
        val checks = ThinkingBlocks.verifyAnthropic(payload)
        assertTrue(checks.signatureByteIdentical)
        assertTrue(checks.signatureNeverModified)
        assertTrue(checks.wholeBlockDropped)
        assertTrue(checks.toolUseResultPairing)
        assertTrue(checks.allOk())
        assertEquals(payload["expected_signature"]!!.jsonPrimitive.content, checks.droppedSignature)
    }

    // ── 档案：字段名只来自 profile ─────────────────────────────────────────────

    @Test
    fun `profile fromJson accepts integer path elements and equals openAiLike preset`() {
        val fromFixture = openAiProfile()
        assertEquals(AdapterProfile.openAiLike(), fromFixture)
        assertEquals(listOf("choices", "0", "delta", "tool_calls"), fromFixture.deltaRoot)
        assertEquals(ProfileKind.delta_array, fromFixture.kind)
        assertEquals(ProfileKind.content_blocks, AdapterProfile.anthropicLike().kind)
    }

    @Test
    fun `profile fromJson requires kind and provider`() {
        val missingKind = buildJsonObject { put("provider", "openai_like") }
        try {
            AdapterProfile.fromJson(missingKind)
            fail("kind is required")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("kind"))
        }
        val missingProvider = buildJsonObject { put("kind", "delta_array") }
        try {
            AdapterProfile.fromJson(missingProvider)
            fail("provider is required")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("provider"))
        }
    }

    @Test
    fun `profile fromJson falls back to default index and id fields`() {
        val p = AdapterProfile.fromJson(
            buildJsonObject {
                put("kind", "delta-array")
                put("provider", "openai_like")
                put("index_field", JsonNull)
            },
        )
        assertEquals("index", p.indexField)
        assertEquals("id", p.idField)
        assertTrue(p.deltaRoot.isEmpty())
    }

    @Test
    fun `normalize maps delta_array chunk fields from the profile only`() {
        val profile = openAiProfile()
        val first = (caseByName("openai_like_normal_late_id")["chunks"] as JsonArray)[0] as JsonObject
        val events = profile.normalize(first)
        assertEquals(1, events.size)
        val delta = events[0] as NormalizedEvent.Delta
        assertEquals(0, delta.index)
        assertNull(delta.id)
        assertEquals("mcode.local.device.toggle", delta.name)
        assertEquals("{\"value\":", delta.piece)

        // 内核不硬编码 provider 字段名：同样的字段名出现在档案未声明的位置时什么都取不到
        val foreign = parseObject("""{"foo": {"delta": {"tool_calls": [{"index": 0, "function": {"arguments": "{}"}}]}}}""")
        assertTrue(profile.normalize(foreign).isEmpty())

        // finish_reason 为 JSON null 不构成终止信号
        assertTrue(profile.normalize(finishChunk(null)).isEmpty())
    }

    @Test
    fun `normalize maps usage and thinking from the profile paths`() {
        val profile = openAiProfile()
        val chunk = parseObject(
            """{"choices": [{"delta": {"thinking": {"signature": "sig-RAW", "text": "hmm"}}, "finish_reason": "end_turn"}],
                "usage": {"prompt_tokens": 1}}""",
        )
        val events = profile.normalize(chunk)
        assertEquals(3, events.size)
        val finish = events[0] as NormalizedEvent.Finish
        assertEquals("end_turn", finish.value!!.jsonPrimitive.content)
        val usage = events[1] as NormalizedEvent.Usage
        assertEquals(parseObject("{\"prompt_tokens\":1}"), usage.raw)
        val thinking = events[2] as NormalizedEvent.Thinking
        assertEquals("sig-RAW", thinking.signature)
        assertEquals("hmm", thinking.text)

        // thinking 以纯字符串形态出现：文本进 thinking，签名为 null
        val textOnly = profile.normalize(parseObject("""{"choices": [{"delta": {"thinking": "plain"}}]}"""))
        val t = textOnly.single() as NormalizedEvent.Thinking
        assertNull(t.signature)
        assertEquals("plain", t.text)
    }

    // ── 累积器：错误与截断 ─────────────────────────────────────────────────────

    @Test
    fun `id conflict on the same index is ERROR`() {
        val r = openAiChunks(
            toolCallChunk(0, "call_A", "mcode.local.device.toggle", "{}"),
            toolCallChunk(0, "call_Z", null, ""),
        ).also { it.close(true) }.result()
        assertEquals(StreamStatus.ERROR, r.status)
        assertEquals(listOf("ID_CONFLICT@0"), r.errors)
        assertEquals(0, r.index)
        assertTrue(r.toolCalls.isEmpty())

        val response = r.toModelResponse("mc-1")
        assertTrue(response.truncated)
        assertTrue(response.toolCallsAssembled.isEmpty())
    }

    @Test
    fun `late backfilled id then a different id is ERROR`() {
        // index 1 先无 id，第二片回填 call_B（合法），第三片又给 call_C → 冲突
        val r = openAiChunks(
            toolCallChunk(1, null, "mcode.local.repo.search", "{\"q\":"),
            toolCallChunk(1, "call_B", null, "\"y\"}"),
            toolCallChunk(1, "call_C", null, ""),
            finishChunk("stop"),
        ).also { it.close(true) }.result()
        assertEquals(StreamStatus.ERROR, r.status)
        assertEquals(listOf("ID_CONFLICT@1"), r.errors)
        assertEquals(1, r.index)
    }

    @Test
    fun `same id repeated on the same index is not a conflict`() {
        val r = openAiChunks(
            toolCallChunk(0, "call_A", "mcode.local.device.read", "{}"),
            toolCallChunk(0, "call_A", null, ""),
            finishChunk("stop"),
        ).also { it.close(true) }.result()
        assertEquals(StreamStatus.PASS, r.status)
        assertEquals("call_A", r.toolCalls.single().id)
    }

    @Test
    fun `terminated stream with unparsable args is TRUNCATED ARGUMENTS_INCOMPLETE`() {
        val r = openAiChunks(
            toolCallChunk(0, "call_A", "mcode.local.device.toggle", "{\"value\": tru"),
            toolCallChunk(1, "call_B", "mcode.local.repo.search", "{}"),
            finishChunk("tool_calls"),
        ).also { it.close(true) }.result()
        assertEquals(StreamStatus.TRUNCATED, r.status)
        assertEquals(StreamResult.REASON_ARGUMENTS_INCOMPLETE, r.reason)
        assertEquals(0, r.index)
        assertTrue(r.toolCalls.isEmpty())
        assertTrue(r.truncatedFlag())
        assertTrue(r.toModelResponse("mc-1").toolCallsAssembled.isEmpty())
    }

    @Test
    fun `name only set once and empty args buffer is incomplete`() {
        // name 只设一次：第二片的 name 不覆盖第一片
        val r = openAiChunks(
            toolCallChunk(0, "call_A", "first.name", "{}"),
            toolCallChunk(0, null, "second.name", ""),
            finishChunk("stop"),
        ).also { it.close(true) }.result()
        assertEquals(StreamStatus.PASS, r.status)
        assertEquals("first.name", r.toolCalls.single().name)

        // 只有 id、没有任何 args 片段的缓冲：空串不是合法 JSON → ARGUMENTS_INCOMPLETE
        val noArgs = openAiChunks(toolCallChunk(0, "call_A", null, null), finishChunk("stop"))
            .also { it.close(true) }.result()
        assertEquals(StreamStatus.TRUNCATED, noArgs.status)
        assertEquals(StreamResult.REASON_ARGUMENTS_INCOMPLETE, noArgs.reason)
        assertEquals(0, noArgs.index)
    }

    @Test
    fun `explicit stream end without a finish field is a termination signal`() {
        val acc = openAiChunks(toolCallChunk(0, "call_A", "mcode.local.device.read", "{}"))
        assertEquals(StreamStatus.TRUNCATED, acc.result().status)
        assertEquals(StreamResult.REASON_NO_TERMINATION_SIGNAL, acc.result().reason)

        acc.close(streamEnd = true)
        val r = acc.result()
        assertEquals(StreamStatus.PASS, r.status)
        assertNull(r.finishReason)
        assertEquals("call_A", r.toolCalls.single().id)
        assertEquals(parseObject("{}"), r.toolCalls.single().arguments)
    }

    @Test
    fun `finish value is never compared to any enum`() {
        val r = openAiChunks(
            toolCallChunk(0, "call_A", "mcode.local.device.read", "{}"),
            finishChunk("some_provider_specific_value"),
        ).also { it.close(false) }.result()
        assertEquals(StreamStatus.PASS, r.status)
        assertEquals("some_provider_specific_value", r.finishReason)
    }

    @Test
    fun `non-object usage is ignored and usage_complete stays false`() {
        val acc = StreamAccumulator(openAiProfile().copy(usagePath = listOf("usage")))
        acc.feed(parseObject("""{"usage": [1, 2, 3]}"""))
        acc.close(true)
        val r = acc.result()
        assertEquals(StreamStatus.PASS, r.status)
        assertFalse(r.runUsage.usageComplete)
        assertNull(r.runUsage.usageRaw)
        assertEquals("openai_like", r.runUsage.provider)
    }

    // ── Anthropic content_blocks 流 ────────────────────────────────────────────

    private fun anthropicChunks(): List<JsonObject> = listOf(
        parseObject("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"mcode.local.device.read","input":{}}}"""),
        parseObject("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"q\":"}}"""),
        parseObject("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\"x\"}"}}"""),
        parseObject("""{"type":"content_block_stop","index":0}"""),
        parseObject("""{"type":"content_block_start","index":1,"content_block":{"type":"thinking","thinking":"need to re-read","signature":"sig-RAW-9f2c"}}"""),
        parseObject("""{"type":"content_block_delta","index":1,"delta":{"type":"thinking_delta","thinking":" tree"}}"""),
        parseObject("""{"type":"content_block_stop","index":1}"""),
        parseObject("""{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":7}}"""),
        parseObject("""{"type":"message_stop"}"""),
    )

    @Test
    fun `anthropic content_blocks profile assembles tool_use thinking usage and stop_reason`() {
        val acc = StreamAccumulator(AdapterProfile.anthropicLike())
        anthropicChunks().forEach(acc::feed)
        acc.close(false)   // message_stop 已经是显式流结束，close(false) 不应再改变结论
        val r = acc.result()
        assertEquals(StreamStatus.PASS, r.status)
        assertEquals(1, r.toolCalls.size)
        val call = r.toolCalls.single()
        assertEquals(0, call.index)
        assertEquals("toolu_1", call.id)
        assertEquals("mcode.local.device.read", call.name)
        assertTrue(call.argumentsComplete)
        assertEquals(parseObject("{\"q\":\"x\"}"), call.arguments)
        assertEquals("tool_use", r.finishReason)
        assertTrue(r.runUsage.usageComplete)
        assertEquals(parseObject("{\"output_tokens\":7}"), r.runUsage.usageRaw)
        assertEquals("anthropic", r.runUsage.provider)
        assertTrue(r.thinkingSignaturePresent)
        assertEquals(listOf("sig-RAW-9f2c"), r.thinkingSignaturesVerbatim)
    }

    @Test
    fun `anthropic content_blocks without stop_reason or message_stop is TRUNCATED`() {
        val acc = StreamAccumulator(AdapterProfile.anthropicLike())
        anthropicChunks().take(4).forEach(acc::feed)
        acc.close(false)
        val r = acc.result()
        assertEquals(StreamStatus.TRUNCATED, r.status)
        assertEquals(StreamResult.REASON_NO_TERMINATION_SIGNAL, r.reason)

        // stop_reason 为 null 的 message_delta 不算终止信号
        acc.feed(parseObject("""{"type":"message_delta","delta":{"stop_reason":null},"usage":null}"""))
        assertEquals(StreamStatus.TRUNCATED, acc.result().status)
        assertFalse(acc.result().runUsage.usageComplete)
    }

    @Test
    fun `anthropic normalize event vocabulary`() {
        val profile = AdapterProfile.anthropicLike()
        val events = anthropicChunks().flatMap(profile::normalize)
        // block_start(tool_use), 2 x delta, thinking(block_start), thinking(delta), finish, usage, end —— block_stop 无事件
        assertEquals(8, events.size)
        assertTrue(events[0] is NormalizedEvent.BlockStart)
        assertEquals(2, events.count { it is NormalizedEvent.Delta })
        assertEquals(2, events.count { it is NormalizedEvent.Thinking })
        assertTrue(events[5] is NormalizedEvent.Finish)
        assertTrue(events[6] is NormalizedEvent.Usage)
        assertSame(NormalizedEvent.End, events[7])

        // content_block_start 缺 index 时不产出 BlockStart（无主键即丢弃）
        val noIndex = profile.normalize(parseObject("""{"type":"content_block_start","content_block":{"type":"tool_use","id":"x","name":"y"}}"""))
        assertTrue(noIndex.isEmpty())
    }

    // ── thinking 块：只整段丢弃 ────────────────────────────────────────────────

    @Test
    fun `dropThinkingBlocks drops whole blocks only and never trims`() {
        val blocks = fixture["anthropic_blocks"]!!.let { (it as JsonObject)["blocks"] } as JsonArray
        val (kept, dropped) = ThinkingBlocks.dropThinkingBlocks(blocks)
        assertEquals(2, kept.size)
        assertEquals(1, dropped.size)
        assertTrue(kept.none { (it as JsonObject)["type"]?.jsonPrimitive?.content == "thinking" })
        assertTrue(dropped.all { (it as JsonObject)["type"]?.jsonPrimitive?.content == "thinking" })
        // 丢弃块与原块是同一对象：没有裁剪、没有改写
        assertSame(blocks[0], dropped[0])
        assertNotNull((dropped[0] as JsonObject)["signature"])
    }

    @Test
    fun `verifyAnthropic detects modified signature and unpaired results`() {
        val base = fixture["anthropic_blocks"] as JsonObject
        val blocks = (base["blocks"] as JsonArray).map { it as JsonObject }.toMutableList()
        blocks[0] = JsonObject(blocks[0].toMutableMap().apply { put("signature", JsonPrimitive("TAMPERED")) })
        val tampered = JsonObject(
            base.toMutableMap().apply {
                put("blocks", JsonArray(blocks))
                put("tool_results", JsonArray(listOf(parseObject("""{"type":"tool_result","tool_use_id":"tu_1"}"""))))
            },
        )
        val checks = ThinkingBlocks.verifyAnthropic(tampered)
        assertFalse(checks.signatureByteIdentical)
        assertFalse(checks.signatureNeverModified)
        assertFalse(checks.toolUseResultPairing)   // tu_2 没有结果
        assertTrue(checks.wholeBlockDropped)
        assertEquals("TAMPERED", checks.droppedSignature)
        assertFalse(checks.allOk())
    }

    @Test
    fun `verifyAnthropic rejects missing payload shape`() {
        try {
            ThinkingBlocks.verifyAnthropic(buildJsonObject { put("blocks", JsonArray(emptyList())) })
            fail("tool_results / expected_signature are required")
        } catch (e: IllegalArgumentException) {
            assertNotNull(e.message)
        }
    }
}
