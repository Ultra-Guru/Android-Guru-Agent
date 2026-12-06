package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.orchestrator.FailureClass
import com.arox.agent.core.engine.task.RecoveryAction
import com.arox.agent.core.mcode.error.CauseCode
import com.arox.agent.core.mcode.error.ErrorTaxonomy
import com.arox.agent.core.mcode.error.ErrorVocabulary
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.tools.ToolErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 既有引擎词汇 ↔ 内核统一错误分类（Spec 2.2 修订 B2）。 */
class ReasonCodeBridgeTest {

    @Test
    fun `tool error codes map through the single taxonomy table`() {
        assertEquals(CauseCode.SCHEMA_REJECTED, ReasonCodeBridge.toCause(ToolErrorCode.INVALID_JSON))
        assertEquals(CauseCode.SCHEMA_REJECTED, ReasonCodeBridge.toCause(ToolErrorCode.MISSING_ARGUMENT))
        assertEquals(CauseCode.SELECTOR_STALE, ReasonCodeBridge.toCause(ToolErrorCode.NOT_FOUND))
        assertEquals(CauseCode.CONSENT_REQUIRED, ReasonCodeBridge.toCause(ToolErrorCode.PERMISSION_DENIED))
        assertEquals(CauseCode.CHANNEL_REJECTED, ReasonCodeBridge.toCause(ToolErrorCode.SANDBOX_VIOLATION))
        assertEquals(CauseCode.IPC_PARTIAL, ReasonCodeBridge.toCause(ToolErrorCode.TIMEOUT))
        assertEquals(CauseCode.CODE_ERROR, ReasonCodeBridge.toCause(ToolErrorCode.EXECUTION_FAILED))
        for (code in ToolErrorCode.entries) {
            assertEquals(code.slug, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, code.slug).cause, ReasonCodeBridge.toCause(code))
        }
    }

    @Test
    fun `legacy failure classes map and the reverse view is conservative`() {
        assertEquals(CauseCode.IPC_PARTIAL, ReasonCodeBridge.toCause(FailureClass.TRANSIENT))
        assertEquals(CauseCode.IPC_PARTIAL, ReasonCodeBridge.toCause(FailureClass.TIMEOUT))
        assertEquals(CauseCode.CONSENT_REQUIRED, ReasonCodeBridge.toCause(FailureClass.PERMISSION))
        assertEquals(CauseCode.CODE_ERROR, ReasonCodeBridge.toCause(FailureClass.FATAL))
        assertEquals(FailureClass.PERMISSION, ReasonCodeBridge.toFailureClass(CauseCode.CONSENT_REQUIRED))
        assertEquals(FailureClass.PERMISSION, ReasonCodeBridge.toFailureClass(CauseCode.CAPABILITY_LOST))
        assertEquals(FailureClass.FATAL, ReasonCodeBridge.toFailureClass(CauseCode.CODE_ERROR))
        assertEquals(FailureClass.FATAL, ReasonCodeBridge.toFailureClass(CauseCode.NOT_ASSEMBLED))
        assertEquals(FailureClass.TRANSIENT, ReasonCodeBridge.toFailureClass(CauseCode.ENV_ANOMALY))
        assertEquals(FailureClass.TRANSIENT, ReasonCodeBridge.toFailureClass(CauseCode.EXECUTOR_DEAD))
        // 重试语义视图（Spec 2.2 B2）：重新接地 / 预算耗尽都不是重放能解决的 → FATAL
        assertEquals(FailureClass.FATAL, ReasonCodeBridge.toFailureClass(CauseCode.SELECTOR_STALE))
        assertEquals(FailureClass.FATAL, ReasonCodeBridge.toFailureClass(CauseCode.GROUND_STALE))
        assertEquals(FailureClass.FATAL, ReasonCodeBridge.toFailureClass(CauseCode.BUDGET_EXHAUSTED))
        assertEquals(FailureClass.FATAL, ReasonCodeBridge.toFailureClass(CauseCode.BELIEF_INCONSISTENT))
    }

    @Test
    fun `recovery routes map onto the legacy task recovery actions`() {
        assertEquals(RecoveryAction.ASK_USER, ReasonCodeBridge.toRecovery(CauseCode.CONSENT_REQUIRED.recovery))
        assertEquals(RecoveryAction.ASK_USER, ReasonCodeBridge.toRecovery(CauseCode.STALE_CHECKPOINT.recovery))
        assertEquals(RecoveryAction.VERIFY, ReasonCodeBridge.toRecovery(CauseCode.TEST_INFRA_ERROR.recovery))
        assertEquals(RecoveryAction.RETRY, ReasonCodeBridge.toRecovery(CauseCode.SCHEMA_REJECTED.recovery))
        assertEquals(RecoveryAction.RETRY, ReasonCodeBridge.toRecovery(CauseCode.GOAL_DRIFT.recovery))
        assertEquals(RecoveryAction.FAIL, ReasonCodeBridge.toRecovery(CauseCode.BUDGET_EXHAUSTED.recovery))
        assertEquals(RecoveryAction.FAIL, ReasonCodeBridge.toRecovery(CauseCode.NOT_ASSEMBLED.recovery))
        assertEquals(RecoveryAction.FAIL, ReasonCodeBridge.toRecovery(CauseCode.CONSENT_DENIED.recovery))
    }

    @Test
    fun `executor reason codes map without shrinking the table and never carry a fallback unless eligible`() {
        assertEquals(CauseCode.SCHEMA_REJECTED, ReasonCodeBridge.toUnified(ReasonCode.SCHEMA_INVALID).cause)
        assertEquals(CauseCode.CAPABILITY_LOST, ReasonCodeBridge.toUnified(ReasonCode.CAPABILITY_UNAVAILABLE).cause)
        assertEquals(CauseCode.CONSENT_REQUIRED, ReasonCodeBridge.toUnified(ReasonCode.CONSENT_REQUIRED).cause)
        assertEquals(CauseCode.SLOT_STALE, ReasonCodeBridge.toUnified(ReasonCode.SLOT_STALE).cause)
        assertEquals(CauseCode.BUDGET_EXHAUSTED, ReasonCodeBridge.toUnified(ReasonCode.TIMEOUT).cause)
        val lost = ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "CAPABILITY_LOST", fallbackToolId = "mcode.local.device.install_via_intent")
        assertEquals("mcode.local.device.install_via_intent", lost.fallbackToolId)
        val schema = ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "invalid_json", fallbackToolId = "x")
        assertNull("非 fallbackEligible 的原因不得携带降级工具", schema.fallbackToolId)
        val (legacyClass, legacyAction) = ReasonCodeBridge.toLegacy(lost)
        assertEquals(FailureClass.PERMISSION, legacyClass)
        assertEquals(RecoveryAction.RETRY, legacyAction)
        assertTrue(ReasonCode.SLOT_STALE.authoredBy(com.arox.agent.core.mcode.verdict.ReasonAuthor.EXECUTOR))
        assertFalse(ReasonCode.TIMEOUT.authoredBy(com.arox.agent.core.mcode.verdict.ReasonAuthor.KERNEL))
    }
}
