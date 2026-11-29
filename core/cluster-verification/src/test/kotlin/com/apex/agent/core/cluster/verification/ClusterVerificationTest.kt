package com.apex.agent.core.cluster.verification

import com.apex.agent.core.cluster.model.AgentSlotId
import com.apex.agent.core.cluster.model.ArtifactId
import com.apex.agent.core.cluster.model.ClusterTaskId
import com.apex.agent.core.cluster.model.ContractBlock
import com.apex.agent.core.cluster.model.ContextFork
import com.apex.agent.core.cluster.model.EvidenceKind
import com.apex.agent.core.cluster.model.ExclusionProof
import com.apex.agent.core.cluster.model.GateOutcome
import com.apex.agent.core.cluster.model.ModelProfileId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DisjointAuditTest {

    private val auditor = GlobDisjointAuditor()

    @Test
    fun `exact same file owned by two slots is rejected`() {
        val report = auditor.audit(
            ContractBlock(fileOwnership = mapOf("a" to listOf("src/x.kt"), "b" to listOf("src/x.kt"))),
        )
        assertFalse(report.parallelSafe)
        assertEquals(1, report.conflicts.size)
    }

    @Test
    fun `disjoint exact files pass`() {
        val report = auditor.audit(
            ContractBlock(fileOwnership = mapOf("a" to listOf("src/x.kt"), "b" to listOf("src/y.kt"))),
        )
        assertTrue(report.parallelSafe)
    }

    @Test
    fun `glob subtree intersects single file`() {
        val report = auditor.audit(
            ContractBlock(fileOwnership = mapOf("a" to listOf("src/**"), "b" to listOf("src/x.kt"))),
        )
        assertFalse(report.parallelSafe)
    }

    @Test
    fun `different directories pass`() {
        val report = auditor.audit(
            ContractBlock(fileOwnership = mapOf("a" to listOf("core/**"), "b" to listOf("app/**"))),
        )
        assertTrue(report.parallelSafe)
    }
}

class ExclusionProofVerifierTest {

    private val verifier = ExclusionProofVerifier()

    private val fork = ContextFork(
        fromCheckpointId = "cp1",
        readFiles = listOf(com.apex.agent.core.cluster.model.ForkedFile("a.kt", "sha-a")),
        tokenBudget = 1000,
    )

    @Test
    fun `proof of unmodified fork verifies`() {
        val proof = verifier.prove(fork)
        assertTrue(verifier.verify(fork, proof))
    }

    @Test
    fun `tampered fork fails verification`() {
        val proof = verifier.prove(fork)
        val tampered = fork.copy(readFiles = fork.readFiles + com.apex.agent.core.cluster.model.ForkedFile("b.kt", "sha-b"))
        assertFalse(verifier.verify(tampered, proof))
    }

    @Test
    fun `proof with exclusion flag off is rejected`() {
        val bad = ExclusionProof(excludedSecrets = false, hashOfIncludedContext = verifier.hashOf(fork))
        assertFalse(verifier.verify(fork, bad))
    }
}

class EvidenceBundleFactoryTest {

    private val producer = ModelProfileId("cloud-strong")
    private val reviewer = ModelProfileId("ondevice-7b")

    private fun request(gatePass: Boolean = true) = EvidenceBundleFactory.Request(
        taskId = ClusterTaskId("t"),
        artifactId = ArtifactId("a"),
        artifactVersion = 1,
        producerSlot = AgentSlotId("worker"),
        producerProfileId = producer,
        reviewerSlot = AgentSlotId("reviewer"),
        reviewerProfileId = reviewer,
        gate = if (gatePass) {
            LocalGateRunner(NoopRunner).runAll(listOf("./gradlew jvmTest"), null, 60_000).let {
                it.copy(allPassed = true)
            }
        } else {
            LocalGateRunner(NoopRunner).runAll(listOf("fail"), null, 60_000)
        },
        diffStat = "1 file changed",
        exclusionProofHash = "hash",
        fileOwnershipCheck = true,
        kinds = setOf(EvidenceKind.BUILD, EvidenceKind.TEST),
    )

    @Test
    fun `happy path builds passing bundle with required kinds`() {
        val factory = EvidenceBundleFactory()
        val bundle = factory.build(request(gatePass = true))
        assertEquals(GateOutcome.PASS, bundle.outcome)
        val gate = EvidenceBundleFactory.evaluateGate(bundle, setOf(EvidenceKind.BUILD, EvidenceKind.TEST))
        assertEquals(GateOutcome.PASS, gate.outcome)
    }

    @Test
    fun `same profile reviewer fails bundle`() {
        val factory = EvidenceBundleFactory()
        val bundle = factory.build(request().copy(reviewerProfileId = producer))
        assertEquals(GateOutcome.FAIL, bundle.outcome)
    }

    @Test
    fun `missing required kind blocks audit instead of pass`() {
        val factory = EvidenceBundleFactory()
        val bundle = factory.build(request())
        val gate = EvidenceBundleFactory.evaluateGate(bundle, setOf(EvidenceKind.SCREENSHOT))
        assertEquals(GateOutcome.BLOCKED_AUDIT, gate.outcome)
        assertNotNull(gate.reasons.firstOrNull())
    }
}

class MergeQueueTest {

    @Test
    fun `serial merge succeeds without conflict`() = runTest {
        val queue = SerialMergeQueue(conflictDir = Files.createTempDirectory("merge").toString())
        val outcome = queue.enqueue("t", ArtifactId("a")) { null }
        assertTrue(outcome is MergeOutcome.Merged)
        assertEquals(0, queue.depth("t"))
    }

    @Test
    fun `conflict is preserved for arbiter`() = runTest {
        val dir = Files.createTempDirectory("merge").toString()
        val queue = SerialMergeQueue(conflictDir = dir)
        val outcome = queue.enqueue("t", ArtifactId("a")) { "CONFLICT: both modified x.kt" }
        assertTrue(outcome is MergeOutcome.Conflict)
        assertTrue((outcome as MergeOutcome.Conflict).preservedAt.startsWith(dir))
    }

    @Test
    fun `queue is globally serial per task`() = runTest {
        val queue = SerialMergeQueue(conflictDir = "/tmp/x")
        val order = mutableListOf<Int>()
        queue.enqueue("t", ArtifactId("a")) { order.add(1); null }
        queue.enqueue("t", ArtifactId("b")) { order.add(2); null }
        assertEquals(listOf(1, 2), order)
    }
}

/** 固定行为的门禁命令 runner fake。 */
object NoopRunner : GateCommandRunner {
    override suspend fun run(command: String, cwd: String?, timeoutMillis: Long): GateCommandOutcome =
        if (command == "fail") {
            GateCommandOutcome(exitCode = 1, outputTail = "FAILED", durationMillis = 1)
        } else {
            GateCommandOutcome(exitCode = 0, outputTail = "BUILD SUCCESSFUL", durationMillis = 1)
        }
}
