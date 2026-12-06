package com.apex.agent.core.engine.compression

import com.apex.agent.core.llm.LlmClient
import com.apex.agent.core.llm.LlmMessage
import com.apex.agent.core.llm.runtime.LlmRequestContext
import com.apex.agent.core.llm.runtime.ModelRuntime
import com.apex.agent.core.llm.runtime.SingleClientModelRuntime

/**
 * LLM摘要压缩器
 *
 * 使用LLM生成高质量摘要，保留语义信息。
 * 比SlidingWindow更精确，但消耗一次额外LLM调用。
 *
 * 适用场景：
 * - 对话历史很长（>50条消息）
 * - 包含复杂的推理链
 * - 工具输出包含关键信息需要保留
 *
 * T72 §十：摘要压缩现在通过 [ModelRuntime] 路由到 SUMMARY 角色。路由器在
 * SUMMARY Profile 不可用时自动降级到 PRIMARY（§六），避免因 Summary Profile
 * 配置错误导致整个 Agent task 崩溃——除非 PRIMARY 也不可用。
 * [modelRuntime] 为空时回退到 [SingleClientModelRuntime]（用注入的 [llmClient]），
 * 保留旧行为，使现有测试无需改动。
 */
class LlmSummaryCompressor(
    private val llmClient: LlmClient,
    modelRuntime: ModelRuntime? = null
) : ContextCompressor {

    private val runtime: ModelRuntime = modelRuntime ?: SingleClientModelRuntime(llmClient)

    override fun needsCompression(
        history: List<LlmMessage>,
        maxTokens: Int,
        threshold: Float
    ): Boolean {
        val currentTokens = TokenEstimator.estimateHistory(history)
        return currentTokens > (maxTokens * threshold).toInt()
    }

    override suspend fun compress(
        history: MutableList<LlmMessage>,
        preserveRecent: Int
    ): CompressionReport {
        val beforeTokens = TokenEstimator.estimateHistory(history)

        // ═══ 切点与头部规则统一在 CompressionBoundary（2026-12 上下文管理）═══
        // 保留窗首条不得是孤儿 ToolResult（P1-2 / CR #D2：配对被切 → 下次请求
        // 400，且被 memory.save() 持久化后会话报废）+ 轮次对齐；头部连续
        // System 块是历次压缩产物——旧摘要折进本次摘要，不再逐次累积。
        val systemEnd = CompressionBoundary.leadingSystemEnd(history)
        val preserveStart = CompressionBoundary.resolvePreserveStart(history, systemEnd, preserveRecent)

        if (preserveStart <= systemEnd) {
            return CompressionReport(
                beforeTokens = beforeTokens,
                afterTokens = beforeTokens,
                strategy = CompressionStrategy.NONE,
                summary = "Nothing to compress",
                messagesRemoved = 0,
                messagesTruncated = 0
            )
        }

        val head = history.subList(0, systemEnd).toList()
        val priorSummary = head.filter { CompressionBoundary.isCompressionSummary(it) }
        val priorSummaryText = priorSummary.joinToString("\n\n") { it.content }
        val toCompress = history.subList(systemEnd, preserveStart).toList()

        if (toCompress.size < 4) {
            // 太少不值得用LLM压缩
            return CompressionReport(
                beforeTokens = beforeTokens,
                afterTokens = beforeTokens,
                strategy = CompressionStrategy.NONE,
                summary = "Too few messages to compress",
                messagesRemoved = 0,
                messagesTruncated = 0
            )
        }

        // 将需要压缩的消息转为文本（头部旧摘要一并发给摘要器折叠——滚动摘要）
        val compressText = formatMessagesForSummary(priorSummary + toCompress)

        // 调用LLM生成摘要（T72：通过 SUMMARY 角色路由）
        val summaryPrompt = buildSummaryPrompt(compressText)

        val summary = try {
            val summaryResponse = runtime.chat(
                context = LlmRequestContext.summary("context_compression"),
                messages = listOf(LlmMessage.User(summaryPrompt)),
                temperature = 0.2f,  // 低温度，更确定性
                maxTokens = 800      // 摘要不需要太长
            )
            summaryResponse.content ?: generateFallbackSummary(toCompress, priorSummaryText)
        } catch (e: Exception) {
            // LLM调用失败时降级（含 ModelRuntimeException：SUMMARY 不可用且 PRIMARY 也不可用时
            // 路由器已抛 ModelFallbackExhausted，这里一并降级为启发式摘要，不阻断主流程）
            generateFallbackSummary(toCompress, priorSummaryText)
        }

        // 先拷贝要保留的段落，再 clear()（任务原文须在清空历史之前取）
        val preserved = history.subList(preserveStart, history.size).toList()
        val latestUserText = CompressionBoundary.latestUserText(history)
        CompressionBoundary.rebuild(
            history = history,
            head = head,
            preserved = preserved,
            summary = LlmMessage.System(
                "[COMPRESSED CONTEXT - Summary of previous conversation]\n" +
                    "$summary\n" +
                    "[END COMPRESSED CONTEXT - Recent messages follow]"
            ),
            latestUserText = latestUserText
        )

        val afterTokens = TokenEstimator.estimateHistory(history)

        return CompressionReport(
            beforeTokens = beforeTokens,
            afterTokens = afterTokens,
            strategy = CompressionStrategy.LLM_SUMMARY,
            summary = summary.take(200),
            messagesRemoved = toCompress.size + priorSummary.size +
                head.count { CompressionBoundary.isArchiveNote(it) },
            messagesTruncated = 0
        )
    }

    private fun buildSummaryPrompt(conversationText: String): String {
        return """
            You are a conversation summarizer. Compress the following conversation into a concise summary.

            PRESERVE:
            - The user's original goal/task (quote the current request verbatim)
            - Key decisions made
            - Important tool outputs (file contents, command results that matter)
            - Current state (what's been done, what's pending)
            - Any errors encountered and how they were resolved
            - If the conversation starts with an earlier compressed summary, merge its
              still-relevant facts into yours — you are replacing it, not appending to it

            REMOVE:
            - Redundant reasoning
            - Verbose tool outputs (keep only the key parts)
            - Intermediate steps that led nowhere
            - Repeated information

            Output format:
            ## Task
            [What the user wants to achieve]

            ## Progress
            [What has been done so far, key results]

            ## State
            [Current situation, any pending issues]

            ## Key Data
            [Important values, paths, names that will be needed later]

            Keep total summary under 400 words.

            ---
            Conversation to summarize:

            $conversationText
        """.trimIndent()
    }

    private fun formatMessagesForSummary(messages: List<LlmMessage>): String {
        // #396 摘要质量：用户原文放宽到 1000 字符（任务/约束常在长 prompt 里，
        // 500 会腰斩；被裁剪原文另有归档可检索，摘要只需保主干语义）。
        return messages.joinToString("\n") { msg ->
            when (msg) {
                // 压缩产物（旧摘要 / 检索单）是长文本：放宽到 2500 字符供摘要器折叠
                is LlmMessage.System ->
                    "[System]: ${msg.content.take(if (CompressionBoundary.isCompressionSummary(msg)) 2_500 else 200)}"
                is LlmMessage.User -> "[User]: ${msg.content.take(1000)}"
                is LlmMessage.Assistant -> {
                    val toolInfo = if (msg.toolCalls.isNotEmpty()) {
                        " [Called: ${msg.toolCalls.joinToString { it.name }}]"
                    } else ""
                    "[Assistant]$toolInfo: ${msg.content.take(500)}"
                }
                is LlmMessage.ToolResult -> "[ToolResult]: ${msg.content.take(300)}"
            }
        }
    }

    private fun generateFallbackSummary(messages: List<LlmMessage>, priorSummary: String = ""): String {
        // LLM调用失败时的降级方案（旧摘要原样带走——降级不等于丢掉更早的上下文）
        val userMsgs = messages.filterIsInstance<LlmMessage.User>()
        val toolCalls = messages.filterIsInstance<LlmMessage.Assistant>()
            .flatMap { it.toolCalls }

        return buildString {
            appendLine("Task: ${userMsgs.firstOrNull()?.content?.take(200) ?: "Unknown"}")
            appendLine("Tools used: ${toolCalls.map { it.name }.distinct().joinToString(", ")}")
            appendLine("Messages compressed: ${messages.size}")
            if (priorSummary.isNotBlank()) {
                appendLine()
                appendLine("Earlier summary (context compacted before this section; still in effect):")
                appendLine(priorSummary.take(FALLBACK_PRIOR_SUMMARY_CHARS))
            }
        }
    }
}

/** 降级摘要里旧摘要的最大字符数。 */
private const val FALLBACK_PRIOR_SUMMARY_CHARS = 2_500
