package com.arox.agent.core.engine.orchestrator

import com.arox.agent.core.engine.kernel.ReasonCodeBridge
import com.arox.agent.core.mcode.error.CauseCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 2.2 修订 B2 / §6.2：失败分解唯一输入 = 统一错误表。
 * [RecoveryPlanner.buildUnifiedFailureNote] 从 [ToolFailure] 出发（结构化码 → DCP 码 →
 * 启发式），经 [ReasonCodeBridge] 取 (FailureClass, RecoveryAction)，提示词写明处置路线。
 */
class RecoveryPlannerUnifiedNoteTest {

    private val planner = RecoveryPlanner()
    private val classifier = FailureClassifier()

    private fun failure(message: String) = ToolFailure(toolName = "DeviceOps", callId = "c1", errorMessage = message)

    @Test
    fun `dcp structured codes classify through the unified table and never enter the retry ladder`() {
        for (code in listOf("STALE_CONFIRM_TOKEN", "DENIED_BY_USER", "GUARD_REJECTED", "DCP_DISABLED", "DEVICE_PERMISSION_REQUIRED", "INVALID_PARAMS")) {
            val classified = classifier.classify(failure("""{"ok":false,"error":"$code","hint":"x"}"""))
            assertEquals(
                "$code maps via the DCP vocabulary",
                ReasonCodeBridge.toFailureClass(ReasonCodeBridge.toCause(code)),
                classified,
            )
            assertTrue("$code must never be TRANSIENT (no blind retry)", classified != FailureClass.TRANSIENT)
            assertTrue("$code must never be TIMEOUT (no blind retry)", classified != FailureClass.TIMEOUT)
        }
    }

    @Test
    fun `the unified note names the cause and the recovery route`() {
        val note = planner.buildUnifiedFailureNote("DeviceOps", 3, failure("""{"ok":false,"error":"STALE_CONFIRM_TOKEN","hint":"diff changed"}"""))
        assertTrue(note.contains("'DeviceOps' failed 3 time(s)"))
        assertTrue(note.contains(CauseCode.STALE_CHECKPOINT.name))
        assertTrue(note.contains("PERMISSION"))
        assertTrue("route is spelled out for the model", note.contains("Verify the actual effect") || note.contains("Ask the user") || note.contains("State the blocker"))
        assertTrue("retry is explicitly off the table", note.contains("do NOT repeat"))
    }

    @Test
    fun `legacy structured codes and heuristics feed the same note shape`() {
        val structured = planner.buildUnifiedFailureNote("Read", 2, failure("Error: permission denied: no access"))
        assertTrue(structured.contains(CauseCode.CONSENT_REQUIRED.name))

        val heuristic = planner.buildUnifiedFailureNote("Fetch", 2, failure("connection reset by peer"))
        assertTrue(heuristic.contains(CauseCode.IPC_PARTIAL.name))
        assertTrue(heuristic.contains("TRANSIENT"))
    }

    @Test
    fun `the legacy note keeps its exact shape for existing consumers`() {
        assertEquals(
            "[orchestrator] tool 'X' failed 2 time(s) after retries (classified as TIMEOUT). Consider a different approach or arguments.",
            planner.buildRetryExhaustedNote("X", 2, FailureClass.TIMEOUT),
        )
    }
}
