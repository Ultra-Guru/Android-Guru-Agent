package com.arox.agent.core.mcode.context

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.mcode.verdict.TerminalVerdict
import com.arox.agent.core.mcode.verdict.Verdict
import com.arox.agent.core.mcode.verdict.VerdictLevel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * 上下文坍缩信号（卷04 §8.5）。
 *
 * - [CONTRADICTORY_NOTES]：同 functional_key 的冲突 delta（两条都保留并标 conflict）→ 强制 DELIBERATE；
 * - [OPEN_CONSTRAINTS_LOST]：open_constraints 为空但 terminal_spec_ref 非空，或少于期望条数 → 从 TerminalSpec 重建，不猜；
 * - [STATE_CARRY_LOST]：期望携带却无 state_carry_ref → NEEDS_CLARIFICATION（逐键核对在 [CarryChecker]）；
 * - [FULL_REWRITE]：plan_notes.mode 不是 incremental_delta → 契约红灯。
 */
enum class CollapseSignal { CONTRADICTORY_NOTES, OPEN_CONSTRAINTS_LOST, STATE_CARRY_LOST, FULL_REWRITE }

/**
 * ContextCurator（卷04 §8.1–8.5 + 附录 A4-1）—— plan_notes 与观察窗口的确定性策展。
 *
 * M-05：所有决策都是确定性规则，不调用 LLM；M-04：只接受增量 delta；A4-1：use_count / 正负反馈
 * 只来自执行回执与终态判定，模型自述一律不计（模型只能写 author_hint）。
 * 所有方法都返回新的不可变对象（data class copy），不就地修改入参。
 *
 * 不变量：open_constraints 与 state_carry_ref 永不剪；被剪的 recent_observations 必留 pruned_hash（M-14）。
 * item_count 的确定性定义：plan_notes.entries + recent_observations.items + open_constraints（见 [itemCount]）。
 * 非线程安全：与内核循环同协程使用。
 */
class ContextCurator(private val constants: RkConstants = RkConstants.DEFAULT) {

    /**
     * M-04 增量 delta：追加一条笔记。同 entry_id 的 delta 原位替换（重放同一 delta 不产生重复条目）。
     * functional_key 取 [functionalKey]（text 的首个空白前 token）；同 key 的条目两条都保留并标 conflict=true，
     * 冲突标记按整个 key 分组重算（§8.5：冲突不消除、不合并，交给 DELIBERATE）。
     */
    fun applyNoteDelta(notes: PlanNotes, note: PlanNote): PlanNotes {
        require(note.entryId.isNotBlank()) { "plan note entry_id must not be blank" }
        require(note.text.isNotBlank()) { "plan note text must not be blank" }
        val merged = notes.entries.toMutableList()
        val existing = merged.indexOfFirst { it.entryId == note.entryId }
        if (existing >= 0) merged[existing] = note else merged += note
        val keyCounts = HashMap<String, Int>()
        merged.forEach { e ->
            val key = functionalKey(e.text)
            if (key.isNotEmpty()) keyCounts[key] = (keyCounts[key] ?: 0) + 1
        }
        val resolved = merged.map { e ->
            val key = functionalKey(e.text)
            e.copy(conflict = key.isNotEmpty() && keyCounts.getValue(key) > 1)
        }
        return notes.copy(entries = resolved)
    }

    /**
     * A4-1：use_count 只在该条目被原样写入装配（调用方判定）**且**执行器返回非 SCHEMA_INVALID 结果时 +1。
     * 模型自述一律不加；未命中的 entry_id 原样返回。命中时 feedback.source 记入 execution_receipt
     * （只保留 M-15 白名单内的来源 token，非白名单 token 不被策展器传播）。
     */
    fun onUse(notes: PlanNotes, entryId: String, executorOutcomeWasSchemaInvalid: Boolean): PlanNotes {
        if (executorOutcomeWasSchemaInvalid) return notes
        if (notes.entries.none { it.entryId == entryId }) return notes
        return notes.copy(
            entries = notes.entries.map { e ->
                if (e.entryId != entryId) {
                    e
                } else {
                    e.copy(
                        useCount = e.useCount + 1,
                        feedback = e.feedback.copy(source = mergeSource(e.feedback, SOURCE_EXECUTION_RECEIPT)),
                    )
                }
            },
        )
    }

    /**
     * A4-1：positive 只在终态程序化 SUCCESS（verdict=SUCCESS、level≠KERNEL_SELF、reason_code=ALL_REQUIRED_ASSERTIONS_PASSED）
     * 时对每条笔记 +1，来源记 terminal_verdict；negative 只由终态映射（非 SUCCESS 的终态，reason_code 执行器权威）+1，
     * 来源记 reason_code。KERNEL_SELF 自评的 SUCCESS 两者都不计（G2）。
     */
    fun onTerminal(notes: PlanNotes, verdict: TerminalVerdict): PlanNotes {
        val positive = isProgrammaticSuccess(verdict)
        val negative = verdict.verdict != Verdict.SUCCESS
        if (!positive && !negative) return notes
        return notes.copy(
            entries = notes.entries.map { e ->
                val fb = e.feedback
                when {
                    positive -> e.copy(feedback = fb.copy(positive = fb.positive + 1, source = mergeSource(fb, SOURCE_TERMINAL_VERDICT)))
                    else -> e.copy(feedback = fb.copy(negative = fb.negative + 1, source = mergeSource(fb, SOURCE_REASON_CODE)))
                }
            },
        )
    }

    /**
     * 剪枝（卷04 §8.4）：窗口只留最近 K 条；被剪的观察 id 列表留 pruned_hash = RkJson.hashRef(canonical(id 列表))
     * （M-14，回放时可从 TraceEvent[] 全量重建）。本次没有剪掉任何内容时保留原有 pruned_hash。
     * open_constraints 与 state_carry_ref 永不剪；plan_notes 只走增量 delta，这里不动。
     * 返回新上下文，item_count 按 [itemCount] 重算。窗口内已合规时为幂等 no-op。
     */
    fun prune(context: CognitiveContext): CognitiveContext {
        val k = effectiveK(context)
        val items = context.recentObservations.items
        val prunedIds = if (items.size > k) items.subList(0, items.size - k) else emptyList()
        val kept = if (items.size > k) items.takeLast(k) else items
        val prunedHash = if (prunedIds.isEmpty()) context.recentObservations.prunedHash else prunedHashRef(prunedIds)
        val window = RecentObservations(k = k, items = kept, prunedHash = prunedHash)
        return context.copy(recentObservations = window, itemCount = itemCount(context.planNotes, window, context.openConstraints))
    }

    /** 追加一条观察引用到最近窗口（K）：超出 K 时淘汰最旧的一条并留 pruned_hash；item_count 同步更新。 */
    fun recordObservation(context: CognitiveContext, observationRef: String): CognitiveContext {
        require(observationRef.isNotBlank()) { "observation ref must not be blank" }
        val k = effectiveK(context)
        val extended = context.recentObservations.items + observationRef
        val dropped = if (extended.size > k) extended.dropLast(k) else emptyList()
        val kept = if (extended.size > k) extended.takeLast(k) else extended
        val prunedHash = if (dropped.isEmpty()) context.recentObservations.prunedHash else prunedHashRef(dropped)
        val window = RecentObservations(k = k, items = kept, prunedHash = prunedHash)
        return context.copy(recentObservations = window, itemCount = itemCount(context.planNotes, window, context.openConstraints))
    }

    /**
     * 上下文坍缩检测（卷04 §8.5）。信号顺序固定为枚举顺序。
     * - 笔记冲突：任一条目 conflict=true，或存在同 functional_key 的多条笔记（重算，不信任外部标记）；
     * - open_constraints 丢失：terminal_spec_ref 非空却无约束，或条数少于 [expectedConstraintCount]；
     * - state_carry_ref 丢失：[expectStateCarry] 为真却没有引用（逐键丢失由 [CarryChecker] 判定）；
     * - 全量重写：plan_notes.mode 与常量 planNotesMode（incremental_delta）不一致。
     */
    fun collapseSignals(
        context: CognitiveContext,
        expectedConstraintCount: Int = 0,
        expectStateCarry: Boolean = false,
    ): List<CollapseSignal> {
        val signals = mutableListOf<CollapseSignal>()
        if (hasContradictoryNotes(context.planNotes)) signals += CollapseSignal.CONTRADICTORY_NOTES
        val constraintsLost =
            (context.terminalSpecRef != null && context.openConstraints.isEmpty()) ||
                (expectedConstraintCount > 0 && context.openConstraints.size < expectedConstraintCount)
        if (constraintsLost) signals += CollapseSignal.OPEN_CONSTRAINTS_LOST
        if (expectStateCarry && context.stateCarryRef == null) signals += CollapseSignal.STATE_CARRY_LOST
        if (context.planNotes.notesMode != PlanNotes.MODE_INCREMENTAL_DELTA ||
            context.planNotes.notesMode != constants.planNotesMode
        ) {
            signals += CollapseSignal.FULL_REWRITE
        }
        return signals
    }

    /** 剪枝触发条件：item_count（记录值或重算值）> S-04 max_context_items，或观察窗口超过 K。 */
    fun shouldPrune(context: CognitiveContext): Boolean =
        context.itemCount > constants.maxContextItems ||
            itemCount(context) > constants.maxContextItems ||
            context.recentObservations.items.size > effectiveK(context)

    /** item_count 的确定性定义：plan_notes.entries + recent_observations.items + open_constraints。 */
    fun itemCount(context: CognitiveContext): Int =
        itemCount(context.planNotes, context.recentObservations, context.openConstraints)

    private fun itemCount(notes: PlanNotes, window: RecentObservations, constraints: List<String>): Int =
        notes.entries.size + window.items.size + constraints.size

    /** 窗口 K：上下文自带的 k（可随设备档 / 任务族调整，A4-4）优先，非法值回退到 M-06 默认。 */
    private fun effectiveK(context: CognitiveContext): Int =
        context.recentObservations.k.takeIf { it > 0 } ?: constants.recentObservationsK

    private fun isProgrammaticSuccess(verdict: TerminalVerdict): Boolean =
        verdict.verdict == Verdict.SUCCESS &&
            verdict.level != VerdictLevel.KERNEL_SELF &&
            verdict.reasonCode == ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED

    private fun hasContradictoryNotes(notes: PlanNotes): Boolean {
        if (notes.entries.any { it.conflict }) return true
        val seen = HashSet<String>()
        notes.entries.forEach { e ->
            val key = functionalKey(e.text)
            if (key.isNotEmpty() && !seen.add(key)) return true
        }
        return false
    }

    /**
     * feedback.source 是 '+' 拼接的来源集合：只保留 M-15 白名单 token，按白名单顺序输出。
     * 基类默认标签（计数全零且仍是默认值）不代表已发生的反馈，视为尚无来源；非白名单 token 不被策展器传播。
     */
    private fun mergeSource(feedback: PlanNoteFeedback, added: String): String {
        val tokens = if (feedback == PlanNoteFeedback()) {
            emptySet()
        } else {
            feedback.source.split(FEEDBACK_SOURCE_SEPARATOR).filter { it in constants.feedbackSourceAllowlist }.toSet()
        }
        val merged = if (added in constants.feedbackSourceAllowlist) tokens + added else tokens
        return constants.feedbackSourceAllowlist.filter { it in merged }.joinToString(FEEDBACK_SOURCE_SEPARATOR)
    }

    companion object {
        const val SOURCE_EXECUTION_RECEIPT: String = "execution_receipt"
        const val SOURCE_TERMINAL_VERDICT: String = "terminal_verdict"
        const val SOURCE_REASON_CODE: String = "reason_code"
        const val FEEDBACK_SOURCE_SEPARATOR: String = "+"

        /** functional_key 简化规则：text 的首个空白分隔 token；空白文本得到空串（不参与冲突检测）。 */
        fun functionalKey(text: String): String {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return ""
            return trimmed.takeWhile { !it.isWhitespace() }
        }

        /** 被剪 id 列表的规范哈希：RkJson.hashRef(canonical(JsonArray(ids)))。 */
        fun prunedHashRef(prunedIds: List<String>): String =
            RkJson.hashRef(JsonArray(prunedIds.map { JsonPrimitive(it) }))
    }
}
