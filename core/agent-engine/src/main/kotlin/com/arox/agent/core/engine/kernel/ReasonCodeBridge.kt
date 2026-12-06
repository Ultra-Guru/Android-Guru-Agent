package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.orchestrator.FailureClass
import com.arox.agent.core.engine.task.RecoveryAction
import com.arox.agent.core.mcode.error.CauseCode
import com.arox.agent.core.mcode.error.ErrorTaxonomy
import com.arox.agent.core.mcode.error.ErrorVocabulary
import com.arox.agent.core.mcode.error.FailureCategory
import com.arox.agent.core.mcode.error.RecoveryRoute
import com.arox.agent.core.mcode.error.UnifiedError
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.tools.ToolErrorCode

/**
 * 既有引擎词汇 ↔ 内核统一错误分类（Spec 2.2 修订 B2：五套词汇一张表，方向 engine → kernel）。
 *
 * - [ToolErrorCode]（tool-registry）→ [CauseCode]：按 slug 查 [ErrorTaxonomy.TOOL_ERROR_CODE]；
 * - [FailureClass]（legacy FailureClassifier）→ [CauseCode]：TRANSIENT / TIMEOUT / PERMISSION / FATAL 四类；
 * - [CauseCode] → [FailureClass]：给仍在消费 legacy 分类器的调用方一个反向视图；
 * - [RecoveryRoute] → [RecoveryAction]：内核处置路线 → 既有任务状态机的恢复动作；
 * - [ReasonCode]（执行器 final_reason_code）→ [CauseCode]：A3-2 映射（不削表）；
 * - [ToolErrorCode] → [ReasonCode]：引擎侧派发端口写回执的原子码口径（6 码封闭，error_kind 保留原 slug）。
 * 本桥只做查表，不发明新分类；查不到一律 CODE_ERROR 并保留原码。
 */
object ReasonCodeBridge {

    fun toCause(code: ToolErrorCode): CauseCode =
        ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, code.slug).cause

    /** DCP 结果码（`STALE_CONFIRM_TOKEN` / `DENIED_BY_USER` / …，§4.4）→ [CauseCode]：查 [ErrorTaxonomy.DCP] 单表。 */
    fun toCause(dcpCode: String): CauseCode =
        ErrorTaxonomy.map(ErrorVocabulary.DCP, dcpCode).cause

    /**
     * DCP 结果码 → 执行器原子 [ReasonCode]（§4.4 规则 1/2 的执行端口回执口径）：
     * - 同意类（拒绝 / 需 token）→ [ReasonCode.CONSENT_REQUIRED]（重放同一调用无用，A3-2 含 CONSENT_DENIED）；
     * - 陈旧 token → [ReasonCode.SLOT_STALE]（需要重跑 preflight 取新 token，不是同一调用可解决的）；
     * - 能力 / 装配类（权限档位不足 / 未知意图）→ [ReasonCode.CAPABILITY_UNAVAILABLE]；
     * - 参数类 → [ReasonCode.SCHEMA_INVALID]；
     * - 渠道拒绝 / 执行 / 验证失败 → [ReasonCode.PRECONDITION_FAILED]（`error_kind` 保留原码）。
     */
    fun toReasonCode(dcpCode: String): ReasonCode = when (dcpCode) {
        "DENIED_BY_USER", "CONFIRM_TOKEN_REQUIRED" -> ReasonCode.CONSENT_REQUIRED
        "STALE_CONFIRM_TOKEN" -> ReasonCode.SLOT_STALE
        "DEVICE_PERMISSION_REQUIRED", "UNKNOWN_INTENT" -> ReasonCode.CAPABILITY_UNAVAILABLE
        "INVALID_PARAMS" -> ReasonCode.SCHEMA_INVALID
        else -> ReasonCode.PRECONDITION_FAILED
    }

    /**
     * [ToolErrorCode]（tool-registry 结构化码）→ 执行器原子 [ReasonCode]（回执 `final_reason_code`）。
     *
     * 执行器只能产出 6 个原子码（A3-2：映射不是替换，不得削表），本表是引擎侧派发端口写回执的唯一口径：
     * - 参数类（JSON / 缺参 / 非法参数）→ [ReasonCode.SCHEMA_INVALID]；
     * - 权限 / 沙箱 → [ReasonCode.CONSENT_REQUIRED]（授权后才可能继续，重放同一调用无用）；
     * - 超时 → [ReasonCode.TIMEOUT]；
     * - 其余（资源不存在 / 执行失败 / 取消）→ [ReasonCode.PRECONDITION_FAILED]，`error_kind` 原样保留原 slug。
     */
    fun toReasonCode(code: ToolErrorCode): ReasonCode = when (code) {
        ToolErrorCode.INVALID_JSON,
        ToolErrorCode.MISSING_ARGUMENT,
        ToolErrorCode.INVALID_ARGUMENT,
        -> ReasonCode.SCHEMA_INVALID
        ToolErrorCode.PERMISSION_DENIED,
        ToolErrorCode.SANDBOX_VIOLATION,
        -> ReasonCode.CONSENT_REQUIRED
        ToolErrorCode.TIMEOUT -> ReasonCode.TIMEOUT
        ToolErrorCode.NOT_FOUND,
        ToolErrorCode.EXECUTION_FAILED,
        ToolErrorCode.CANCELLED,
        -> ReasonCode.PRECONDITION_FAILED
    }

    fun toCause(failure: FailureClass): CauseCode =
        ErrorTaxonomy.map(ErrorVocabulary.FAILURE_CLASS, failure.name).cause

    /**
     * CauseCode → legacy [FailureClass]（**重试语义**视图，Spec 2.2 B2）：
     * - FATAL：重放同一调用必然同样失败（代码/参数/装配/预算），或恢复动作
     *   是「重新接地 / 换路」而非重放（感知失效类 —— REGROUND ≠ retry）；
     * - PERMISSION：授权或换路后才能继续，重试同一调用无用；
     * - TRANSIENT：环境抖动 / IPC / 进程生命周期 —— 值得有界退避重试。
     * 供 [com.arox.agent.core.engine.orchestrator.FailureClassifier] 的结构化
     * 错误码路径与旧调用方消费；与本文件 toCause 的反向视图语义一致但按
     * 重试后果重排（PERCEPTION / BUDGET 归 FATAL：重新接地与预算耗尽都
     * 不是「再试一次同一调用」能解决的）。
     */
    fun toFailureClass(cause: CauseCode): FailureClass = when (cause.category) {
        FailureCategory.CODE,
        FailureCategory.INFRA,
        FailureCategory.SCHEMA,
        FailureCategory.ALIGNMENT,
        FailureCategory.ASSEMBLY,
        FailureCategory.PERCEPTION,
        FailureCategory.BUDGET,
        -> FailureClass.FATAL
        FailureCategory.CAPABILITY,
        FailureCategory.SLOT,
        FailureCategory.CHECKPOINT,
        FailureCategory.CONSENT,
        -> FailureClass.PERMISSION
        FailureCategory.ENV,
        FailureCategory.IPC,
        FailureCategory.LIFECYCLE,
        -> FailureClass.TRANSIENT
    }

    fun toRecovery(route: RecoveryRoute): RecoveryAction = when (route) {
        RecoveryRoute.REGENERATE_PLAN,
        RecoveryRoute.REGROUND,
        RecoveryRoute.REASSEMBLE,
        RecoveryRoute.INVALIDATE_ASSEMBLY,
        RecoveryRoute.FIX_ARGS_ONCE,
        RecoveryRoute.ACA_CORRECT_OR_TERMINAL,
        RecoveryRoute.BACKTRACK_ANCHOR,
        -> RecoveryAction.RETRY
        RecoveryRoute.RERUN_VALIDATOR -> RecoveryAction.VERIFY
        RecoveryRoute.CLARIFY, RecoveryRoute.AWAIT_USER -> RecoveryAction.ASK_USER
        RecoveryRoute.INCOMPLETE_ENV,
        RecoveryRoute.REJECT_NO_RETRY,
        RecoveryRoute.OUT_OF_SCOPE,
        RecoveryRoute.INCOMPLETE_BUDGET,
        -> RecoveryAction.FAIL
    }

    /** 执行器 final_reason_code → 统一错误（取 A3-2 映射的首个 cause）。 */
    fun toUnified(code: ReasonCode, detail: String? = null): UnifiedError = ErrorTaxonomy.fromExecutorReason(code, detail)

    /** [UnifiedError] → legacy 视图（给只认 FailureClass + RecoveryAction 的旧调用方）。 */
    fun toLegacy(error: UnifiedError): Pair<FailureClass, RecoveryAction> = toFailureClass(error.cause) to toRecovery(error.cause.recovery)
}
