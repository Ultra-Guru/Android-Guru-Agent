package com.arox.agent.core.engine.compression

import com.arox.agent.core.engine.ToolOutputEnvelope
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.logging.AppLogger
import com.arox.agent.core.logging.LogCategory
import com.arox.agent.core.tools.builtin.context.SessionContextArchive

/**
 * # Emergency Context Trimmer — 溢出恢复的最后手段（2026-12 上下文管理）
 *
 * 服务端已经报超窗、常规压缩器压不到目标时的三级硬裁剪（逐级加深，够用
 * 即停）。与常规压缩的立场差别：**保命优先**——先保证任务能继续，其次才
 * 是保上下文；但每一步丢弃的内容都先进归档（[SessionContextArchive]，
 * `ContextSearch` / `ContextFetch` 可取回），任务原文逐字重注入。
 *
 * | 级 | 动作 | 无损性 |
 * | --- | --- | --- |
 * | A | 旧工具结果硬截断（最近一轮工具结果原样保留） | 截断（原文此前已按预算截过；被丢的是尾部） |
 * | B | 丢弃最老的整轮（到最新一条用户消息为止；头部 System 块保留） | 归档无损 |
 * | C | 最后一轮自身超目标：轮内从最老的工具轮起丢弃，`[CURRENT TASK]` 逐字重注入 | 归档无损 |
 *
 * 纯函数式地修改入参列表（`clear + addAll` 整体替换，与压缩器同款写法）；
 * 线程模型同压缩器——引擎循环协程单写。
 */
object EmergencyContextTrimmer {

    /** 裁剪报告（并入 `ContextCompressed` 事件的计数字段）。 */
    data class Report(
        val truncatedResults: Int,
        val droppedMessages: Int,
        val taskNoteInjected: Boolean
    ) {
        companion object {
            val NONE = Report(0, 0, false)
        }
    }

    /**
     * @param targetTokens 目标上限（历史 + [fixedOverheadTokens] 的估算口径）
     * @param archive 被丢弃消息的归档目的地（null = 不归档，仅测试 / 无归档装配）
     * @param scale 估算校准比例（与调用方门径一致）
     */
    fun trim(
        history: MutableList<LlmMessage>,
        targetTokens: Int,
        archive: SessionContextArchive?,
        fixedOverheadTokens: Int = 0,
        scale: Float = 1f
    ): Report {
        var truncated = 0
        var dropped = 0
        var taskNoteInjected = false
        fun total(): Int = TokenEstimator.estimateHistory(history, scale) + fixedOverheadTokens

        if (total() <= targetTokens) return Report.NONE

        // ── A：旧工具结果硬截断（最近一轮工具结果保持原样——模型正要读它们）──
        val lastToolTurn = toolTurnIndices(history).lastOrNull() ?: -1
        for (index in history.indices) {
            val message = history[index]
            if (index >= lastToolTurn || message !is LlmMessage.ToolResult) continue
            val envelope = ToolOutputEnvelope.unwrapOrNull(message.content)
            val payload = envelope?.payload ?: message.content
            if (payload.length <= HARD_RESULT_CHARS) continue
            val cut = payload.take(HARD_HEAD_CHARS) +
                "\n…[truncated to recover from context overflow]…\n" + payload.takeLast(HARD_TAIL_CHARS)
            history[index] = LlmMessage.ToolResult(
                toolCallId = message.toolCallId,
                content = envelope?.let { ToolOutputEnvelope.wrap(it.toolName, it.toolCallId, cut) } ?: cut
            )
            truncated++
        }
        if (total() <= targetTokens) return Report(truncated, dropped, taskNoteInjected)

        // ── B：丢弃最老的整轮（到最新一条用户消息为止；头部 System 块保留）──
        val systemEnd = CompressionBoundary.leadingSystemEnd(history)
        val lastUser = history.indexOfLast { it is LlmMessage.User }
        if (lastUser > systemEnd) {
            val toDrop = history.subList(systemEnd, lastUser).toList()
            archiveSafely(archive, toDrop)
            val head = history.subList(0, systemEnd).toList()
            val tail = history.subList(lastUser, history.size).toList()
            history.clear()
            history.addAll(head)
            history.addAll(tail)
            dropped += toDrop.size
        }
        if (total() <= targetTokens) return Report(truncated, dropped, taskNoteInjected)

        // ── C：最后一轮自身超目标 → 轮内切中段，任务原文逐字重注入 ──
        val firstUser = history.indexOfFirst { it is LlmMessage.User }
        if (firstUser >= 0) {
            val turnsAfter = toolTurnIndices(history).filter { it > firstUser }
            if (turnsAfter.size > KEEP_RECENT_TOOL_TURNS) {
                val keepFrom = turnsAfter[turnsAfter.size - KEEP_RECENT_TOOL_TURNS]
                val taskText = (history[firstUser] as LlmMessage.User).content
                val toDrop = history.subList(firstUser, keepFrom).toList()
                archiveSafely(archive, toDrop)
                val head = history.subList(0, firstUser).toList()
                val tail = history.subList(keepFrom, history.size).toList()
                history.clear()
                history.addAll(head)
                history.add(CompressionBoundary.currentTaskNote(taskText))
                history.addAll(tail)
                dropped += toDrop.size
                taskNoteInjected = true
            }
        }
        return Report(truncated, dropped, taskNoteInjected)
    }

    // ── 内部 ─────────────────────────────────────────────────────────

    /** 工具轮下标（携带 tool_calls 的 Assistant 消息）。 */
    private fun toolTurnIndices(history: List<LlmMessage>): List<Int> = history.indices.filter { index ->
        (history[index] as? LlmMessage.Assistant)?.toolCalls?.isNotEmpty() == true
    }

    /** 归档失败不阻断裁剪（保命优先），留痕即可。 */
    private fun archiveSafely(archive: SessionContextArchive?, messages: List<LlmMessage>) {
        if (archive == null || messages.isEmpty()) return
        runCatching { archive.appendArchived(messages) }
            .onFailure { e ->
                AppLogger.instance.warn(
                    LogCategory.ENGINE, "EmergencyContextTrimmer",
                    "溢出恢复裁剪的消息归档失败（本次丢弃不可检索）: ${e.message}"
                )
            }
    }

    /** A 级硬截断：保留最近一轮之外的结果正文上限 / 头部 / 尾部字符数。 */
    private const val HARD_RESULT_CHARS = 1_200
    private const val HARD_HEAD_CHARS = 400
    private const val HARD_TAIL_CHARS = 200

    /** C 级切分时原样保留的最近工具轮数。 */
    private const val KEEP_RECENT_TOOL_TURNS = 2
}
