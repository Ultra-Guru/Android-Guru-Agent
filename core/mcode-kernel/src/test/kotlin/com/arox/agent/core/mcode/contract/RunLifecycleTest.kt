package com.arox.agent.core.mcode.contract

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** RunLifecycle 迁移表（ADR-55）与 append-only RunEventLog（卷02 A2-13）。 */
class RunLifecycleTest {

    private fun event(type: RunEventType, version: Int = 1, seq: Long = 1, runId: String = "run-1") = RunEvent(
        eventId = "rev-$type-$seq", runId = runId, seq = seq, type = type, version = version,
        reasonCode = "TEST", atStep = 3, recordedAt = "2026-12-05T09:12:03Z",
    )

    @Test
    fun `happy path transitions and the suspend resume cycle`() {
        assertTrue(RunLifecycle.canTransition(RunLifecycleState.CREATED, RunLifecycleState.ACTIVE))
        assertEquals(RunLifecycleState.ACTIVE, RunLifecycle.transition(RunLifecycleState.CREATED, RunLifecycleState.ACTIVE))
        assertTrue(RunLifecycle.canTransition(RunLifecycleState.ACTIVE, RunLifecycleState.SUSPENDED))
        assertTrue(RunLifecycle.canTransition(RunLifecycleState.SUSPENDED, RunLifecycleState.ACTIVE))
        assertTrue(RunLifecycle.canTransition(RunLifecycleState.ACTIVE, RunLifecycleState.INTERRUPTED))
        assertTrue(RunLifecycle.canTransition(RunLifecycleState.KILLED, RunLifecycleState.ACTIVE))
        assertTrue(RunLifecycle.canTransition(RunLifecycleState.CREATED, RunLifecycleState.KILLED))
    }

    @Test
    fun `illegal transitions throw and terminal states have no exits`() {
        assertThrows(IllegalRunTransitionException::class.java) { RunLifecycle.transition(RunLifecycleState.ACTIVE, RunLifecycleState.CREATED) }
        assertThrows(IllegalRunTransitionException::class.java) { RunLifecycle.transition(RunLifecycleState.CREATED, RunLifecycleState.COMPLETED) }
        for (terminal in listOf(RunLifecycleState.CANCELLED, RunLifecycleState.COMPLETED, RunLifecycleState.FAILED)) {
            for (target in RunLifecycleState.entries) {
                assertFalse("$terminal -> $target must be closed", RunLifecycle.canTransition(terminal, target))
            }
            assertFalse(terminal.resumable)
        }
        assertTrue(RunLifecycleState.SUSPENDED.resumable)
        assertTrue(RunLifecycleState.INTERRUPTED.resumable)
        assertTrue(RunLifecycleState.KILLED.resumable)
    }

    @Test
    fun `events map onto lifecycle states`() {
        assertEquals(RunLifecycleState.CANCELLED, RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.CANCEL))
        assertNull(RunLifecycle.onEvent(RunLifecycleState.CANCELLED, RunEventType.CANCEL))
        assertEquals(RunLifecycleState.SUSPENDED, RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.PAUSE))
        assertEquals(RunLifecycleState.SUSPENDED, RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.LOCK))
        assertEquals(RunLifecycleState.SUSPENDED, RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.LOW_MEMORY))
        assertEquals(RunLifecycleState.ACTIVE, RunLifecycle.onEvent(RunLifecycleState.SUSPENDED, RunEventType.RESUME))
        assertEquals(RunLifecycleState.ACTIVE, RunLifecycle.onEvent(RunLifecycleState.KILLED, RunEventType.RESUME))
        assertNull(RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.RESUME))
        assertEquals(RunLifecycleState.INTERRUPTED, RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.TAKEOVER))
        assertEquals(RunLifecycleState.KILLED, RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.PROCESS_DEATH))
        assertEquals(RunLifecycleState.SUSPENDED, RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.EDIT_INTENT))
        assertEquals(RunLifecycleState.SUSPENDED, RunLifecycle.onEvent(RunLifecycleState.ACTIVE, RunEventType.INSERT_TASK))
        assertEquals(9, RunEventType.entries.size)
    }

    @Test
    fun `lifecycle maps one to one onto task status names`() {
        assertEquals("PENDING", RunLifecycleState.CREATED.toTaskStatusName())
        assertEquals("RUNNING", RunLifecycleState.ACTIVE.toTaskStatusName())
        assertEquals("PAUSED", RunLifecycleState.SUSPENDED.toTaskStatusName())
        assertEquals("WAITING_USER", RunLifecycleState.INTERRUPTED.toTaskStatusName())
        assertEquals("CANCELLED", RunLifecycleState.CANCELLED.toTaskStatusName())
        assertEquals("COMPLETED", RunLifecycleState.COMPLETED.toTaskStatusName())
        assertEquals("FAILED", RunLifecycleState.FAILED.toTaskStatusName())
        assertEquals("RECOVERING", RunLifecycleState.KILLED.toTaskStatusName())
        assertEquals(8, RunLifecycleState.entries.map { it.toTaskStatusName() }.toSet().size)
    }

    @Test
    fun `run event validates seq version and step`() {
        assertThrows(IllegalArgumentException::class.java) { event(RunEventType.CANCEL, version = 0) }
        assertThrows(IllegalArgumentException::class.java) { event(RunEventType.CANCEL, seq = -1) }
        val e = event(RunEventType.EDIT_INTENT, version = 4, seq = 7)
        assertEquals(4, e.version)
        assertTrue(e.supersedes.isEmpty())
        assertFalse(e.consentImpacting)
        val withPayload = e.copy(payload = buildJsonObject { put("text", "new intent") }, supersedes = listOf("rev-1"))
        assertEquals("new intent", withPayload.payload?.get("text").toString().trim('"'))
    }

    @Test
    fun `event log appends monotonically and resolves the effective event by version then seq`() {
        val log = RunEventLog()
        assertFalse(log.dirty)
        log.append(event(RunEventType.PAUSE, version = 1, seq = log.nextSeq()))
        log.append(event(RunEventType.RESUME, version = 2, seq = log.nextSeq()))
        log.append(event(RunEventType.EDIT_INTENT, version = 2, seq = log.nextSeq()))
        assertTrue(log.dirty)
        assertEquals(listOf(1L, 2L, 3L), log.snapshot().map { it.seq })
        assertEquals(RunEventType.EDIT_INTENT, log.effective()?.type)
        log.markFlushed()
        assertFalse(log.dirty)
        assertThrows(IllegalArgumentException::class.java) { log.append(event(RunEventType.CANCEL).copy(runId = " ")) }
    }

    @Test
    fun `ring buffer evicts the oldest in memory only and counts evictions`() {
        val log = RunEventLog(ringBytesLimit = 300L)
        for (i in 1..20) {
            log.append(event(RunEventType.LOW_MEMORY, seq = i.toLong(), version = i, runId = "run-" + "x".repeat(40)))
        }
        assertEquals(20L, log.evictedCount + log.snapshot().size)
        assertTrue("ring must stay within budget or hold at least one event", log.estimatedRingBytes() <= 300 || log.snapshot().size == 1)
        assertTrue(log.evictedCount > 0)
        assertEquals(RunEventType.LOW_MEMORY, log.effective()?.type)
        assertNotNull(log.snapshot().last().recordedAt)
    }

    @Test
    fun `resume bundle enforces 0 or 1 reflection flag and checkpoint monotonicity`() {
        assertThrows(IllegalArgumentException::class.java) {
            ResumeBundle("rb", "run", -1, AuthoritativeSources("j", "t", "sha256:x"), "asm", 1, reflectionUsed = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResumeBundle("rb", "run", 1, AuthoritativeSources("j", "t", "sha256:x"), "asm", 1, reflectionUsed = 2)
        }
        val bundle = ResumeBundle("rb", "run", 1, AuthoritativeSources("j", "t", "sha256:x"), "asm", 1, reflectionUsed = 1)
        assertEquals("j", bundle.authoritativeSources.journalRef)
    }

    @Test
    fun `consent entry idempotency key is exactly four elements`() {
        assertThrows(IllegalArgumentException::class.java) {
            ConsentEntry("cr", listOf("a", "b", "c"), ConsentScope.one_shot, ConsentRisk.read, 0, ConsentIssuer.MCP_per_call, ConsentState.granted, false, "cs")
        }
        val key = ConsentEntry.idempotencyKey("run-1", "node-1", "tool", "{\"a\":1}")
        assertEquals(listOf("run-1", "node-1", "tool"), key.take(3))
        assertTrue(key[3].startsWith("sha256:"))
        assertEquals(ConsentEntry.idempotencyKey("run-1", "node-1", "tool", "{\"a\":1}"), key)
    }
}
