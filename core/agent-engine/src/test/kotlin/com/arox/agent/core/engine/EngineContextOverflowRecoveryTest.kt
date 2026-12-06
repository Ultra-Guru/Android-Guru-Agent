package com.arox.agent.core.engine

import com.arox.agent.core.engine.compression.CompressionReport
import com.arox.agent.core.engine.compression.CompressionStrategy
import com.arox.agent.core.engine.compression.ContextCompressor
import com.arox.agent.core.engine.compression.SlidingWindowCompressor
import com.arox.agent.core.engine.compression.TokenEstimator
import com.arox.agent.core.engine.compression.TokenCalibrator
import com.arox.agent.core.engine.orchestrator.FakeLlmClient
import com.arox.agent.core.engine.orchestrator.FakeToolExecutor
import com.arox.agent.core.engine.orchestrator.FakeToolRegistry
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.LlmStreamChunk
import com.arox.agent.core.llm.ToolCall
import com.arox.agent.core.llm.Usage
import com.arox.agent.core.llm.runtime.ModelRuntimeException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上下文溢出恢复 + 估算校准（2026-12 上下文管理）的引擎级契约。
 *
 * 溢出恢复：服务端报「超窗」不再报废任务——压缩 / 紧急裁剪后原地重试，
 * 恢复过程以 `ContextCompressed(strategy = overflow_recovery)` 如实留痕；
 * 恢复无效时原始错误照常上浮（绝不吞错、不空转）。
 *
 * 校准：流尾真实 `prompt_tokens` 反馈估算器；口径异常的样本拒收。
 */
class EngineContextOverflowRecoveryTest {

    private val registry = FakeToolRegistry(
        Triple("Read", "Read a file", """{"type":"object","properties":{}}""")
    )

    /**
     * 服务端超窗 400 经运行时分类器落到的形态（OpenAI 兼容端点常见文案）。
     * 报错体带「tools」字样——同时命中工具降级的关键词，用来锁定「溢出判定
     * 必须先于工具降级」的次序。
     */
    private val overflowMentioningTools = ModelRuntimeException.ModelRequestRejected(
        "请求被拒绝 (400): This model's maximum context length is 8192 tokens. " +
            "However, you requested 21000 tokens (20000 in the messages, 1000 in the tools).",
        "primary"
    )

    /** 不含任何工具关键词的纯超窗报错（恢复失败后应直接按原错误收场）。 */
    private val overflowRejection = ModelRuntimeException.ModelRequestRejected(
        "请求被拒绝 (400): This model's maximum context length is 8192 tokens. " +
            "However, you requested 21000 tokens.",
        "primary"
    )

    /** 12 个工具轮 × 4000 字符结果（≈ 12K token 的历史）。 */
    private fun bigHistory(): List<LlmMessage> = buildList {
        add(LlmMessage.User("long running task"))
        repeat(12) { index ->
            add(LlmMessage.Assistant("", listOf(ToolCall("c$index", "Read", "{}"))))
            add(LlmMessage.ToolResult("c$index", ToolOutputEnvelope.wrap("Read", "c$index", "x".repeat(4_000))))
        }
    }

    private fun messageChars(message: LlmMessage): Int = when (message) {
        is LlmMessage.System -> message.content.length
        is LlmMessage.User -> message.content.length
        is LlmMessage.Assistant -> message.content.length + message.toolCalls.sumOf { it.arguments.length }
        is LlmMessage.ToolResult -> message.content.length
    }

    private fun newEngine(
        client: FakeLlmClient,
        compressor: ContextCompressor? = SlidingWindowCompressor(),
        maxContextTokens: Int = 1_000_000
    ): ApexAgentEngine = ApexAgentEngine(
        llmClient = client,
        toolRegistry = registry,
        toolExecutor = FakeToolExecutor(),
        config = AgentConfig(
            mode = AgentMode.BUILD,
            thinkingLevel = ThinkingLevel.NONE,
            maxIterations = 4,
            maxContextTokens = maxContextTokens
        ),
        contextCompressor = compressor
    )

    @Test
    fun `provider context overflow is recovered by compression and the turn is retried`() = runTest {
        val client = FakeLlmClient(
            responses = listOf(
                FakeLlmClient.ScriptedResponse.Throw(overflowMentioningTools),
                FakeLlmClient.ScriptedResponse.Ok(content = "done after recovery")
            )
        )
        val engine = newEngine(client)
        engine.restoreHistory(bigHistory())

        val events = engine.execute(UserInput.text("continue")).toList()

        val compressed = events.filterIsInstance<AgentEvent.ContextCompressed>()
        assertEquals(1, compressed.size)
        assertEquals("overflow_recovery", compressed.single().strategy)
        // 历史从 ≈12K token 压到 ≈1.5K（before/after 都含 system + tools 固定开销，
        // 故比较绝对收敛量而不是倍数）
        assertTrue(
            "恢复必须真正收敛上下文：${compressed.single()}",
            compressed.single().beforeTokens - compressed.single().afterTokens > 6_000
        )
        assertEquals("恢复后原地重发本轮", 2, client.callLog.size)
        assertEquals(
            "done after recovery",
            events.filterIsInstance<AgentEvent.ResponseComplete>().last().fullText
        )
        // 只比历史部分（system prompt 两轮同规模，会稀释比例）
        val firstSize = client.callLog[0].first.filterNot { it is LlmMessage.System }.sumOf { messageChars(it) }
        val secondSize = client.callLog[1].first.filterNot { it is LlmMessage.System }.sumOf { messageChars(it) }
        assertTrue("重试请求确实变小（$firstSize → $secondSize）", secondSize < firstSize / 2)
        assertFalse("任务正常收尾，没有把原始错误当结论", events.any { it is AgentEvent.Error })
        assertTrue(
            "报错体含 tools 字样也必须走溢出恢复，而不是降级工具集重发同一个超窗请求",
            events.filterIsInstance<AgentEvent.ThinkingChunk>().none { it.text.contains("降级") }
        )
    }

    @Test
    fun `recovery that cannot shrink anything surfaces the original error without retrying`() = runTest {
        val client = FakeLlmClient(
            responses = listOf(
                FakeLlmClient.ScriptedResponse.Throw(overflowRejection),
                FakeLlmClient.ScriptedResponse.Ok(content = "never reached")
            )
        )
        // 无压缩器 + 空历史：没有任何可裁剪的东西（系统提示词 + 工具载荷自身超窗）
        val engine = newEngine(client, compressor = null, maxContextTokens = 2_000)

        val events = engine.execute(UserInput.text("continue")).toList()

        assertEquals("恢复无效不空转重试", 1, client.callLog.size)
        assertTrue(events.any { it is AgentEvent.Error })
        val compressed = events.filterIsInstance<AgentEvent.ContextCompressed>().single()
        assertEquals(compressed.beforeTokens, compressed.afterTokens)
    }

    @Test
    fun `recoveries are capped per task so a hopeless context cannot loop`() = runTest {
        val client = FakeLlmClient(
            responses = listOf(
                FakeLlmClient.ScriptedResponse.Throw(overflowRejection),
                FakeLlmClient.ScriptedResponse.Throw(overflowRejection),
                FakeLlmClient.ScriptedResponse.Throw(overflowRejection),
                FakeLlmClient.ScriptedResponse.Ok(content = "never reached")
            )
        )
        // 每次「压缩」只裁一条：恢复有实质收敛 → 重试 → 再超窗 → 第二次恢复 →
        // 第三次超窗时预算耗尽（MAX_OVERFLOW_RECOVERIES = 2）→ 原始错误上浮
        val engine = newEngine(client, compressor = ShrinkOneCompressor())
        engine.restoreHistory(bigHistory())

        val events = engine.execute(UserInput.text("continue")).toList()

        assertEquals(MAX_OVERFLOW_RECOVERIES + 1, client.callLog.size)
        assertEquals(
            MAX_OVERFLOW_RECOVERIES,
            events.count { it is AgentEvent.ContextCompressed }
        )
        assertTrue(events.any { it is AgentEvent.Error })
    }

    // ═══ 估算校准 ═══

    @Test
    fun `usage frame feeds the estimator calibration and implausible samples are rejected`() = runTest {
        fun probeEngine(client: FakeLlmClient) = ApexAgentEngine(
            llmClient = client,
            toolRegistry = registry,
            toolExecutor = FakeToolExecutor(),
            config = AgentConfig(mode = AgentMode.BUILD, thinkingLevel = ThinkingLevel.NONE, maxIterations = 3)
        )

        // 第一台同配置引擎只用来拿「本请求的估算值」（系统提示词规模由配置决定）
        val probe = FakeLlmClient(responses = listOf(FakeLlmClient.ScriptedResponse.Ok(content = "ok")))
        probeEngine(probe).execute(UserInput.text("calibration probe")).toList()
        val probeCall = probe.callLog.single()
        val estimate = estimatePromptTokens(probeCall.first, probeCall.second)
        assertTrue("系统提示词本身远超最小采样规模（estimate=$estimate）", estimate > TokenCalibrator.MIN_SAMPLE_TOKENS)

        val calibrated = probeEngine(
            FakeLlmClient(
                responses = listOf(
                    FakeLlmClient.ScriptedResponse.Stream(
                        chunks = listOf(
                            LlmStreamChunk(
                                content = "ok",
                                isFinish = true,
                                usage = Usage(promptTokens = estimate * 2, completionTokens = 5, totalTokens = estimate * 2 + 5)
                            )
                        )
                    )
                )
            )
        )
        calibrated.execute(UserInput.text("calibration probe")).toList()
        assertEquals(1, calibrated.tokenCalibrator.samples)
        assertEquals("1.0 × 0.7 + 2.0 × 0.3", 1.3f, calibrated.tokenCalibrator.scale, 0.05f)

        val rejected = probeEngine(
            FakeLlmClient(
                responses = listOf(
                    FakeLlmClient.ScriptedResponse.Stream(
                        chunks = listOf(
                            LlmStreamChunk(
                                content = "ok",
                                isFinish = true,
                                usage = Usage(promptTokens = 7, completionTokens = 1, totalTokens = 8)
                            )
                        )
                    )
                )
            )
        )
        rejected.execute(UserInput.text("calibration probe")).toList()
        assertEquals("观测比例 0.1 = 口径不同 → 拒收", 0, rejected.tokenCalibrator.samples)
        assertEquals(1f, rejected.tokenCalibrator.scale, 1e-6f)
    }

    /** 每次 compress 只移除最老一条消息的假压缩器（恢复预算测试用）。 */
    private class ShrinkOneCompressor : ContextCompressor {
        override fun needsCompression(history: List<LlmMessage>, maxTokens: Int, threshold: Float): Boolean = false

        override suspend fun compress(history: MutableList<LlmMessage>, preserveRecent: Int): CompressionReport {
            val before = TokenEstimator.estimateHistory(history)
            if (history.size > 3) history.removeAt(0)
            return CompressionReport(
                beforeTokens = before,
                afterTokens = TokenEstimator.estimateHistory(history),
                strategy = CompressionStrategy.SLIDING_WINDOW,
                summary = "shrink-one",
                messagesRemoved = 1,
                messagesTruncated = 0
            )
        }
    }
}
