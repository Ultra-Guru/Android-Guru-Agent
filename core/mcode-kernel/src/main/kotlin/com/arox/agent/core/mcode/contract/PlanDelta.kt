package com.arox.agent.core.mcode.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * PlanDelta（卷02 §7.3 / A2-10）。模型一次推理产出的「计划增量」：断言序列 + 候选动作，
 * 不是动作序列；每个候选动作的 `tool_id` 必须命中 `AssemblyPlan.selected`（L2）。
 * 字段与 `rk/schemas/plan_delta.schema.json` 逐字一致，`additionalProperties:false` 即 INV-01 护栏。
 */
@Serializable
data class PlanDelta(
    @SerialName("plan_delta_id") val planDeltaId: String,
    @SerialName("run_id") val runId: String,
    val step: Int,
    @SerialName("plan_epoch") val planEpoch: Int,
    @SerialName("assembly_id") val assemblyId: String,
    @SerialName("ground_snapshot_ref") val groundSnapshotRef: String,
    val intent: String,
    val target: String? = null,
    val subgoals: List<Subgoal> = emptyList(),
    @SerialName("candidate_actions") val candidateActions: List<CandidateAction>,
    @SerialName("incremental_note") val incrementalNote: JsonObject? = null,
    @SerialName("procedure_ref") val procedureRef: String? = null,
    @SerialName("consent_required") val consentRequired: Boolean = false,
) {
    init {
        require(step >= 0) { "step must be >= 0" }
    }
}

@Serializable
data class CandidateAction(
    @SerialName("tool_id") val toolId: String,
    val args: JsonObject,
    @SerialName("consent_required") val consentRequired: Boolean = false,
)

/** 子目标 = 断言（卷02 §7.3）；milestone 级子目标可声明允许回退到的锚点（S-18）。 */
@Serializable
data class Subgoal(
    val id: String,
    val assertion: String,
    val status: SubgoalStatus,
    @SerialName("allows_backtrack_to") val allowsBacktrackTo: List<String> = emptyList(),
)

@Serializable
enum class SubgoalStatus {
    satisfied,
    open,
    blocked_by_capability,
}

/** L1 用的 strict 形状（与 schema 文件同步；测试会交叉校验两者一致）。 */
object PlanDeltaShape {
    val candidateAction: ObjectShape = ObjectShape(
        required = listOf("tool_id", "args"),
        props = mapOf(
            "tool_id" to ShapeType.TString,
            "args" to ShapeType.TLooseObject,
            "consent_required" to ShapeType.TBool,
        ),
    )

    val subgoal: ObjectShape = ObjectShape(
        required = listOf("id", "assertion", "status"),
        props = mapOf(
            "id" to ShapeType.TString,
            "assertion" to ShapeType.TString,
            "status" to ShapeType.TString,
            "allows_backtrack_to" to ShapeType.TArray(ShapeType.TString),
        ),
    )

    val planDelta: ObjectShape = ObjectShape(
        required = listOf(
            "plan_delta_id", "run_id", "step", "plan_epoch", "assembly_id",
            "ground_snapshot_ref", "intent", "candidate_actions", "incremental_note",
        ),
        props = mapOf(
            "plan_delta_id" to ShapeType.TString,
            "run_id" to ShapeType.TString,
            "step" to ShapeType.TInt,
            "plan_epoch" to ShapeType.TInt,
            "assembly_id" to ShapeType.TString,
            "ground_snapshot_ref" to ShapeType.TString,
            "intent" to ShapeType.TString,
            "target" to ShapeType.Nullable(ShapeType.TString),
            "subgoals" to ShapeType.TArray(ShapeType.TObject(subgoal)),
            "candidate_actions" to ShapeType.TArray(ShapeType.TObject(candidateAction)),
            "incremental_note" to ShapeType.Nullable(ShapeType.TLooseObject),
            "procedure_ref" to ShapeType.Nullable(ShapeType.TString),
            "consent_required" to ShapeType.TBool,
        ),
    )

    /** 实例级 INV-01 判定：序列化文本里出现档位键即命中（模型输出多余字段会在 strict 解码时先被拒）。 */
    fun inv01Hit(serialized: String): Boolean = Inv01Guard.scanTextForTierKeys(serialized)
}
