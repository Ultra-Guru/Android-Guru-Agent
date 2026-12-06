package com.arox.agent.core.mcode.journal

import com.arox.agent.core.mcode.RkJson
import java.io.File
import java.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [TaskJournal] / [FileJournalStore] / [ReceiptLedger] 测试（卷04 A4-6、Spec 2.2 B6、N-12、S-21）。
 *
 * 覆盖：写前日志（in_progress → committed / failed 同 seq）、lastCheckpoint 取舍、receipt ids 并集、
 * staleCheckpoint 四轴比对、reflection_used 续跑继承、seq 跨实例续号、JSONL 持久化 + fsync 追加、
 * 坏行 / 空行跳过并计数、lenient 前向兼容、strict 落盘键名、目录逃逸拒绝、幂等表去重与恢复。
 *
 * 纯 JVM：JUnit4 + TemporaryFolder + runTest + 假钟，无 mock 框架。
 */
class TaskJournalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_700_000_000_000L
    private val clock: () -> Long = { now }

    private val executor = ExecutorIdentity(
        versionCode = 42,
        sha256 = "sha256:" + "a".repeat(64),
        slotGeneration = 3,
        protocolVersion = 2,
        capabilitySnapshotVersion = 7,
    )

    private fun newJournal(store: JournalStore = InMemoryJournalStore()) = TaskJournal(store, clock)

    private fun journalDir(): File = tmp.newFolder("journal")

    /** suspend 版 assertThrows：JUnit 的 ThrowingRunnable 不能调用 suspend 函数。 */
    private suspend fun assertRejected(block: suspend () -> Unit) {
        var thrown: IllegalArgumentException? = null
        try {
            block()
        } catch (e: IllegalArgumentException) {
            thrown = e
        }
        assertNotNull("expected IllegalArgumentException", thrown)
    }

    private fun entry(
        runId: String = "run-1",
        seq: Long = 0,
        step: Int = 1,
        status: JournalStepStatus = JournalStepStatus.committed,
        actionDigest: String? = "sha256:d1",
        consentId: String? = null,
        wallMs: Long = 5,
        reflectionUsed: Int = 0,
        receiptIds: List<String> = listOf("rc-1"),
        recordedAt: String = "2026-12-05T01:12:03Z",
    ) = TaskJournalEntry(
        runId = runId, seq = seq, step = step, status = status, actionDigest = actionDigest,
        capabilitySnapshotVersion = 7, slotGeneration = 3, protocolVersion = 2, consentId = consentId, wallMs = wallMs,
        executorVersionCode = 42, executorSha256 = executor.sha256, kernelContractVersion = RkJson.KERNEL_CONTRACT_VERSION,
        reflectionUsed = reflectionUsed, receiptIdsCommitted = receiptIds, recordedAt = recordedAt,
    )

    @Test
    fun `begin step writes an in_progress entry carrying the executor identity`() = runTest {
        val store = InMemoryJournalStore()
        val journal = newJournal(store)

        val entry = journal.beginStep("run-1", step = 1, executor = executor, consentId = "cs-1", actionDigest = "sha256:deadbeef")

        assertEquals(JournalStepStatus.in_progress, entry.status)
        assertEquals(0L, entry.seq)
        assertEquals(1, entry.step)
        assertEquals("sha256:deadbeef", entry.actionDigest)
        assertNull(entry.observationRef)
        assertEquals(7, entry.capabilitySnapshotVersion)
        assertEquals(3, entry.slotGeneration)
        assertEquals(2, entry.protocolVersion)
        assertEquals("cs-1", entry.consentId)
        assertEquals(0L, entry.wallMs)
        assertEquals(42, entry.executorVersionCode)
        assertEquals(executor.sha256, entry.executorSha256)
        assertEquals(RkJson.KERNEL_CONTRACT_VERSION, entry.kernelContractVersion)
        assertEquals(0, entry.reflectionUsed)
        assertTrue(entry.receiptIdsCommitted.isEmpty())
        assertEquals(Instant.ofEpochMilli(now).toString(), entry.recordedAt)
        assertEquals(listOf(entry), store.load("run-1"))
    }

    @Test
    fun `commit appends a committed entry sharing the seq and becomes the last checkpoint`() = runTest {
        val store = InMemoryJournalStore()
        val journal = newJournal(store)
        val entry = journal.beginStep("run-1", step = 1, executor = executor, consentId = null, actionDigest = "sha256:d1")
        now += 1_500L

        val committed = journal.commit(
            entry,
            observationRef = "journal://run-1/receipt/rc-1",
            wallMs = 1_500L,
            receiptIds = listOf("rc-1"),
            reflectionUsed = 1,
        )

        assertEquals(JournalStepStatus.committed, committed.status)
        assertEquals(entry.seq, committed.seq)
        assertEquals(1, committed.step)
        assertEquals("sha256:d1", committed.actionDigest)
        assertEquals("journal://run-1/receipt/rc-1", committed.observationRef)
        assertEquals(1_500L, committed.wallMs)
        assertEquals(listOf("rc-1"), committed.receiptIdsCommitted)
        assertEquals(1, committed.reflectionUsed)
        assertEquals(Instant.ofEpochMilli(now).toString(), committed.recordedAt)
        assertEquals(executor.sha256, committed.executorSha256)

        val entries = store.load("run-1")
        assertEquals(listOf(JournalStepStatus.in_progress, JournalStepStatus.committed), entries.map { it.status })
        assertEquals(listOf(0L, 0L), entries.map { it.seq })
        assertEquals(committed, journal.lastCheckpoint("run-1"))
        assertEquals(setOf("rc-1"), journal.receiptIdsCommitted("run-1"))
    }

    @Test
    fun `seq increments per step and last checkpoint prefers the latest committed entry`() = runTest {
        val journal = newJournal()
        val first = journal.beginStep("run-1", step = 1, executor = executor, consentId = null, actionDigest = "sha256:d1")
        journal.commit(first, observationRef = null, wallMs = 10, receiptIds = listOf("rc-1"), reflectionUsed = 0)
        val second = journal.beginStep("run-1", step = 2, executor = executor, consentId = null, actionDigest = "sha256:d2")
        val secondCommitted = journal.commit(second, observationRef = null, wallMs = 20, receiptIds = listOf("rc-2"), reflectionUsed = 0)
        val third = journal.beginStep("run-1", step = 3, executor = executor, consentId = null, actionDigest = "sha256:d3")

        assertEquals(1L, second.seq)
        assertEquals(2L, third.seq)
        assertEquals(secondCommitted, journal.lastCheckpoint("run-1"))
    }

    @Test
    fun `last checkpoint falls back to the latest in_progress entry when nothing is committed`() = runTest {
        val journal = newJournal()
        assertNull(journal.lastCheckpoint("run-1"))

        val first = journal.beginStep("run-1", step = 1, executor = executor, consentId = null, actionDigest = "sha256:d1")
        assertEquals(first, journal.lastCheckpoint("run-1"))

        val second = journal.beginStep("run-1", step = 2, executor = executor, consentId = null, actionDigest = "sha256:d2")
        assertEquals(second, journal.lastCheckpoint("run-1"))
    }

    @Test
    fun `fail records a failed entry and never surfaces it as the checkpoint`() = runTest {
        val store = InMemoryJournalStore()
        val journal = newJournal(store)
        val entry = journal.beginStep("run-1", step = 1, executor = executor, consentId = "cs-1", actionDigest = "sha256:d1")
        now += 25L

        val failed = journal.fail(entry, observationRef = "journal://run-1/receipt/rc-err")

        assertEquals(JournalStepStatus.failed, failed.status)
        assertEquals(entry.seq, failed.seq)
        assertEquals("cs-1", failed.consentId)
        assertEquals("journal://run-1/receipt/rc-err", failed.observationRef)
        assertEquals(Instant.ofEpochMilli(now).toString(), failed.recordedAt)
        assertTrue(failed.receiptIdsCommitted.isEmpty())
        val failedLines = store.load("run-1").filter { it.status == JournalStepStatus.failed }
        assertEquals(listOf(failed), failedLines)
        assertEquals(JournalStepStatus.in_progress, journal.lastCheckpoint("run-1")?.status)
        assertTrue(journal.receiptIdsCommitted("run-1").isEmpty())
    }

    @Test
    fun `commit and fail reject entries that are not in_progress`() = runTest {
        val journal = newJournal()
        val entry = journal.beginStep("run-1", step = 1, executor = executor, consentId = null, actionDigest = "sha256:d1")
        val committed = journal.commit(entry, observationRef = null, wallMs = 1, receiptIds = emptyList(), reflectionUsed = 0)
        assertRejected {
            journal.commit(committed, observationRef = null, wallMs = 1, receiptIds = emptyList(), reflectionUsed = 0)
        }

        val other = journal.beginStep("run-1", step = 2, executor = executor, consentId = null, actionDigest = "sha256:d2")
        val failed = journal.fail(other, observationRef = null)
        assertRejected {
            journal.fail(failed, observationRef = null)
        }
    }

    @Test
    fun `receipt ids are the union of committed steps in first-seen order`() = runTest {
        val journal = newJournal()
        val e1 = journal.beginStep("run-1", step = 1, executor = executor, consentId = null, actionDigest = "sha256:d1")
        journal.commit(e1, observationRef = null, wallMs = 1, receiptIds = listOf("rc-1", "rc-2"), reflectionUsed = 0)
        val e2 = journal.beginStep("run-1", step = 2, executor = executor, consentId = null, actionDigest = "sha256:d2")
        journal.commit(e2, observationRef = null, wallMs = 1, receiptIds = listOf("rc-2", "rc-3"), reflectionUsed = 0)
        val e3 = journal.beginStep("run-1", step = 3, executor = executor, consentId = null, actionDigest = "sha256:d3")
        journal.fail(e3, observationRef = null)
        journal.beginStep("run-1", step = 4, executor = executor, consentId = null, actionDigest = "sha256:d4")

        assertEquals(listOf("rc-1", "rc-2", "rc-3"), journal.receiptIdsCommitted("run-1").toList())
        assertTrue(journal.receiptIdsCommitted("run-2").isEmpty())
    }

    @Test
    fun `stale checkpoint reports an executor version or sha mismatch`() {
        val journal = newJournal()
        val probe = entry()
        assertEquals(StaleCheck.FRESH, journal.staleCheckpoint(probe, executor))
        assertFalse(journal.staleCheckpoint(probe, executor).stale)

        val newerVersion = journal.staleCheckpoint(probe, executor.copy(versionCode = 43))
        assertTrue(newerVersion.stale)
        assertEquals(listOf(StaleReason.EXECUTOR_VERSION_MISMATCH), newerVersion.reasons)

        val otherSha = journal.staleCheckpoint(probe, executor.copy(sha256 = "sha256:" + "b".repeat(64)))
        assertEquals(listOf(StaleReason.EXECUTOR_VERSION_MISMATCH), otherSha.reasons)
    }

    @Test
    fun `stale checkpoint reports slot, protocol and snapshot mismatches`() {
        val journal = newJournal()
        val probe = entry()

        assertEquals(listOf(StaleReason.SLOT_MISMATCH), journal.staleCheckpoint(probe, executor.copy(slotGeneration = 4)).reasons)
        assertEquals(listOf(StaleReason.PROTOCOL_MISMATCH), journal.staleCheckpoint(probe, executor.copy(protocolVersion = 3)).reasons)
        assertEquals(listOf(StaleReason.SNAPSHOT_MISMATCH), journal.staleCheckpoint(probe, executor.copy(capabilitySnapshotVersion = 8)).reasons)

        val everything = journal.staleCheckpoint(
            probe,
            executor.copy(versionCode = 99, sha256 = "sha256:" + "c".repeat(64), slotGeneration = 9, protocolVersion = 9, capabilitySnapshotVersion = 9),
        )
        assertTrue(everything.stale)
        assertEquals(
            listOf(
                StaleReason.EXECUTOR_VERSION_MISMATCH,
                StaleReason.SLOT_MISMATCH,
                StaleReason.PROTOCOL_MISMATCH,
                StaleReason.SNAPSHOT_MISMATCH,
            ),
            everything.reasons,
        )
        assertFalse(StaleCheck.FRESH.stale)
        assertTrue(StaleCheck.FRESH.reasons.isEmpty())
    }

    @Test
    fun `reflection_used is inherited by later steps and never reset on resume`() = runTest {
        val dir = journalDir()
        val first = TaskJournal(FileJournalStore(dir), clock)
        val e1 = first.beginStep("run-1", step = 1, executor = executor, consentId = null, actionDigest = "sha256:d1")
        assertEquals(0, e1.reflectionUsed)
        first.commit(e1, observationRef = null, wallMs = 1, receiptIds = listOf("rc-1"), reflectionUsed = 1)

        // 同一进程：下一步的 in_progress 记录继承 run 级标志。
        val e2 = first.beginStep("run-1", step = 2, executor = executor, consentId = null, actionDigest = "sha256:d2")
        assertEquals(1, e2.reflectionUsed)
        assertEquals(1, first.commit(e2, observationRef = null, wallMs = 1, receiptIds = listOf("rc-2"), reflectionUsed = 1).reflectionUsed)

        // 跨进程：新 TaskJournal 从同一目录恢复，标志不重置、seq 续号。
        val resumed = TaskJournal(FileJournalStore(dir), clock)
        assertEquals(1, resumed.lastCheckpoint("run-1")?.reflectionUsed)
        val e3 = resumed.beginStep("run-1", step = 3, executor = executor, consentId = null, actionDigest = "sha256:d3")
        assertEquals(1, e3.reflectionUsed)
        assertEquals(2L, e3.seq)
    }

    @Test
    fun `file store persists entries across instances and appends after reload`() = runTest {
        val dir = journalDir()
        val store = FileJournalStore(dir)
        val journal = newJournal(store)
        val e1 = journal.beginStep("run-1", step = 1, executor = executor, consentId = "cs-1", actionDigest = "sha256:d1")
        val committed = journal.commit(e1, observationRef = "journal://run-1/receipt/rc-1", wallMs = 12, receiptIds = listOf("rc-1"), reflectionUsed = 1)

        val file = File(dir, "run-1.jsonl")
        assertTrue(file.isFile)
        assertEquals(file, store.fileFor("run-1"))
        assertTrue(file.readText().endsWith("\n"))

        val reloaded = FileJournalStore(dir)
        assertEquals(listOf(e1, committed), reloaded.load("run-1"))
        assertEquals(0, reloaded.skippedLines("run-1"))

        val resumed = newJournal(reloaded)
        val e2 = resumed.beginStep("run-1", step = 2, executor = executor, consentId = null, actionDigest = "sha256:d2")
        assertEquals(1L, e2.seq)
        assertEquals(3, FileJournalStore(dir).load("run-1").size)
        assertTrue(FileJournalStore(dir).load("run-2").isEmpty())
    }

    @Test
    fun `file store skips corrupt and blank lines, counts them and never throws`() = runTest {
        val dir = journalDir()
        val good = RkJson.strict.encodeToString(TaskJournalEntry.serializer(), entry(runId = "run-9", status = JournalStepStatus.in_progress, receiptIds = emptyList()))
        val committed = entry(runId = "run-9", seq = 1, step = 2, actionDigest = "sha256:d2", wallMs = 3, receiptIds = listOf("rc-9"), recordedAt = "2026-12-05T01:12:05Z")
        val file = File(dir, "run-9.jsonl")
        file.writeText(
            good + "\n" +
                "{not json at all\n" +
                "\n" +
                "{\"run_id\":\"run-9\",\"seq\":2}\n" +
                RkJson.strict.encodeToString(TaskJournalEntry.serializer(), committed) + "\n" +
                "{\"run_id\":\"run-9\",\"seq\":3,\"step\":3,\"status\":\"committed\",\"action_digest\":\"sha256:trun",
        )

        val store = FileJournalStore(dir)
        val loaded = store.load("run-9")
        assertEquals(listOf(0L, 1L), loaded.map { it.seq })
        assertEquals(committed, loaded[1])
        assertEquals(4, store.skippedLines("run-9"))
        assertEquals(4, store.totalSkippedLines)
        assertTrue(store.load("run-other").isEmpty())
        assertEquals(0, store.skippedLines("run-other"))

        // 追加仍从文件末尾继续，坏行不影响后续写入与计数。
        store.append(committed.copy(seq = 4, step = 4, receiptIdsCommitted = listOf("rc-10")))
        val again = FileJournalStore(dir).load("run-9")
        assertEquals(listOf(0L, 1L, 4L), again.map { it.seq })
        assertEquals(listOf("rc-9", "rc-10"), again.flatMap { it.receiptIdsCommitted })
    }

    @Test
    fun `file store reads entries written by a newer kernel with extra or omitted null fields`() = runTest {
        val dir = journalDir()
        val base = RkJson.strict.encodeToString(TaskJournalEntry.serializer(), entry(runId = "run-7", receiptIds = listOf("rc-7")))
        val withExtraKey = base.dropLast(1) + ",\"future_field\":{\"x\":1}}"
        val withoutNulls = base.replace("\"consent_id\":null,", "").replace("\"action_digest\":\"sha256:d1\",", "")
        File(dir, "run-7.jsonl").writeText(withExtraKey + "\n" + withoutNulls + "\n")

        val store = FileJournalStore(dir)
        val loaded = store.load("run-7")
        assertEquals(2, loaded.size)
        assertEquals(0, store.skippedLines("run-7"))
        assertEquals("sha256:d1", loaded[0].actionDigest)
        assertNull(loaded[1].actionDigest)
        assertNull(loaded[1].consentId)
        assertEquals(listOf("rc-7"), loaded[1].receiptIdsCommitted)
    }

    @Test
    fun `entries serialize with snake_case keys and lowercase status under strict json`() = runTest {
        val dir = journalDir()
        val journal = newJournal(FileJournalStore(dir))
        val e1 = journal.beginStep("run-1", step = 1, executor = executor, consentId = "cs-1", actionDigest = "sha256:d1")
        journal.commit(e1, observationRef = "journal://run-1/receipt/rc-1", wallMs = 12, receiptIds = listOf("rc-1"), reflectionUsed = 1)

        val lines = File(dir, "run-1.jsonl").readLines().filter { it.isNotBlank() }
        assertEquals(2, lines.size)
        val objects = lines.map { RkJson.parseObject(it) }
        assertEquals(
            setOf(
                "run_id", "seq", "step", "status", "action_digest", "observation_ref", "capability_snapshot_version",
                "slot_generation", "protocol_version", "consent_id", "wall_ms", "executor_version_code", "executor_sha256",
                "kernel_contract_version", "reflection_used", "receipt_ids_committed", "recorded_at",
            ),
            objects[0].keys,
        )
        assertEquals(objects[0].keys, objects[1].keys)
        assertEquals("\"in_progress\"", RkJson.encode(objects[0].getValue("status")))
        assertEquals("\"committed\"", RkJson.encode(objects[1].getValue("status")))
        assertEquals("\"sha256:d1\"", RkJson.encode(objects[0].getValue("action_digest")))
        assertEquals("42", RkJson.encode(objects[0].getValue("executor_version_code")))
        assertEquals("\"" + RkJson.KERNEL_CONTRACT_VERSION + "\"", RkJson.encode(objects[0].getValue("kernel_contract_version")))
        assertEquals("1", RkJson.encode(objects[1].getValue("reflection_used")))
        assertEquals("[\"rc-1\"]", RkJson.canonical(objects[1].getValue("receipt_ids_committed")))

        // strict 解码往返：落盘行是严格可读的契约对象。
        val round = RkJson.strict.decodeFromString(ListSerializer(TaskJournalEntry.serializer()), RkJson.encode(JsonArray(objects)))
        assertEquals(listOf(JournalStepStatus.in_progress, JournalStepStatus.committed), round.map { it.status })
        assertEquals(executor.sha256, round[0].executorSha256)
    }

    @Test
    fun `file store rejects run ids that would escape the journal directory`() {
        val store = FileJournalStore(journalDir())
        assertThrows(IllegalArgumentException::class.java) { store.fileFor("../evil") }
        assertThrows(IllegalArgumentException::class.java) { store.fileFor("sub/run") }
        assertThrows(IllegalArgumentException::class.java) { store.fileFor("a\\b") }
        assertThrows(IllegalArgumentException::class.java) { store.fileFor("") }
    }

    @Test
    fun `in-memory store isolates runs`() = runTest {
        val store = InMemoryJournalStore()
        val a = entry(runId = "run-a", actionDigest = "sha256:a")
        val b = entry(runId = "run-b", actionDigest = "sha256:b")
        store.append(a)
        store.append(b)
        store.append(a.copy(seq = 1))

        assertEquals(listOf(a, a.copy(seq = 1)), store.load("run-a"))
        assertEquals(listOf(b), store.load("run-b"))
        assertTrue(store.load("run-c").isEmpty())
        // 返回的是快照：外部修改不影响存储。
        store.load("run-a").toMutableList().clear()
        assertEquals(2, store.load("run-a").size)
    }

    @Test
    fun `entry validation rejects bad seq, step and reflection_used`() {
        assertThrows(IllegalArgumentException::class.java) { entry(seq = -1) }
        assertThrows(IllegalArgumentException::class.java) { entry(step = -1) }
        assertThrows(IllegalArgumentException::class.java) { entry(reflectionUsed = 2) }
        assertThrows(IllegalArgumentException::class.java) { entry(wallMs = -1) }
        assertThrows(IllegalArgumentException::class.java) { entry(runId = " ") }
        assertThrows(IllegalArgumentException::class.java) { ExecutorIdentity(1, " ", 1, 1, 1) }
    }

    // ── ReceiptLedger（N-12 / G12）──────────────────────────────────────────────────

    @Test
    fun `ledger commits a receipt once and rejects duplicates`() {
        val ledger = ReceiptLedger()
        assertFalse(ledger.isCommitted("run-1+tap+0"))
        assertTrue(ledger.commit("run-1+tap+0"))
        assertFalse(ledger.commit("run-1+tap+0"))
        assertTrue(ledger.isCommitted("run-1+tap+0"))
        assertFalse(ledger.isCommitted("run-1+tap+1"))
        assertEquals(1, ledger.size)
        assertThrows(IllegalArgumentException::class.java) { ledger.commit(" ") }
    }

    @Test
    fun `ledger restores the journal union and blocks a replayed side effect`() = runTest {
        val journal = newJournal()
        val e1 = journal.beginStep("run-1", step = 1, executor = executor, consentId = null, actionDigest = "sha256:d1")
        journal.commit(e1, observationRef = null, wallMs = 1, receiptIds = listOf("run-1+tap+0", "run-1+tap+1"), reflectionUsed = 0)
        val e2 = journal.beginStep("run-1", step = 2, executor = executor, consentId = null, actionDigest = "sha256:d2")
        journal.commit(e2, observationRef = null, wallMs = 1, receiptIds = listOf("run-1+swipe+0", "run-1+tap+1"), reflectionUsed = 0)

        val ledger = ReceiptLedger()
        ledger.restore(journal.receiptIdsCommitted("run-1"))
        assertEquals(listOf("run-1+tap+0", "run-1+tap+1", "run-1+swipe+0"), ledger.committed().toList())
        assertFalse(ledger.commit("run-1+tap+0"))
        assertTrue(ledger.commit("run-1+type+0"))
        ledger.restore(listOf("run-1+type+0", "run-1+back+0"))
        assertEquals(5, ledger.size)
        assertEquals(3, ledger.committed().count { it.startsWith("run-1+t") })
        assertThrows(IllegalArgumentException::class.java) { ledger.restore(listOf("x", "")) }
    }
}
