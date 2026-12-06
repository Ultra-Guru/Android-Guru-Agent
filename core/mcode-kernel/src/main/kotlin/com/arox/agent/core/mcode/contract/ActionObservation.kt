package com.arox.agent.core.mcode.contract

import com.arox.agent.core.mcode.verdict.ReasonCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Action / Observation（Spec 01 §4.2 统一事件流 + RK-Spec 执行器回执字段）。
 *
 * - Action：经聚合层下发的结构化调用；必须命中 `assembly.selected`，带 `receipt_id`（G12 幂等）与前驱
 *   `state_belief_id` / `alignment_check_id`（公理 G1）。
 * - Observation：执行器回传的结构化回执。**有且仅有一个 `author=executor` 的 final_reason_code**；
 *   `validator_results` 为命名验证器输出；大 payload 只存引用不内联。
 * 同一批次内 Action 串行执行（执行器 FSM：等待稳定 → 执行 → 回执），不存在并发派发。
 */
@Serializable
data class Action(
    val tool: String,
    val args: JsonObject,
    val namespace: String,
    @SerialName("receipt_id") val receiptId: String,
    @SerialName("assembly_id") val assemblyId: String,
    @SerialName("state_belief_id") val stateBeliefId: String,
    @SerialName("alignment_check_id") val alignmentCheckId: String,
    @SerialName("consent_id") val consentId: String? = null,
    @SerialName("procedure_id") val procedureId: String? = null,
    /** 调用携带的快照版本：执行端据此做乐观并发校验（B1）。 */
    @SerialName("capability_snapshot_version") val capabilitySnapshotVersion: Int,
    val step: Int,
) {
    init {
        require(tool.isNotBlank()) { "action tool must not be blank" }
        require(receiptId.isNotBlank()) { "receipt_id must not be blank" }
    }

    companion object {
        /** N-12：`receipt_id = run_id + node + attempt` 的规范拼接。 */
        fun receiptId(runId: String, node: String, attempt: Int): String = "$runId+$node+$attempt"
    }
}

@Serializable
data class ValidatorResult(
    /** 命名验证器名，如 `validate.aci`。 */
    val verifier: String,
    val passed: Boolean,
    val detail: String? = null,
    /** 程序化判定还是用户确认（A2-12 Report 阶段分列，不混算）。 */
    @SerialName("assert_source") val assertSource: AssertSource = AssertSource.PROGRAMMATIC,
)

@Serializable
enum class AssertSource { PROGRAMMATIC, USER_CONFIRMED }

@Serializable
data class Observation(
    val ok: Boolean,
    @SerialName("exit_code") val exitCode: Int? = null,
    @SerialName("validator_results") val validatorResults: List<ValidatorResult> = emptyList(),
    @SerialName("stderr_excerpt") val stderrExcerpt: String? = null,
    val truncated: Boolean = false,
    @SerialName("duration_ms") val durationMs: Long = 0,
    @SerialName("receipt_id") val receiptId: String,
    /** 唯一权威终态码，作者恒为 executor。 */
    @SerialName("final_reason_code") val finalReasonCode: ReasonCode,
    @SerialName("error_kind") val errorKind: String? = null,
    /** 归一化后的错误签名（A3-8：去路径 / 时间戳 / 随机 id / 行号抖动）。 */
    @SerialName("error_signature") val errorSignature: String? = null,
    @SerialName("cap_events") val capEvents: List<String> = emptyList(),
    @SerialName("ui_tree_hash") val uiTreeHash: String? = null,
    @SerialName("run_usage") val runUsage: RunUsage? = null,
    /** 大 payload 的引用（journal:// / blob://），不内联。 */
    @SerialName("output_ref") val outputRef: String? = null,
) {
    init {
        require(receiptId.isNotBlank()) { "receipt_id must not be blank" }
        require(durationMs >= 0) { "duration_ms must be >= 0" }
        if (ok) require(finalReasonCode == ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED) {
            "a successful receipt must carry ALL_REQUIRED_ASSERTIONS_PASSED, got $finalReasonCode"
        }
    }

    fun validatorsPassed(): Boolean = validatorResults.all { it.passed }

    companion object {
        fun success(
            receiptId: String,
            durationMs: Long,
            validators: List<ValidatorResult> = emptyList(),
        ) = Observation(
            ok = true,
            exitCode = 0,
            validatorResults = validators,
            durationMs = durationMs,
            receiptId = receiptId,
            finalReasonCode = ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED,
        )

        fun failure(
            receiptId: String,
            reasonCode: ReasonCode,
            durationMs: Long = 0,
            exitCode: Int? = null,
            errorKind: String? = null,
            errorSignature: String? = null,
            stderrExcerpt: String? = null,
            validators: List<ValidatorResult> = emptyList(),
            capEvents: List<String> = emptyList(),
        ) = Observation(
            ok = false,
            exitCode = exitCode,
            validatorResults = validators,
            stderrExcerpt = stderrExcerpt,
            durationMs = durationMs,
            receiptId = receiptId,
            finalReasonCode = reasonCode,
            errorKind = errorKind,
            errorSignature = errorSignature,
            capEvents = capEvents,
        )
    }
}

/** 一个批次（卷03 §3.4）：一次推理产出的 Action[]，执行器按校验点串行执行。 */
@Serializable
data class ActionBatch(
    @SerialName("batch_id") val batchId: String,
    @SerialName("assembly_id") val assemblyId: String,
    val actions: List<Action>,
    val checkpoints: List<BatchCheckpoint> = emptyList(),
    @SerialName("on_checkpoint_fail") val onCheckpointFail: String = "return_to_kernel_ground",
    @SerialName("on_cap_event") val onCapEvent: String = "abort_unissued_and_return_CAPABILITY_LOST",
)

@Serializable
data class BatchCheckpoint(
    @SerialName("after_step") val afterStep: Int,
    val require: String,
)

/**
 * 执行器结构化回执（A3-8 ExecutionResult）。执行器 → 聚合层 → 内核 S5 时的原始形态；
 * 内核把它折叠成 [Observation] + TraceEvent。`error_signature` 由执行器计算，不由模型生成。
 */
@Serializable
data class ExecutionResult(
    @SerialName("receipt_id") val receiptId: String,
    @SerialName("run_id") val runId: String,
    val step: Int,
    val ok: Boolean,
    @SerialName("exit_code") val exitCode: Int? = null,
    @SerialName("stdout_excerpt") val stdoutExcerpt: String? = null,
    @SerialName("stderr_excerpt") val stderrExcerpt: String? = null,
    val truncated: Boolean = false,
    @SerialName("duration_ms") val durationMs: Long = 0,
    @SerialName("error_kind") val errorKind: String? = null,
    @SerialName("error_signature") val errorSignature: String? = null,
    @SerialName("final_reason_code") val finalReasonCode: ReasonCode,
    @SerialName("ui_tree_hash") val uiTreeHash: String? = null,
    @SerialName("cap_events") val capEvents: List<String> = emptyList(),
    @SerialName("run_usage") val runUsage: RunUsage? = null,
    @SerialName("validator_results") val validatorResults: List<ValidatorResult> = emptyList(),
) {
    fun toObservation(): Observation = Observation(
        ok = ok,
        exitCode = exitCode,
        validatorResults = validatorResults,
        stderrExcerpt = stderrExcerpt,
        truncated = truncated,
        durationMs = durationMs,
        receiptId = receiptId,
        finalReasonCode = finalReasonCode,
        errorKind = errorKind,
        errorSignature = errorSignature,
        capEvents = capEvents,
        uiTreeHash = uiTreeHash,
        runUsage = runUsage,
    )
}
