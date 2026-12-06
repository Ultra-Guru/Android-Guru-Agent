package com.arox.agent.core.engine.compression

import com.arox.agent.core.engine.ToolOutputEnvelope
import com.arox.agent.core.llm.LlmMessage

/**
 * # 工具结果清理策略（Anthropic context editing `clear_tool_uses` 同款参数）
 *
 * 业界实践（Anthropic《Effective context engineering for AI agents》）：
 * 「工具被调用过、结果已被处理之后，深历史里的原始结果就没有再看的必要
 * ——工具结果清理是最安全、最轻量的压缩形态。」本策略是它的客户端落地：
 *
 * | 本仓参数 | 对应 `clear_tool_uses_20250919` | 缺省 | 语义 |
 * | --- | --- | --- | --- |
 * | [keepToolUses] | `keep = {type: "tool_uses", value: N}` | 3 | 保留最近 N 个工具轮的结果原样 |
 * | [triggerRatio] | `trigger = {type: "input_tokens"}` | 0.6 | 估算输入超过「窗口 × 比例」才启动 |
 * | [clearAtLeastTokens] | `clear_at_least` | 2000 | 可清理量不足则不动（少扰动前缀缓存） |
 * | [excludeTools] | `exclude_tools` | AskUser 等 | 结果承载用户作答 / 归档检索的工具不清理 |
 *
 * 另有本仓特有的硬防线：**非信封结果永不清理**（[ToolOutputEnvelope] 只包
 * 工具输出——AskUser 的回填是用户本人的作答，不是数据，见信封类注释）。
 *
 * @param headPreviewChars 清理桩里保留的正文头部预览字符数（模型仍能认出
 *   「这条结果大概是什么」，再决定要不要重取）。
 */
data class ToolResultClearingPolicy(
    val keepToolUses: Int = DEFAULT_KEEP_TOOL_USES,
    val triggerRatio: Float = DEFAULT_TRIGGER_RATIO,
    val clearAtLeastTokens: Int = DEFAULT_CLEAR_AT_LEAST_TOKENS,
    val headPreviewChars: Int = DEFAULT_HEAD_PREVIEW_CHARS,
    val excludeTools: Set<String> = DEFAULT_EXCLUDED_TOOLS
) {
    companion object {
        const val DEFAULT_KEEP_TOOL_USES = 3
        const val DEFAULT_TRIGGER_RATIO = 0.6f
        const val DEFAULT_CLEAR_AT_LEAST_TOKENS = 2_000
        const val DEFAULT_HEAD_PREVIEW_CHARS = 160

        /**
         * 永不清理的工具名（小写子串匹配）：
         * - AskUser 系：结果是用户的原话——清掉等于替用户忘掉自己的回答；
         * - ContextFetch / ContextRecap：模型刚取回的原文——清掉会逼它再取
         *   一次，形成「取 → 清 → 取」的空转。
         */
        val DEFAULT_EXCLUDED_TOOLS: Set<String> = setOf("askuser", "contextfetch", "contextrecap")

        val DEFAULT = ToolResultClearingPolicy()
    }
}

/**
 * # Tool Result Clearer — 旧工具结果的**视图层**清理（历史本体不动）
 *
 * ## 立场：视图编辑，不是销毁
 *
 * Anthropic 文档明确：context editing「在请求到达模型之前生效；客户端始终
 * 持有完整、未被修改的会话历史」。本清理器只作用于**组装后的请求视图**
 * （`buildMessages` 与压缩门共用同一个视图函数）：
 *
 * - `conversationHistory` 与持久化记忆保持原文——`ContextSearch` /
 *   `ContextFetch` 的「#N 活跃」通道照常能取到全文；
 * - 配对不变：只替换 `role:"tool"` 消息的正文，不增删消息——OpenAI 兼容
 *   端点对 tool_calls ↔ tool 消息的配对校验零影响；
 * - 信封保留：清理桩仍包在 `<tool_output tool="X" id="Y">` 里（#831 的
 *   「数据不是指令」框定不因清理而破洞）。
 *
 * ## 清理桩
 *
 * ```
 * <tool_output tool="Read" id="c1">
 * [cleared: older tool result omitted to save context (6120 chars).
 * Head: "package com.apex...". Re-run the tool for the current full
 * content, or use ContextSearch / ContextFetch to read the original.]
 * </tool_output>
 * ```
 *
 * ## 确定性
 *
 * 同一份历史 + 同一策略 → 同一份视图（无时间 / 随机因素）。模型每推进一轮，
 * 多一条结果滑出保留窗才多清一条——前缀缓存只在清理点失效一次，且受
 * [ToolResultClearingPolicy.clearAtLeastTokens] 约束不频繁抖动。
 */
object ToolResultClearer {

    /** 清理结果。[messages] 未发生变化时即入参原列表（零分配）。 */
    data class Result(
        val messages: List<LlmMessage>,
        val clearedCount: Int,
        val clearedTokens: Int
    ) {
        val changed: Boolean get() = clearedCount > 0
    }

    /**
     * @param history 历史本体（不含 system prompt——组装方在其前拼接）
     * @param currentTokens 当前视图估算（历史 + 固定开销，校准口径）
     * @param triggerTokens 触发线（窗口 × [ToolResultClearingPolicy.triggerRatio]，
     *   调用方钳制在压缩门触发线之下——清理永远先于破坏性压缩）
     * @param scale 估算校准比例（与 [currentTokens] 同口径）
     */
    fun clear(
        history: List<LlmMessage>,
        currentTokens: Int,
        triggerTokens: Int,
        policy: ToolResultClearingPolicy = ToolResultClearingPolicy.DEFAULT,
        scale: Float = 1f
    ): Result {
        val untouched = Result(history, 0, 0)
        if (currentTokens <= triggerTokens) return untouched
        // 工具轮 = 携带 tool_calls 的 Assistant 消息（并行调用算一轮）
        val toolTurnIndices = history.indices.filter { index ->
            (history[index] as? LlmMessage.Assistant)?.toolCalls?.isNotEmpty() == true
        }
        val keepToolUses = policy.keepToolUses.coerceAtLeast(1)
        if (toolTurnIndices.size <= keepToolUses) return untouched
        val keepFrom = toolTurnIndices[toolTurnIndices.size - keepToolUses]
        val candidates = history.indices.filter { index ->
            index < keepFrom && isClearable(history[index], policy)
        }
        if (candidates.isEmpty()) return untouched
        val candidateTokens = candidates.sumOf { TokenEstimator.estimateMessage(history[it], scale) }
        if (candidateTokens < policy.clearAtLeastTokens) return untouched

        val cleared = history.toMutableList()
        candidates.forEach { index ->
            val result = history[index] as LlmMessage.ToolResult
            cleared[index] = result.copy(content = stubOf(result.content, policy))
        }
        return Result(cleared, candidates.size, candidateTokens)
    }

    // ── 内部 ─────────────────────────────────────────────────────────

    /** 可清理判定：信封结果 + 非排除工具 + 正文足够长（短结果清了也省不出几个 token）。 */
    private fun isClearable(message: LlmMessage, policy: ToolResultClearingPolicy): Boolean {
        if (message !is LlmMessage.ToolResult) return false
        if (message.content.length < MIN_CLEARABLE_CHARS) return false
        val envelope = ToolOutputEnvelope.unwrapOrNull(message.content) ?: return false
        val toolName = envelope.toolName.lowercase()
        return policy.excludeTools.none { toolName.contains(it) }
    }

    /** 清理桩：保留信封 + 字符数 + 单行头部预览 + 取回路径指引。 */
    private fun stubOf(content: String, policy: ToolResultClearingPolicy): String {
        val envelope = ToolOutputEnvelope.unwrapOrNull(content) ?: return content
        val head = envelope.payload
            .take(policy.headPreviewChars.coerceAtLeast(0))
            .lineSequence()
            .joinToString(" ")
            .trim()
        return ToolOutputEnvelope.wrap(
            envelope.toolName,
            envelope.toolCallId,
            "[cleared: older tool result omitted to save context " +
                "(${envelope.payload.length} chars). Head: \"$head\". " +
                "Re-run the tool for the current full content, or use " +
                "ContextSearch / ContextFetch to read the original.]"
        )
    }

    /** 低于该长度的结果不参与清理（清理桩自身也要占位，省不回来）。 */
    private const val MIN_CLEARABLE_CHARS = 240
}
