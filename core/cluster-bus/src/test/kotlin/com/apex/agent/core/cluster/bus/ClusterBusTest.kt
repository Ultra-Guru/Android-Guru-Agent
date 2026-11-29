package com.apex.agent.core.cluster.bus

import com.apex.agent.core.cluster.model.AgentSlotId
import com.apex.agent.core.cluster.model.Artifact
import com.apex.agent.core.cluster.model.ArtifactId
import com.apex.agent.core.cluster.model.AuditEvent
import com.apex.agent.core.cluster.model.ClusterTaskId
import com.apex.agent.core.cluster.model.CorrelationId
import com.apex.agent.core.cluster.model.EventKind
import com.apex.agent.core.cluster.model.PolicyVersion
import com.apex.agent.core.cluster.model.StreamVisibility
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BlackboardCasTest {

    @Test
    fun `publish with matching version succeeds and bumps version`() = runTest {
        val bb = InMemoryBlackboard()
        val r = bb.publish("decision", "use-coil", 0, AgentSlotId("lead"), "task-shared")
        assertTrue(r is CasResult.Published)
        assertEquals(1, (r as CasResult.Published).entry.version)
    }

    @Test
    fun `publish with stale version returns conflict with current value`() = runTest {
        val bb = InMemoryBlackboard()
        bb.publish("k", "v1", 0, AgentSlotId("a"), "s")
        val r = bb.publish("k", "v2", 0, AgentSlotId("b"), "s")
        assertTrue(r is CasResult.Conflict)
        assertEquals("v1", (r as CasResult.Conflict).current.value)
    }

    @Test
    fun `oversized value is rejected`() = runTest {
        val bb = InMemoryBlackboard()
        val big = "x".repeat(3000)
        val r = bb.publish("k", big, 0, AgentSlotId("a"), "s")
        assertTrue(r is CasResult.Rejected)
    }

    @Test
    fun `taint marks only target writer entries in scope`() = runTest {
        val bb = InMemoryBlackboard()
        bb.publish("a", "1", 0, AgentSlotId("x"), "s")
        bb.publish("b", "2", 0, AgentSlotId("y"), "s")
        val n = bb.taintByWriter(AgentSlotId("x"), "s")
        assertEquals(1, n)
        assertTrue(bb.read("a", "s")!!.tainted)
        assertFalse(bb.read("b", "s")!!.tainted)
    }
}

class ArtifactStoreTest {

    private fun artifact(id: String, version: Int, content: ByteArray) = Artifact(
        id = ArtifactId(id), taskId = ClusterTaskId("t"), producer = AgentSlotId("p"),
        version = version, uri = "mem://$id", sha256 = sha256Hex(content),
        mime = "text/plain", createdAt = 1,
    )

    @Test
    fun `version must strictly increase`() = runTest {
        val store = InMemoryArtifactStore()
        assertTrue(store.submit(artifact("a", 1, "v1".toByteArray()), "v1".toByteArray()) is SubmitResult.Accepted)
        assertTrue(store.submit(artifact("a", 3, "v3".toByteArray()), "v3".toByteArray()) is SubmitResult.Rejected)
        assertTrue(store.submit(artifact("a", 2, "v2".toByteArray()), "v2".toByteArray()) is SubmitResult.Accepted)
    }

    @Test
    fun `hash mismatch is rejected`() = runTest {
        val store = InMemoryArtifactStore()
        val a = artifact("a", 1, "v1".toByteArray()).copy(sha256 = "deadbeef")
        assertTrue(store.submit(a, "v1".toByteArray()) is SubmitResult.HashMismatch)
    }

    @Test
    fun `old versions remain accessible`() = runTest {
        val store = InMemoryArtifactStore()
        store.submit(artifact("a", 1, "v1".toByteArray()), "v1".toByteArray())
        store.submit(artifact("a", 2, "v2".toByteArray()), "v2".toByteArray())
        assertEquals("v1", String(store.get(ArtifactId("a"), 1)!!.content))
        assertEquals("v2", String(store.get(ArtifactId("a"))!!.content))
    }
}

class AuditTrailTest {

    private fun event(task: String = "t") = AuditEvent(
        seq = 0, correlationId = CorrelationId("c"), taskId = ClusterTaskId(task),
        slotId = null, action = "test", argsDigest = "d", decision = "ok",
        policyVersion = PolicyVersion("v1"), at = 0,
    )

    @Test
    fun `sink failure blocks instead of silent success`() = runTest {
        val trail = AppendOnlyAuditTrail(sink = object : AuditSink {
            override suspend fun append(event: AuditEvent): Boolean = false
        })
        val r = trail.record(event())
        assertTrue(r is AuditRecordResult.Blocked)
    }

    @Test
    fun `injected write failure also blocks`() = runTest {
        val trail = AppendOnlyAuditTrail(
            sink = object : AuditSink {
                override suspend fun append(event: AuditEvent): Boolean = true
            },
            writeFailure = { true },
        )
        assertTrue(trail.record(event()) is AuditRecordResult.Blocked)
    }

    @Test
    fun `nonce is single use and expiry checked`() = runTest {
        val trail = AppendOnlyAuditTrail(sink = object : AuditSink {
            override suspend fun append(event: AuditEvent): Boolean = true
        })
        assertEquals(NonceVerdict.Accepted, trail.consumeNonce("n1", expiresAt = 100, now = 50))
        assertEquals(NonceVerdict.Reused, trail.consumeNonce("n1", expiresAt = 100, now = 50))
        assertEquals(NonceVerdict.Expired, trail.consumeNonce("n2", expiresAt = 100, now = 150))
    }
}

class EventLogTest {

    private fun ev(seq: Long, kind: EventKind = EventKind.TOKEN_DELTA, visibility: StreamVisibility = StreamVisibility.TICKER) =
        com.apex.agent.core.cluster.model.ClusterStreamEvent(
            seq = seq, threadId = "t", runId = "r", kind = kind, text = "x",
            visibility = visibility, correlationId = CorrelationId("c"), ts = seq,
        )

    @Test
    fun `seq is globally monotonic`() = runTest {
        val log = InMemoryClusterEventLog()
        val s1 = log.append(ev(0))
        val s2 = log.append(ev(0))
        assertEquals(s1 + 1, s2)
        assertEquals(s2, log.lastSeq)
    }

    @Test
    fun `audit only events never reach projections`() = runTest {
        val log = InMemoryClusterEventLog()
        log.append(ev(0, EventKind.AUDIT_ONLY, StreamVisibility.AUDIT_ONLY))
        val replayed = log.replay(1)
        assertEquals(1, replayed.size)
    }

    @Test
    fun `depth zero projection excludes detail events`() = runTest {
        val log = InMemoryClusterEventLog()
        var seen = 0
        val job = launch {
            log.subscribe(depth = 0).collect { seen++ }
        }
        log.append(ev(0, EventKind.TOOL_STARTED, StreamVisibility.DETAIL))
        log.append(ev(0, EventKind.FINAL_ANSWER, StreamVisibility.STREAM))
        kotlinx.coroutines.yield()
        job.cancel()
        // DETAIL 事件在 depth=0 投影被过滤
        assertEquals(1, seen)
    }
}

class JsonlEventStoreTest {

    @Test
    fun `append then reload preserves events and range reads`() = runTest {
        val dir: File = Files.createTempDirectory("cluster-bus").toFile()
        val file = File(dir, "events.jsonl")
        val store = JsonlClusterEventStore(file)
        store.append(listOf(ev(1), ev(2), ev(3)))
        val store2 = JsonlClusterEventStore(file)
        assertEquals(3, store2.load().size)
        assertEquals(2, store2.readRange(2, 10).size)
        val pruned = store2.pruneBefore("t", beforeTs = 2)
        assertEquals(1, pruned)
        assertEquals(2, store2.load().size)
    }

    private fun ev(seq: Long) = com.apex.agent.core.cluster.model.ClusterStreamEvent(
        seq = seq, threadId = "t", runId = "r", kind = EventKind.TOKEN_DELTA, text = "x",
        visibility = StreamVisibility.TICKER, correlationId = CorrelationId("c"), ts = seq,
    )
}

class CheckpointStoreTest {

    @Test
    fun `latest returns newest checkpoint`() = runTest {
        val store = InMemoryCheckpointStore()
        val cp1 = com.apex.agent.core.cluster.model.Checkpoint(
            id = "1", taskId = ClusterTaskId("t"), phase = com.apex.agent.core.cluster.model.CognitionPhase.EXECUTE,
            graphSnapshot = "{}", blackboardVersion = 1, createdAt = 100,
        )
        val cp2 = cp1.copy(id = "2", createdAt = 200)
        store.save(cp1)
        store.save(cp2)
        assertEquals("2", store.latest("t")!!.id)
        assertNull(store.latest("other"))
        assertNotNull(store.list("t"))
    }
}
