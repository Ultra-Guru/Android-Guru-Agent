package com.apex.agent.core.engine.kernel

import com.apex.agent.core.engine.orchestrator.FailureClass
import com.apex.agent.core.engine.task.RecoveryAction
import com.apex.agent.core.mcode.error.CauseCode
import com.apex.agent.core.mcode.error.ErrorTaxonomy
import com.apex.agent.core.mcode.error.ErrorVocabulary
import com.apex.agent.core.mcode.error.FailureCategory
import com.apex.agent.core.mcode.error.RecoveryRoute
import com.apex.agent.core.mcode.error.UnifiedError
import com.apex.agent.core.mcode.verdict.ReasonCode
import com.apex.agent.core.tools.ToolErrorCode

/**
 * 既有引擎词汇 ↔ 内核统一错误分类（Spec 2.2 修订 B2：五套词汇一张表，方向 engine → kernel）。
 *
 * - [ToolErrorCode]（tool-registry）→ [CauseCode]：按 slug 查 [ErrorTaxonomy.TOOL_ERROR_CODE]；
 * - [FailureClass]（legacy FailureClassifier）→ [CauseCode]：TRANSIENT / TIMEOUT / PERMISSION / FATAL 四类；
 * - [CauseCode] → [FailureClass]：给仍在消费 legacy 分类器的调用方一个反向视图；
 * - [RecoveryRoute] → [RecoveryAction]：内核处置路线 → 既有任务状态机的恢复动作；
 * - [ReasonCode]（执行器 final_reason_code）→ [CauseCode]：A3-2 映射（不削表）。
 * 本桥只做查表，不发明新分类；查不到一律 CODE_ERROR 并保留原码。
 */
object ReasonCodeBridge {

    fun toCause(code: ToolErrorCode): CauseCode =
        ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, code.slug).cause

    fun toCause(failure: FailureClass): CauseCode =
        ErrorTaxonomy.map(ErrorVocabulary.FAILURE_CLASS, failure.name).cause

    fun toFailureClass(cause: CauseCode): FailureClass = when (cause.category) {
        FailureCategory.CODE,
        FailureCategory.INFRA,
        FailureCategory.SCHEMA,
        FailureCategory.ALIGNMENT,
        FailureCategory.ASSEMBLY,
        -> FailureClass.FATAL
        FailureCategory.CAPABILITY,
        FailureCategory.SLOT,
        FailureCategory.CHECKPOINT,
        FailureCategory.CONSENT,
        -> FailureClass.PERMISSION
        FailureCategory.ENV,
        FailureCategory.PERCEPTION,
        FailureCategory.BUDGET,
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
