package com.arox.agent.core.engine.compression

import com.arox.agent.core.llm.LlmException

/**
 * # Context Overflow Detector — 「服务端报超窗」的判定（2026-12 上下文管理）
 *
 * ## 问题
 *
 * 上下文溢出在 OpenAI 兼容端点上表现为**普通 400**，经运行时分类器落
 * `ModelRequestRejected`（不可降级、不可重试）——旧主循环对它没有任何
 * 分支：任务当场以「请求被拒绝」报废，上下文里躺着的全部工作成果无人
 * 收尸。而三条 kit 适配器（Standard / Loom / Courier）各自都嗅过这层
 * 文案（`KitLlmErrorKind.CONTEXT_OVERFLOW`），唯独主循环没有。
 *
 * ## 判定
 *
 * 沿 cause 链（≤ [MAX_CAUSE_DEPTH]）逐层嗅报错文案，命中任一
 * [OVERFLOW_MARKERS] 即判溢出；`LlmException.Http` 额外嗅完整响应体
 * （分类器只把 body 前 200 字带进 message，长报错体会截掉关键词）。
 *
 * ## 与「工具载荷被拒」的先后
 *
 * 超窗报错体常带「tokens in the tools / functions」字样，同时命中
 * [com.arox.agent.core.engine.EngineToolPlanner.isToolsRelatedRejection] 的
 * 工具关键词 —— 主循环必须**先判溢出**：先降级再重发只是把同一个超窗
 * 请求体重发两遍（纯烧轮次），压缩后重发才是解。
 */
object ContextOverflowDetector {

    /** 超窗报错的关键词（小写子串；覆盖 OpenAI / DeepSeek / Anthropic 代理 / 网关常见文案）。 */
    private val OVERFLOW_MARKERS = listOf(
        "context length", "context window", "maximum context",
        "context_length_exceeded", "context length exceeded",
        "prompt is too long", "input is too long", "too many tokens",
        "input tokens exceed", "requested tokens exceed", "exceeds the context",
        "token limit", "maximum number of tokens",
        "reduce the length", "上下文长度", "超出上下文"
    )

    /** cause 链嗅探深度上限（防环 / 防异常链过长）。 */
    private const val MAX_CAUSE_DEPTH = 6

    /** 异常（含 cause 链与 Http 响应体）是否表达「上下文超窗」。 */
    fun isOverflow(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (matches(current.message)) return true
            if (current is LlmException.Http && matches(current.body)) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun matches(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase()
        return OVERFLOW_MARKERS.any { lower.contains(it) }
    }
}
