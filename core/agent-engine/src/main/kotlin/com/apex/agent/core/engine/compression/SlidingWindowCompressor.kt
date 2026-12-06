package com.apex.agent.core.engine.compression

import com.apex.agent.core.llm.LlmMessage
import com.apex.agent.core.tools.util.TextRelevance

/**
 * 滑动窗口压缩器
 *
 * 不消耗额外LLM调用，纯规则驱动。
 * 移除最早的消息，生成简单文本摘要。
 *
 * 策略：
 * 1. 保留 system prompt（index 0）
 * 2. 保留最近 preserveRecent 条消息
 * 3. 中间的消息被压缩为一条摘要
 * 4. 摘要包含：用户意图、使用的工具、关键结果
 *
 * ═══ 上下文检索增强（相关性感知保留）═══
 *
 * 旧摘要取「前 3 条用户消息 + 前 3 条工具结果」—— 与当前任务无关的
 * 早期闲聊占据了摘要，而真正关键的任务细节（报错原文 / 关键参数 /
 * 用户约束）却可能被丢弃。现在以**当前任务锚点**（保留窗内最后一条
 * User 消息）对被压缩段做 BM25 相关性排序：
 * - 摘要中的用户请求 / 关键结果按相关性选录（相关性同名次时才按时间序）；
 * - 额外注入 `[RELEVANT RECALL]` 块 —— 被压缩段中与任务最相关的
 *   [RECALL_EXCERPTS] 条消息逐字保留摘录（每条 [RECALL_EXCERPT_CHARS]
 *   字），压缩后模型仍能“检索”到任务关键细节，而不是凭摘要复述。
 */
class SlidingWindowCompressor : ContextCompressor {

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

        if (history.size <= preserveRecent + 2) {
            return CompressionReport(
                beforeTokens = beforeTokens,
                afterTokens = beforeTokens,
                strategy = CompressionStrategy.NONE,
                summary = "No compression needed",
                messagesRemoved = 0,
                messagesTruncated = 0
            )
        }

        // ═══ 切点与头部规则统一在 CompressionBoundary（2026-12 上下文管理）═══
        // 头部连续 System 块全是压缩产物（真实系统提示词不入历史）；切点经
        // 孤儿 ToolResult 回扩 + 轮次对齐；旧摘要折进新摘要，不再逐次累积。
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

        // 先把各段拷贝出来，避免 clear() 之后丢失引用
        val head = history.subList(0, systemEnd).toList()
        val toCompress = history.subList(systemEnd, preserveStart).toList()
        val preserved = history.subList(preserveStart, history.size).toList()
        val priorSummary = head
            .filter { CompressionBoundary.isCompressionSummary(it) }
            .joinToString("\n\n") { it.content }

        // 生成摘要（任务锚点 = 最后一条 User 消息，相关性排序选录；有更早的
        // 摘要则一并折叠进来）
        val taskAnchor = history.filterIsInstance<LlmMessage.User>().lastOrNull()?.content.orEmpty()
        val summary = generateSimpleSummary(toCompress, taskAnchor, priorSummary)

        // 重建 history（保留窗内没有用户消息时逐字重注入当前任务）
        val removed = toCompress.size + head.count {
            CompressionBoundary.isCompressionSummary(it) || CompressionBoundary.isArchiveNote(it)
        }
        // 任务原文须在 rebuild 清空历史之前取
        val latestUserText = CompressionBoundary.latestUserText(history)
        CompressionBoundary.rebuild(
            history = history,
            head = head,
            preserved = preserved,
            summary = LlmMessage.System("[CONTEXT COMPRESSED]\n$summary\n[END COMPRESSED CONTEXT]"),
            latestUserText = latestUserText
        )

        val afterTokens = TokenEstimator.estimateHistory(history)

        return CompressionReport(
            beforeTokens = beforeTokens,
            afterTokens = afterTokens,
            strategy = CompressionStrategy.SLIDING_WINDOW,
            summary = summary,
            messagesRemoved = removed,
            messagesTruncated = 0
        )
    }

    /**
     * 生成简单摘要（不需要LLM）
     *
     * 相关性感知版：[taskAnchor] 是当前任务锚点（最近的用户指令原文），
     * 用户请求与关键结果按 BM25 相关性选录（TextRelevance），最相关的
     * [RECALL_EXCERPTS] 条消息逐字进 `[RELEVANT RECALL]` 块。
     * 锚点为空（如纯工具回放场景）时退回旧时间序选录 —— 行为兼容。
     * [priorSummary] 非空 = 头部已有的旧摘要，折进新摘要顶部（滚动摘要）。
     */
    private fun generateSimpleSummary(
        messages: List<LlmMessage>,
        taskAnchor: String,
        priorSummary: String = ""
    ): String {
        val userMessages = messages.filterIsInstance<LlmMessage.User>()
        val assistantMessages = messages.filterIsInstance<LlmMessage.Assistant>()
        val toolResults = messages.filterIsInstance<LlmMessage.ToolResult>()

        // 相关性选录（锚点非空时）：按与任务的相关性排序，同分按出现顺序
        val rankedUsers = rankByRelevance(taskAnchor, userMessages) { it.content }
        val rankedResults = rankByRelevance(taskAnchor, toolResults) { it.content }

        // 提取工具调用信息
        val toolCalls = assistantMessages.flatMap { it.toolCalls }
        val toolNames = toolCalls.map { it.name }.distinct()

        return buildString {
            appendLine("Previous ${messages.size} messages compressed.")
            appendLine()
            // 更早的摘要一并折叠（滚动摘要：头部永远只有一条摘要，不逐次累积）
            if (priorSummary.isNotBlank()) {
                appendLine("Earlier summary (context compacted before this section; still in effect):")
                appendLine(priorSummary.take(PRIOR_SUMMARY_CHARS))
                appendLine()
            }

            if (rankedUsers.isNotEmpty()) {
                appendLine("User requests (relevance-ranked, top of list is most relevant to the current task):")
                rankedUsers.take(3).forEach { msg ->
                    appendLine("  - ${msg.content.take(150)}")
                }
                appendLine()
            }

            if (toolNames.isNotEmpty()) {
                appendLine("Tools used: ${toolNames.joinToString(", ")}")
                appendLine()
            }

            if (rankedResults.isNotEmpty()) {
                appendLine("Key results (relevance-ranked):")
                rankedResults.take(3).forEach { result ->
                    appendLine("  - ${result.content.take(100)}")
                }
            }

            // 最后的assistant回复（通常是阶段性总结）
            assistantMessages.lastOrNull()?.let { last ->
                if (last.content.isNotBlank()) {
                    appendLine()
                    appendLine("Last assistant response: ${last.content.take(200)}")
                }
            }

            // ═══ 相关性检索块：任务关键细节逐字保留 ═══
            // 被压缩段中与任务锚点最相关的消息（用户请求/助手结论/工具结果均可入块），
            // 逐字摘录 —— 压缩后模型仍能引用原文细节（报错原文、参数、约束）。
            if (taskAnchor.isNotBlank()) {
                val recallDocs = messages.map { it to relevanceText(it) }
                    .filter { it.second.isNotBlank() }
                val ranked = TextRelevance.rank(
                    taskAnchor, recallDocs.map { it.second }, limit = RECALL_EXCERPTS
                )
                if (ranked.isNotEmpty()) {
                    appendLine()
                    appendLine("[RELEVANT RECALL] verbatim excerpts most relevant to the current task:")
                    ranked.forEach { scored ->
                        val (msg, _) = recallDocs[scored.index]
                        appendLine("  ${msg::class.simpleName}: ${relevanceText(msg).take(RECALL_EXCERPT_CHARS)}")
                    }
                    appendLine("[END RELEVANT RECALL]")
                }
            }
        }
    }

    /** 消息参与相关性排序的文本（工具调用参数也计入 —— 参数里的路径/名称常是检索目标）。 */
    private fun relevanceText(msg: LlmMessage): String = when (msg) {
        is LlmMessage.System -> ""
        is LlmMessage.User -> msg.content
        is LlmMessage.Assistant ->
            msg.content + msg.toolCalls.joinToString(" ") { it.name + " " + it.arguments }
        is LlmMessage.ToolResult -> msg.content
    }

    /** 相关性排序：锚点非空时按分数降序（rank 已按 index 升序稳定排序），否则保持原序。 */
    private fun <T> rankByRelevance(
        anchor: String,
        items: List<T>,
        textOf: (T) -> String
    ): List<T> {
        if (anchor.isBlank() || items.size <= 1) return items
        val texts = items.map(textOf)
        // rank 只返回过阈值的条目（分数降序）—— 未过阈值的低相关信息
        // 不强行排序，按时间序缀在末尾（保留完整性，压缩率不受影响）。
        val ranked = TextRelevance.rank(anchor, texts, limit = items.size)
        if (ranked.isEmpty()) return items
        val rankedOrder = ranked.map { it.index }.toSet()
        val rest = items.indices.filter { it !in rankedOrder }
        return (ranked.map { items[it.index] } + rest.map { items[it] })
    }

    private companion object {
        /** 折进新摘要的旧摘要最大字符数（启发式摘要的预算档）。 */
        const val PRIOR_SUMMARY_CHARS = 1_500

        /** `[RELEVANT RECALL]` 块内逐字保留的消息条数。 */
        const val RECALL_EXCERPTS = 3

        /** 单条摘录的最大字符数。 */
        const val RECALL_EXCERPT_CHARS = 300
    }
}
