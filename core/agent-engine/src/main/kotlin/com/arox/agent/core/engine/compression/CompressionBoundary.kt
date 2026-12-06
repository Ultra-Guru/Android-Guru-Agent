package com.arox.agent.core.engine.compression

import com.arox.agent.core.llm.LlmMessage

/**
 * # Compression Boundary — 压缩切点与头部的公共规则（2026-12 上下文管理）
 *
 * 滑动窗口与 LLM 摘要两个压缩器各自维护过一份切点逻辑，三处长期带病：
 *
 * 1. **摘要累积**：`systemEnd` 只保护 `history[0]`——第 2 次压缩起，
 *    第 1 次的摘要 System 消息落进「被压缩段」却又被整体保留在头部，
 *    每压一次多一条 `[CONTEXT COMPRESSED]`，永不合并；
 * 2. **切在任务中段**：按条数硬切，保留窗首条常是某轮工具调用的中段
 *    ——当前任务的用户原文被压进摘要（还可能被截断），模型只剩转述；
 * 3. `history[0] is System` 的假设：真实系统提示词不入历史，头部连续
 *    System 块其实全是压缩产物（摘要 + 归档检索单）。
 *
 * 本对象是两个压缩器的单一事实源：
 *
 * - [leadingSystemEnd]：头部连续 System 块的终点；
 * - [resolvePreserveStart]：保留窗起点 = 条数切点 → 孤儿 ToolResult 回扩
 *   （既有 CR #D2）→ **轮次对齐**（≤ [MAX_TURN_ALIGN_LOOKBACK] 条内回看
 *   到 User 轮首则整轮保留；更远则维持中段切，交给 [rebuild] 的任务
 *   原文重注入）；
 * - [rebuild]：头部只留「非压缩产物」的 System；旧摘要折进新摘要后丢弃；
 *   归档检索单交给 ArchivingCompressor 压缩后重新 upsert；保留窗内没有
 *   用户消息时，把最新用户原文逐字重注入为 `[CURRENT TASK]` 注记。
 */
internal object CompressionBoundary {

    /** 轮次对齐的最大回看条数（再远就不值得为对齐多保留一截）。 */
    const val MAX_TURN_ALIGN_LOOKBACK = 8

    /** 任务原文重注入的注记前缀（引擎 `injectSystemContext` 等产物不带此前缀）。 */
    const val CURRENT_TASK_PREFIX = "[CURRENT TASK]\n"
    private const val CURRENT_TASK_SUFFIX = "\n[END CURRENT TASK]"

    /** 任务原文重注入的最大字符数（与摘要器对用户原文的放宽上限同档）。 */
    const val CURRENT_TASK_MAX_CHARS = 1_000

    /** 头部连续 System 块的终点（下标；无则 0）。 */
    fun leadingSystemEnd(history: List<LlmMessage>): Int {
        var end = 0
        while (end < history.size && history[end] is LlmMessage.System) end++
        return end
    }

    /**
     * 保留窗起点：`history.size - preserveRecent` 起，向前回扩到配对安全
     * 且（可能的话）User 轮首。返回值 ≤ systemEnd 表示无可压缩段。
     */
    fun resolvePreserveStart(history: List<LlmMessage>, systemEnd: Int, preserveRecent: Int): Int {
        var start = maxOf(systemEnd, history.size - preserveRecent)
        // CR #D2：保留窗首条不得是孤儿 ToolResult（配对被切 → 下次请求 400）
        while (start > systemEnd && history[start] is LlmMessage.ToolResult) start--
        // 轮次对齐：窗口首条落在任务中段时，近处有 User 轮首则整轮保留
        var aligned = start
        var steps = 0
        while (aligned > systemEnd && steps < MAX_TURN_ALIGN_LOOKBACK && history[aligned] !is LlmMessage.User) {
            aligned--
            steps++
        }
        if (aligned > systemEnd && history[aligned] is LlmMessage.User) start = aligned
        return start
    }

    /** 是否为压缩产物：摘要 System（两个压缩器的历史前缀都在内）。 */
    fun isCompressionSummary(message: LlmMessage): Boolean =
        message is LlmMessage.System &&
            (message.content.startsWith("[CONTEXT COMPRESSED]") ||
                message.content.startsWith("[COMPRESSED CONTEXT"))

    /** 头部里的旧摘要（类型化视图——调用方免做不安全的类型收窄）。 */
    fun compressionSummaries(head: List<LlmMessage>): List<LlmMessage.System> =
        head.filterIsInstance<LlmMessage.System>().filter { isCompressionSummary(it) }

    /** 是否为归档检索单（ArchivingCompressor 压缩后按最新计数重新 upsert）。 */
    fun isArchiveNote(message: LlmMessage): Boolean =
        message is LlmMessage.System && message.content.startsWith("[CONTEXT ARCHIVE] ")

    /**
     * 压缩后重建历史：`keptHead + 新摘要 + （必要时）任务原文注记 + 保留段`。
     *
     * @param head 压缩前的头部 System 块（[leadingSystemEnd] 之前）
     * @param preserved 保留段（起点 [resolvePreserveStart] 之后）
     * @param summary 新摘要 System 消息
     * @param latestUserText 全史最后一条用户消息原文（null = 全史无用户消息）
     * @return 是否注入了任务原文注记
     */
    fun rebuild(
        history: MutableList<LlmMessage>,
        head: List<LlmMessage>,
        preserved: List<LlmMessage>,
        summary: LlmMessage.System,
        latestUserText: String?
    ): Boolean {
        history.clear()
        head.filterNot { isCompressionSummary(it) || isArchiveNote(it) }
            .forEach { history.add(it) }
        history.add(summary)
        // 单任务长会话被从任务中段切开：保留窗里没有任何用户消息 → 任务原文
        // 逐字重注入（摘要可能是转述，当前指令必须一字不差）
        var injected = false
        if (latestUserText != null && preserved.none { it is LlmMessage.User }) {
            history.add(currentTaskNote(latestUserText))
            injected = true
        }
        history.addAll(preserved)
        return injected
    }

    /** 任务原文注记（逐字，限长）。 */
    fun currentTaskNote(userText: String): LlmMessage.System =
        LlmMessage.System(
            CURRENT_TASK_PREFIX + userText.take(CURRENT_TASK_MAX_CHARS) + CURRENT_TASK_SUFFIX
        )

    /** 全史最后一条用户消息原文（压缩前调用——保留段可能已不含它）。 */
    fun latestUserText(history: List<LlmMessage>): String? =
        history.filterIsInstance<LlmMessage.User>().lastOrNull()?.content?.takeIf { it.isNotBlank() }
}
