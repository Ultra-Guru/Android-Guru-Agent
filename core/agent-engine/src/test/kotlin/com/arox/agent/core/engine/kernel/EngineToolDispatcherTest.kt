package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.kernel.KernelHostFixtures.assembly
import com.arox.agent.core.engine.orchestrator.FakeToolExecutor
import com.arox.agent.core.mcode.assembly.CapabilitySnapshot
import com.arox.agent.core.mcode.contract.Action
import com.arox.agent.core.mcode.contract.ActionBatch
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.tools.ToolErrorCode
import com.arox.agent.core.tools.ToolStreamEvent
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineToolDispatcherTest {

    private var now = 1_000L
    private val clock = { now.also { now += 7 } }
    private val snapshot = CapabilitySnapshot(snapshotVersion = 1, capturedAt = 0L)

    private fun action(tool: String = "read_file", receipt: String = "rc-1", snapshotVersion: Int = 1) = Action(
        tool = tool,
        args = buildJsonObject { put("path", "a.txt") },
        namespace = tool,
        receiptId = receipt,
        assemblyId = "asm-t",
        stateBeliefId = "belief-1",
        alignmentCheckId = "align-1",
        capabilitySnapshotVersion = snapshotVersion,
        step = 1,
    )

    private fun batch(tool: String = "read_file", snapshotVersion: Int = 1) = ActionBatch("bt-1", "asm-t", listOf(action(tool, snapshotVersion = snapshotVersion)))

    @Test
    fun `a streamed tool becomes an ok receipt whose full output lives in the blob`() = runTest {
        val executor = FakeToolExecutor()
        executor.registerStreaming("read_file", listOf("hello ", "world"))
        val scope = KernelRunScope().also { it.registerAssembly(assembly("read_file"), emptyMap()) }
        scope.recordAssistantCall("mc-1", "", listOf(com.arox.agent.core.mcode.contract.ToolCall(0, "call_1", "plan_delta", true, buildJsonObject {})))
        val dispatcher = EngineToolDispatcher(executor, scope, clock)

        val receipts = dispatcher.dispatch(batch(), snapshot).single()

        assertTrue(receipts.ok)
        assertEquals(ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED, receipts.finalReasonCode)
        assertEquals(0, receipts.exitCode)
        assertEquals(7L, receipts.durationMs)
        assertEquals("blob://obs-rc-1", receipts.outputRef)
        assertEquals("hello world", scope.blob.get("blob://obs-rc-1")!!.decodeToString())
        assertEquals(listOf("read_file" to "{\"path\":\"a.txt\"}"), executor.callLog)
        val recorded = scope.transcript().single().observations.single()
        assertTrue(recorded.ok)
        assertEquals("hello world", recorded.excerpt)
    }

    @Test
    fun `structured error codes map onto the executor atomic reason codes`() = runTest {
        val executor = FakeToolExecutor()
        executor.registerError("read_file", "Error: permission denied: sandbox blocks /data")
        executor.registerError("write_file", "Error: timeout: took too long")
        executor.registerError("append_file", "Error: invalid argument: path must be absolute")
        val scope = KernelRunScope().also { it.registerAssembly(assembly("read_file", "write_file", "append_file"), emptyMap()) }
        val dispatcher = EngineToolDispatcher(executor, scope, clock)

        val denied = dispatcher.dispatch(batch("read_file"), snapshot).single()
        assertFalse(denied.ok)
        assertEquals(ReasonCode.CONSENT_REQUIRED, denied.finalReasonCode)
        assertEquals("PERMISSION_DENIED", denied.errorKind)
        assertEquals("Error: permission denied: sandbox blocks /data", denied.stderrExcerpt)
        assertTrue(denied.errorSignature != null)

        assertEquals(ReasonCode.TIMEOUT, dispatcher.dispatch(batch("write_file"), snapshot).single().finalReasonCode)
        val invalid = dispatcher.dispatch(batch("append_file"), snapshot).single()
        assertEquals(ReasonCode.SCHEMA_INVALID, invalid.finalReasonCode)
        assertEquals("INVALID_ARGUMENT", invalid.errorKind)
        assertFalse(scope.transcript().flatMap { it.observations }.any { it.ok })
    }

    @Test
    fun `a non-zero exit code is a precondition failure that keeps the exit code`() = runTest {
        val executor = FakeToolExecutor()
        executor.register("read_file", FakeToolExecutor.ScriptedTool.Events(listOf(ToolStreamEvent.Output("partial"), KernelHostFixtures.complete("partial", exitCode = 2, errorKind = "shell"))))
        val scope = KernelRunScope().also { it.registerAssembly(assembly("read_file"), emptyMap()) }

        val receipt = EngineToolDispatcher(executor, scope, clock).dispatch(batch(), snapshot).single()

        assertFalse(receipt.ok)
        assertEquals(ReasonCode.PRECONDITION_FAILED, receipt.finalReasonCode)
        assertEquals(2, receipt.exitCode)
        assertEquals("shell", receipt.errorKind)
        assertEquals("partial", receipt.stderrExcerpt)
    }

    @Test
    fun `free text errors fall back to the legacy classifier and exceptions keep their class as error kind`() = runTest {
        val executor = FakeToolExecutor()
        executor.registerError("read_file", "Error: network unreachable after 3 retries")
        executor.registerThrow("write_file", IllegalStateException("boom"))
        val scope = KernelRunScope().also { it.registerAssembly(assembly("read_file", "write_file"), emptyMap()) }
        val dispatcher = EngineToolDispatcher(executor, scope, clock)

        val transient = dispatcher.dispatch(batch("read_file"), snapshot).single()
        assertEquals(ReasonCode.PRECONDITION_FAILED, transient.finalReasonCode)
        assertEquals("EXECUTION_FAILED", transient.errorKind)

        val thrown = dispatcher.dispatch(batch("write_file"), snapshot).single()
        assertEquals(ReasonCode.PRECONDITION_FAILED, thrown.finalReasonCode)
        assertEquals("IllegalStateException", thrown.errorKind)
        assertEquals("boom", thrown.stderrExcerpt)
    }

    @Test
    fun `cancellation propagates instead of becoming a receipt`() = runTest {
        val executor = FakeToolExecutor()
        executor.registerThrow("read_file", CancellationException("user cancelled"))
        val scope = KernelRunScope().also { it.registerAssembly(assembly("read_file"), emptyMap()) }
        val outcome = runCatching { EngineToolDispatcher(executor, scope, clock).dispatch(batch(), snapshot) }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertNull(scope.blob.get("blob://obs-rc-1"))
    }

    @Test
    fun `actions outside the assembly or carrying a stale snapshot version are refused before execution`() = runTest {
        val executor = FakeToolExecutor()
        executor.registerSuccess("write_file", "x")
        val scope = KernelRunScope().also { it.registerAssembly(assembly("read_file"), emptyMap()) }
        val dispatcher = EngineToolDispatcher(executor, scope, clock)

        val outside = dispatcher.dispatch(batch("write_file"), snapshot).single()
        assertFalse(outside.ok)
        assertEquals(ReasonCode.CAPABILITY_UNAVAILABLE, outside.finalReasonCode)
        assertEquals("NOT_ASSEMBLED", outside.errorKind)

        val stale = dispatcher.dispatch(batch("read_file", snapshotVersion = 9), snapshot).single()
        assertEquals(ReasonCode.SLOT_STALE, stale.finalReasonCode)
        assertEquals("CAPABILITY_SNAPSHOT_MISMATCH", stale.errorKind)
        assertTrue("nothing reached the executor", executor.callLog.isEmpty())
    }

    @Test
    fun `the reason table only ever yields executor-authored codes`() {
        for (code in ToolErrorCode.entries) {
            val reason = ReasonCodeBridge.toReasonCode(code)
            assertTrue("$code -> $reason", reason.authoredBy(com.arox.agent.core.mcode.verdict.ReasonAuthor.EXECUTOR))
        }
        assertEquals(ReasonCode.TIMEOUT, ReasonCodeBridge.toReasonCode(ToolErrorCode.TIMEOUT))
        assertEquals(ReasonCode.CONSENT_REQUIRED, ReasonCodeBridge.toReasonCode(ToolErrorCode.SANDBOX_VIOLATION))
        assertEquals(ReasonCode.SCHEMA_INVALID, ReasonCodeBridge.toReasonCode(ToolErrorCode.MISSING_ARGUMENT))
        assertEquals(ReasonCode.PRECONDITION_FAILED, EngineToolDispatcher.reasonForLegacyClass(com.arox.agent.core.engine.orchestrator.FailureClass.TRANSIENT))
    }
}
