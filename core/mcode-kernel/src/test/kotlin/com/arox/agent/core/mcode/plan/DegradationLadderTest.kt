package com.arox.agent.core.mcode.plan

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.contract.PlanDelta
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DegradationLadder] —— A2-10 四级降级阶梯的状态机测试：
 * N-02 有界重采样（≤ 1 / 调用）、成功即复位、失败只升一级、最小 PlanDelta、L3 终止、连续两次降级 → INCOMPLETE。
 */
class DegradationLadderTest {

    private val args: JsonObject = buildJsonObject {
        put("value", false)
        put("note", "keep")
    }

    private val delta: PlanDelta = PlanDelta(
        planDeltaId = "pd-1",
        runId = "run-1",
        step = 3,
        planEpoch = 17,
        assemblyId = "asm-9",
        groundSnapshotRef = "gs-1",
        intent = "关闭通知开关",
        target = "Settings/Notification",
        candidateActions = listOf(
            com.arox.agent.core.mcode.contract.CandidateAction("mcode.local.device.toggle", args, consentRequired = true),
        ),
        consentRequired = true,
    )

    @Test
    fun `initial state is L0 with one resample available`() {
        val ladder = DegradationLadder()
        assertEquals(DegradeLevel.L0_NORMAL, ladder.level)
        assertEquals(0, ladder.consecutiveDegradations)
        assertEquals(0, ladder.resamplesUsedThisCall)
        assertTrue(ladder.canResample())
        assertFalse(ladder.shouldTerminate())
        assertFalse(ladder.incompleteVerdictDue())
        assertEquals(1, RkConstants.DEFAULT.resampleMaxPerCall)   // N-02
    }

    @Test
    fun `resample is bounded to one per call`() {
        val ladder = DegradationLadder()
        assertTrue(ladder.consumeResample())
        assertEquals(1, ladder.resamplesUsedThisCall)
        assertFalse(ladder.canResample())
        assertFalse(ladder.consumeResample())                      // 无额度：调用方必须走降级而不是再问模型
        assertEquals(1, ladder.resamplesUsedThisCall)
        assertEquals(DegradeLevel.L0_NORMAL, ladder.level)         // 重采样本身不降级
    }

    @Test
    fun `resamplesUsedThisCall can be reset by the loop for the next call`() {
        val ladder = DegradationLadder()
        ladder.consumeResample()
        assertFalse(ladder.canResample())
        ladder.resamplesUsedThisCall = 0
        assertTrue(ladder.canResample())
    }

    @Test
    fun `onInvalid advances exactly one level and saturates at L3`() {
        val ladder = DegradationLadder()
        assertEquals(DegradeLevel.L1_CORE_ONLY, ladder.onInvalid())
        assertEquals(1, ladder.consecutiveDegradations)
        assertEquals(DegradeLevel.L2_MINIMAL_DELTA, ladder.onInvalid())
        assertEquals(2, ladder.consecutiveDegradations)
        assertTrue(ladder.incompleteVerdictDue())
        assertFalse(ladder.shouldTerminate())
        assertEquals(DegradeLevel.L3_TERMINATE, ladder.onInvalid())
        assertEquals(3, ladder.consecutiveDegradations)
        assertTrue(ladder.shouldTerminate())
        assertEquals(DegradeLevel.L3_TERMINATE, ladder.onInvalid())   // 饱和
        assertEquals(4, ladder.consecutiveDegradations)
    }

    @Test
    fun `onValid resets level counters and resample budget`() {
        val ladder = DegradationLadder()
        ladder.consumeResample()
        ladder.onInvalid()
        ladder.onInvalid()
        assertEquals(DegradeLevel.L2_MINIMAL_DELTA, ladder.level)

        assertEquals(DegradeLevel.L0_NORMAL, ladder.onValid())
        assertEquals(DegradeLevel.L0_NORMAL, ladder.level)
        assertEquals(0, ladder.consecutiveDegradations)
        assertEquals(0, ladder.resamplesUsedThisCall)
        assertTrue(ladder.canResample())
        assertFalse(ladder.shouldTerminate())
        assertFalse(ladder.incompleteVerdictDue())
    }

    @Test
    fun `two consecutive degradations mean INCOMPLETE but only L3 means terminate`() {
        val ladder = DegradationLadder()
        ladder.onInvalid()
        ladder.onValid()                 // 成功即复位：连续计数归零
        ladder.onInvalid()
        assertFalse(ladder.incompleteVerdictDue())
        ladder.onInvalid()
        assertTrue(ladder.incompleteVerdictDue())
        assertFalse(ladder.shouldTerminate())
    }

    @Test
    fun `minimalPlanDelta strips candidate actions and consent but keeps identity fields`() {
        val minimal = DegradationLadder().minimalPlanDelta(delta)
        assertTrue(minimal.candidateActions.isEmpty())
        assertFalse(minimal.consentRequired)
        assertEquals(delta.planDeltaId, minimal.planDeltaId)
        assertEquals(delta.runId, minimal.runId)
        assertEquals(delta.step, minimal.step)
        assertEquals(delta.planEpoch, minimal.planEpoch)
        assertEquals(delta.assemblyId, minimal.assemblyId)
        assertEquals(delta.groundSnapshotRef, minimal.groundSnapshotRef)
        assertEquals(delta.intent, minimal.intent)
        assertEquals(delta.target, minimal.target)
        assertNotEquals(delta, minimal)
    }

    @Test
    fun `ladder is driven by kernel state only and uses provided constants`() {
        val ladder = DegradationLadder(RkConstants.DEFAULT)
        // 级数来自常量表 N-03，而不是模型自选
        assertEquals(RkConstants.DEFAULT.degradeLevels, DegradeLevel.values().size)
        ladder.onInvalid()
        assertEquals(DegradeLevel.L1_CORE_ONLY, ladder.level)
    }
}
