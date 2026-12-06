package com.arox.agent.core.engine.thinking

import com.arox.agent.core.engine.ThinkingLevel

/**
 * AUTO 档自适应选档输入（#168）。
 *
 * @param userText 本轮用户输入（或步骤 prompt）——复杂度分类的主要文本信号。
 * @param historyToolCalls 历史工具调用总数（累计；长任务"深水区"信号）。
 * @param recentErrors 最近 3 轮错误数（错误恢复信号：出错 → 升档反思）。
 * @param iterationIndex 当前迭代序号（0 基或 1 基皆可，仅 `== 0` 判定探索期）。
 * @param planMode 是否 Plan 模式规划期（探索期保底信号）。
 */
data class AdaptiveInput(
    val userText: String,
    val historyToolCalls: Int,
    val recentErrors: Int,
    val iterationIndex: Int,
    val planMode: Boolean
)

/**
 * AUTO 档选档结果：档位 + 可解释理由（UI / 日志可见）。
 *
 * 理由为中文短语拼接关键因子，如
 * `代码/命令+2、风险词(rm -rf)+3 → 评分 5 → DEEP（风险词保底 DEEP）`，
 * 供 [ThinkingProfile.decisionReason] 注入 system prompt 与 UI 展示。
 */
data class AdaptiveDecision(val level: ThinkingLevel, val reason: String)

/**
 * AUTO 档自适应选档器：输入复杂度分类 → 按轮次动态选 [ThinkingLevel]（#168）。
 *
 * 文本信号检测与计分（长度 / 多步指示词 / 代码命令 / 风险词）委托共享核心
 * [ThinkingSignalAnalyzer]（与 code-engine 的 Coding 选档器共用一份词表与
 * 算术，防两模块漂移）；本类只保留 Agent 模式的**选档策略**：阈值映射、
 * 错误恢复升档与三条档位保底。
 *
 * ## 评分模型（共享四维 + 本类一维，全部因子写进 [AdaptiveDecision.reason]）
 *
 * | 维度 | 条件 | 加分 | 出处 |
 * |------|------|------|------|
 * | 文本长度 | > 500 字 +2；> 1500 字 +3（替换不叠加） | 长需求含隐式多步 | 共享 |
 * | 多步指示词 | 然后/接着/步骤/多任务 与词边界 first/then/step/plan（单字「先」误报已移除） | +2 | 共享 |
 * | 代码/命令含量 | ``` 代码块 / `$ ` 提示符 / git·npm·apt·gradle 等命令词 | +2 | 共享 |
 * | 强风险词 | rm -rf / 格式化 / 刷机 / factory reset / wipe | +3，**硬保底 DEEP** | 共享 |
 * | 弱风险词 | 删除 / 卸载 / uninstall | +1（不保底） | 共享 |
 * | 语境风险词 | 动作动词 +「权限」搭配 | +1（不保底） | 共享 |
 * | 错误恢复 | recentErrors > 0 | +2 且**显式升一档**（MAXIMUM 封顶） | 本类 |
 *
 * ## 总分 → 档位阈值
 *
 * | 总分 | 档位 |
 * |------|------|
 * | < 3 | LIGHT |
 * | 3..5 | STANDARD |
 * | 6..8 | DEEP |
 * | > 8 | MAXIMUM |
 *
 * ## 档位下限（在阈值结果之上取 max，可解释地写进理由）
 *
 * - 风险词命中 → 至少 **DEEP**（破坏性操作必须多方案对比 + 风险评估）；
 * - 探索期（iterationIndex == 0 且 planMode）→ 至少 **STANDARD**
 *   （规划期首轮需要完整 CoT 而非简思）；
 * - 长任务深水区（historyToolCalls > 15）→ 至少 **STANDARD**
 *   （大量工具调用后上下文复杂度上升，需要一致性与反思防跑偏）。
 *
 * ## 短平快
 *
 * 输入 < 80 字符且无任何指示词/代码/风险信号 → 评分必然 < 3 → LIGHT，
 * 理由标注「短平快」。该规则与阈值表天然一致，无需额外分支。
 *
 * 纯函数、无状态：同一 [AdaptiveInput] 永远得到同一决策。
 */
class AdaptiveThinkingSelector {

    /** @return 选档结果 + 可解释理由（UI/日志可见） */
    fun select(input: AdaptiveInput): AdaptiveDecision {
        val text = input.userText
        val analysis = ThinkingSignalAnalyzer.analyze(text)
        val factors = analysis.labels.toMutableList()
        var score = analysis.score

        // ── 本类专有维度：错误恢复（近期出错 → 加深一档反思）──
        if (input.recentErrors > 0) {
            score += 2; factors.add("错误恢复(${input.recentErrors}次)+2")
        }

        // ── 总分 → 基础档位 ──
        var level = when {
            score > ThinkingSignalAnalyzer.DEEP_SCORE_CEILING -> ThinkingLevel.MAXIMUM
            score >= ThinkingSignalAnalyzer.DEEP_SCORE_FLOOR -> ThinkingLevel.DEEP
            score >= ThinkingSignalAnalyzer.STANDARD_SCORE_FLOOR -> ThinkingLevel.STANDARD
            else -> ThinkingLevel.LIGHT
        }

        // ── 短平快标注（< 80 字符且零信号 → LIGHT，阈值表已保证；仅补理由可读性）──
        ThinkingSignalAnalyzer.quickLabel(text, factors.size)?.let { factors.add(it) }

        // ── 调整（升档 / 保底，逐条写进理由）──
        val adjustments = mutableListOf<String>()

        // 错误恢复升一档：评分 +2 之外显式保证「升一档」语义 —— 仅靠 +2 跨不过
        // 档位边界时会卡在原档（如零信号任务 0+2=2 仍是 LIGHT），故直接提升
        // 一档；MAXIMUM 已封顶不再升。
        if (input.recentErrors > 0) {
            level = when (level) {
                ThinkingLevel.LIGHT -> ThinkingLevel.STANDARD
                ThinkingLevel.STANDARD -> ThinkingLevel.DEEP
                ThinkingLevel.DEEP, ThinkingLevel.MAXIMUM -> ThinkingLevel.MAXIMUM
                ThinkingLevel.NONE, ThinkingLevel.AUTO -> level // 不可达（基础档位不含），穷举保护
            }
            adjustments.add("错误恢复升一档")
        }

        if (analysis.riskWord != null && level < ThinkingLevel.DEEP) {
            level = ThinkingLevel.DEEP
            adjustments.add("风险词保底DEEP")
        }
        if (input.iterationIndex == 0 && input.planMode && level < ThinkingLevel.STANDARD) {
            level = ThinkingLevel.STANDARD
            adjustments.add("规划期首轮保底STANDARD")
        }
        if (input.historyToolCalls > ThinkingSignalAnalyzer.DEEP_WATER_TOOL_CALLS && level < ThinkingLevel.STANDARD) {
            level = ThinkingLevel.STANDARD
            adjustments.add("长任务深水区(>${ThinkingSignalAnalyzer.DEEP_WATER_TOOL_CALLS}次调用)保底STANDARD")
        }

        val reason = ThinkingSignalAnalyzer.buildReason(factors, score, level.name, adjustments)
        return AdaptiveDecision(level, reason)
    }
}
