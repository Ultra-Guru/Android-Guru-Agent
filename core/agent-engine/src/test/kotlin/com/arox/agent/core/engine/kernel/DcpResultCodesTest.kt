package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.kernel.KernelHostFixtures.assembly
import com.arox.agent.core.engine.orchestrator.FakeToolExecutor
import com.arox.agent.core.mcode.assembly.CapabilitySnapshot
import com.arox.agent.core.mcode.contract.Action
import com.arox.agent.core.mcode.contract.ActionBatch
import com.arox.agent.core.mcode.error.CauseCode
import com.arox.agent.core.mcode.verdict.ReasonAuthor
import com.arox.agent.core.mcode.verdict.ReasonCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DCP 结果码 → 统一错误表（Spec 2.2 修订 §4.4 落地映射 + B2）：
 * 提取器只认统一表内的码；全表巡检 reason code 恒为执行器原子码；派发端口把
 * JSON 形态的 DCP 失败如实落败（不再被 Error 前缀 / exitCode 判定误判为成功）。
 */
class DcpResultCodesTest {

    @Test
    fun `extractor only accepts codes registered in the unified table`() {
        assertEquals("STALE_CONFIRM_TOKEN", DcpResultCodes.errorOf("""{"ok":false,"error":"STALE_CONFIRM_TOKEN","hint":"diff changed"}"""))
        assertEquals("DENIED_BY_USER", DcpResultCodes.errorOf("""{"ok":false,"error_code":"DENIED_BY_USER"}"""))
        assertNull("unknown uppercase codes are not DCP semantics", DcpResultCodes.errorOf("""{"ok":false,"error":"SOME_RANDOM_CODE"}"""))
        assertNull("free text is not a DCP result", DcpResultCodes.errorOf("Error: something failed"))
        assertNull(DcpResultCodes.errorOf(""))
        assertEquals("code beyond position 2048 is still found when window covers it", "DCP_DISABLED", DcpResultCodes.errorOf("{\"ok\":false,\"error\":\"DCP_DISABLED\"}"))
    }

    @Test
    fun `every DCP code maps onto a cause and an executor-authored reason code`() {
        for (code in DcpResultCodes.knownCodes) {
            val reason = ReasonCodeBridge.toReasonCode(code)
            assertTrue("$code -> $reason", reason.authoredBy(ReasonAuthor.EXECUTOR))
        }
        assertEquals(CauseCode.STALE_CHECKPOINT, ReasonCodeBridge.toCause("STALE_CONFIRM_TOKEN"))
        assertEquals(CauseCode.CONSENT_DENIED, ReasonCodeBridge.toCause("DENIED_BY_USER"))
        assertEquals(CauseCode.CAPABILITY_LOST, ReasonCodeBridge.toCause("DEVICE_PERMISSION_REQUIRED"))
        assertEquals(ReasonCode.SLOT_STALE, ReasonCodeBridge.toReasonCode("STALE_CONFIRM_TOKEN"))
        assertEquals(ReasonCode.CONSENT_REQUIRED, ReasonCodeBridge.toReasonCode("DENIED_BY_USER"))
        assertEquals(ReasonCode.CAPABILITY_UNAVAILABLE, ReasonCodeBridge.toReasonCode("UNKNOWN_INTENT"))
        assertEquals(ReasonCode.SCHEMA_INVALID, ReasonCodeBridge.toReasonCode("INVALID_PARAMS"))
        assertEquals(ReasonCode.PRECONDITION_FAILED, ReasonCodeBridge.toReasonCode("GUARD_REJECTED"))
    }

    @Test
    fun `a DCP json failure is a failed receipt with the dcp code as error kind`() = runTest {
        val executor = FakeToolExecutor()
        executor.registerSuccess("read_file", """{"ok":false,"intent":"package.uninstall_for_user","error":"DENIED_BY_USER","hint":"user said no"}""")
        val scope = KernelRunScope().also { it.registerAssembly(assembly("read_file"), emptyMap()) }
        scope.recordAssistantCall("mc-1", "", listOf(com.arox.agent.core.mcode.contract.ToolCall(0, "call_1", "plan_delta", true, buildJsonObject {})))

        val receipt = EngineToolDispatcher(executor, scope, clock = { 100L }).dispatch(
            ActionBatch("bt-1", "asm-t", listOf(action())), CapabilitySnapshot(snapshotVersion = 1, capturedAt = 0L),
        ).single()

        assertFalse(receipt.ok)
        assertEquals(ReasonCode.CONSENT_REQUIRED, receipt.finalReasonCode)
        assertEquals("DENIED_BY_USER", receipt.errorKind)
        assertTrue(receipt.stderrExcerpt!!.contains("DENIED_BY_USER"))
        val recorded = scope.transcript().single().observations.single()
        assertFalse(recorded.ok)
        assertEquals("DENIED_BY_USER", recorded.errorKind)
    }

    @Test
    fun `a successful dcp result stays successful and unknown json errors stay on the legacy path`() = runTest {
        val executor = FakeToolExecutor()
        executor.registerSuccess("read_file", """{"ok":true,"intent":"package.list","rawOutput":"pkg_a"}""")
        executor.registerSuccess("write_file", """{"ok":false,"error":"SOME_RANDOM_CODE"}""")
        val scope = KernelRunScope().also { it.registerAssembly(assembly("read_file", "write_file"), emptyMap()) }
        val dispatcher = EngineToolDispatcher(executor, scope, clock = { 100L })

        val ok = dispatcher.dispatch(ActionBatch("bt-1", "asm-t", listOf(action())), CapabilitySnapshot(snapshotVersion = 1, capturedAt = 0L)).single()
        assertTrue(ok.ok)

        // 未知码不误判：既不是 DCP 失败也不是 Error 前缀 → 按旧规则成功（诚实边界：不发明分类）
        val unknown = dispatcher.dispatch(
            ActionBatch("bt-2", "asm-t", listOf(action(tool = "write_file", receipt = "rc-2"))),
            CapabilitySnapshot(snapshotVersion = 1, capturedAt = 0L),
        ).single()
        assertTrue(unknown.ok)
    }

    private fun action(tool: String = "read_file", receipt: String = "rc-1") = Action(
        tool = tool,
        args = buildJsonObject { put("path", "a.txt") },
        namespace = tool,
        receiptId = receipt,
        assemblyId = "asm-t",
        stateBeliefId = "belief-1",
        alignmentCheckId = "align-1",
        capabilitySnapshotVersion = 1,
        step = 1,
    )
}
