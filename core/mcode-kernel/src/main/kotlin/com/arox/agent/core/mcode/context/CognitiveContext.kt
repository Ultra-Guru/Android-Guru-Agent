package com.arox.agent.core.mcode.context

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * CognitiveContext（卷04 §8.1，schema `cx@1`）—— 卷02 §1 的黑盒字段定形。
 *
 * 没有自由文本历史字段：把 Observation 拼成文本再喂模型是卷02 §16 反模式 #1，契约测试直接红灯。
 * plan_notes 只允许增量 delta（M-04）；最近观察窗口 K 条（M-06）剪枝必须留 `pruned_hash`（M-14）；
 * `open_constraints` 与 `StateCarry.must_carry` 永不剪。
 */
@Serializable
data class PlanNoteFeedback(
    val positive: Int = 0,
    val negative: Int = 0,
    /** A4-1 白名单：execution_receipt | terminal_verdict | reason_code（模型自评只能写 author_hint）。 */
    val source: String = "execution_receipt+terminal_verdict",
)

@Serializable
data class PlanNote(
    @SerialName("entry_id") val entryId: String,
    val text: String,
    @SerialName("use_count") val useCount: Int = 0,
    val feedback: PlanNoteFeedback = PlanNoteFeedback(),
    /** 模型可写，但不参与排序、不计 use_count、不触发淘汰。 */
    @SerialName("author_hint") val authorHint: String? = null,
    val source: String = "deterministic_curator",
    /** 同 functional_key 冲突的另一条（卷04 §8.5 上下文坍缩检测）：两条都保留并标 conflict。 */
    val conflict: Boolean = false,
)

@Serializable
data class PlanNotes(
    /** M-04：恒为 incremental_delta；全量重写是契约红灯。 */
    val notesMode: String = MODE_INCREMENTAL_DELTA,
    val entries: List<PlanNote> = emptyList(),
    val curator: String = "deterministic_rules",
    @SerialName("persist_across_sessions") val persistAcrossSessions: Boolean = false,
) {
    init {
        require(notesMode == MODE_INCREMENTAL_DELTA) { "plan_notes must stay incremental_delta (M-04 / C-07)" }
        require(!persistAcrossSessions) { "plan_notes never persist across sessions (M-01)" }
    }

    companion object {
        const val MODE_INCREMENTAL_DELTA: String = "incremental_delta"
    }
}

@Serializable
data class RecentObservations(
    val k: Int = 5,
    val items: List<String> = emptyList(),
    @SerialName("pruned_hash") val prunedHash: String? = null,
)

/**
 * StateCarry（卷04 §2.3）：必须向前携带的中间状态。丢失即 `NEEDS_CLARIFICATION`，不靠反思回忆；
 * 进程死亡后的真源是 TaskJournal（从检查点重建，不从模型上下文重建）。
 */
@Serializable
data class CarryItem(
    val key: String,
    val value: String,
    val source: String,
    @SerialName("must_carry") val mustCarry: Boolean = true,
    val until: String? = null,
)

@Serializable
data class StateCarry(
    @SerialName("carry_id") val carryId: String,
    @SerialName("run_id") val runId: String,
    val items: List<CarryItem> = emptyList(),
    @SerialName("checked_at_steps") val checkedAtSteps: List<Int> = emptyList(),
    @SerialName("on_loss") val onLoss: String = "NEEDS_CLARIFICATION",
) {
    fun mustCarryKeys(): Set<String> = items.filter { it.mustCarry }.map { it.key }.toSet()

    /** 在校验点核对：上一轮的 must_carry 键是否仍在。 */
    fun lostKeys(previous: Set<String>): Set<String> = previous - mustCarryKeys()
}

@Serializable
data class CognitiveContext(
    @SerialName("context_id") val contextId: String,
    @SerialName("run_id") val runId: String,
    @SerialName("plan_notes") val planNotes: PlanNotes = PlanNotes(),
    @SerialName("recent_observations") val recentObservations: RecentObservations = RecentObservations(),
    @SerialName("open_constraints") val openConstraints: List<String> = emptyList(),
    @SerialName("state_carry_ref") val stateCarryRef: String? = null,
    @SerialName("assembly_ref") val assemblyRef: String? = null,
    @SerialName("terminal_spec_ref") val terminalSpecRef: String? = null,
    @SerialName("item_count") val itemCount: Int = 0,
    @SerialName("schema_version") val schemaVersion: String = SCHEMA_VERSION,
    /** M-22：续跑重建的上下文必须标记，不等于原对象、不写回跨 run 存储。 */
    val reconstructed: Boolean = false,
) {
    companion object {
        const val SCHEMA_VERSION: String = "cx@1"
    }
}
