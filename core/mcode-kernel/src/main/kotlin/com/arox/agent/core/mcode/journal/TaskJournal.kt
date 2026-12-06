package com.arox.agent.core.mcode.journal

import com.arox.agent.core.mcode.RkJson
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * TaskJournal（卷04 A4-6 三份权威源之一；Spec 2.2 B6 续跑纪律）。
 *
 * 写前日志语义：每个步骤先以 `in_progress` 落盘，执行结束后再追加一条同 `seq` 的
 * `committed` / `failed` 记录。进程在动作执行中途死亡时，磁盘上只留 `in_progress`，
 * 续跑逻辑据 [receiptIdsCommitted] 判断副作用是否已发生——绝不靠 working memory。
 *
 * - 落盘一律 [RkJson.strict]（键集固定，供审计与哈希）；读取一律 [RkJson.lenient]
 *   （新版本内核写出的额外字段不致让旧版本读不出整行）。
 * - B6 防「用新执行器重放旧步骤」：每条记录都带 [ExecutorIdentity] 的四轴指纹
 *   （executor 版本码 + sha256、slot_generation、protocol_version、capability_snapshot_version），
 *   续跑前用 [TaskJournal.staleCheckpoint] 比对，任一不符即 STALE_CHECKPOINT_AWAITING_USER。
 * - `reflection_used` 是 run 级 0|1 标志（S-21）：`beginStep` 从既有记录继承、`commit` 写入权威值，
 *   续跑不重置、重放不回退。
 */

/** 步骤状态：`in_progress`（写前日志）→ `committed` | `failed`。 */
@Serializable
enum class JournalStepStatus { in_progress, committed, failed }

/**
 * 一行 TaskJournal 记录（JSONL）。`seq` 在 run 内单调递增，从 0 起；同一步骤的
 * `in_progress` 与 `committed` 共享同一个 `seq`。
 */
@Serializable
data class TaskJournalEntry(
    @SerialName("run_id") val runId: String,
    val seq: Long,
    val step: Int,
    val status: JournalStepStatus,
    /** Action 的 tool + args 规范 JSON 的 sha256（`sha256:<hex>`）。 */
    @SerialName("action_digest") val actionDigest: String? = null,
    @SerialName("observation_ref") val observationRef: String? = null,
    @SerialName("capability_snapshot_version") val capabilitySnapshotVersion: Int,
    @SerialName("slot_generation") val slotGeneration: Int,
    @SerialName("protocol_version") val protocolVersion: Int,
    @SerialName("consent_id") val consentId: String? = null,
    @SerialName("wall_ms") val wallMs: Long = 0,
    // ── Spec 2.2 B6 补字段：防「用新执行器重放旧步骤」 ─────────────────────────────
    @SerialName("executor_version_code") val executorVersionCode: Int,
    @SerialName("executor_sha256") val executorSha256: String,
    /** [RkJson.KERNEL_CONTRACT_VERSION]。 */
    @SerialName("kernel_contract_version") val kernelContractVersion: String,
    /** 0 | 1，run 级，续跑不重置。 */
    @SerialName("reflection_used") val reflectionUsed: Int = 0,
    @SerialName("receipt_ids_committed") val receiptIdsCommitted: List<String> = emptyList(),
    /** ISO-8601（`Instant.ofEpochMilli(clock()).toString()`）。 */
    @SerialName("recorded_at") val recordedAt: String,
) {
    init {
        require(runId.isNotBlank()) { "run_id must not be blank" }
        require(seq >= 0) { "seq must be >= 0" }
        require(step >= 0) { "step must be >= 0" }
        require(wallMs >= 0) { "wall_ms must be >= 0" }
        require(reflectionUsed == 0 || reflectionUsed == 1) { "reflection_used is 0|1 (S-21)" }
    }
}

/** 执行器身份四轴（B6 续跑比对的依据）。 */
data class ExecutorIdentity(
    val versionCode: Int,
    val sha256: String,
    val slotGeneration: Int,
    val protocolVersion: Int,
    val capabilitySnapshotVersion: Int,
) {
    init {
        require(sha256.isNotBlank()) { "executor sha256 must not be blank" }
    }
}

enum class StaleReason { EXECUTOR_VERSION_MISMATCH, SLOT_MISMATCH, PROTOCOL_MISMATCH, SNAPSHOT_MISMATCH }

data class StaleCheck(val stale: Boolean, val reasons: List<StaleReason>) {
    companion object {
        val FRESH = StaleCheck(stale = false, reasons = emptyList())
    }
}

/** TaskJournal 的持久化端口：append-only，按 run 读取。 */
interface JournalStore {
    suspend fun append(entry: TaskJournalEntry)

    suspend fun load(runId: String): List<TaskJournalEntry>
}

/** 进程内实现（测试 / 宿主自管持久化时使用）。 */
class InMemoryJournalStore : JournalStore {
    private val mutex = Mutex()
    private val runs = LinkedHashMap<String, MutableList<TaskJournalEntry>>()

    override suspend fun append(entry: TaskJournalEntry) = mutex.withLock {
        runs.getOrPut(entry.runId) { ArrayList() }.add(entry)
        Unit
    }

    override suspend fun load(runId: String): List<TaskJournalEntry> = mutex.withLock {
        runs[runId]?.toList() ?: emptyList()
    }
}

/**
 * 文件实现：每个 run 一个 JSONL 文件 `<dir>/<runId>.jsonl`。
 *
 * - 追加用 `FileChannel.write` + `force(true)`（fsync），写前日志落盘后才允许执行动作。
 * - 读取按行解码：空行 / 损坏行（半行、非法 JSON、缺字段）一律跳过并计数（[skippedLines]），
 *   永远不因坏行抛异常；非法 UTF-8 字节按替换字符解码而不是抛出。
 * - I/O 异常（权限、磁盘）照常向上抛——把权威源读失败当成空日志会导致副作用重发。
 */
class FileJournalStore(val dir: File) : JournalStore {
    private val mutex = Mutex()
    private companion object { const val NEWLINE_BYTE: Byte = '\n'.code.toByte() }
    private val skippedByRun = ConcurrentHashMap<String, Int>()

    init {
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IllegalStateException("TaskJournal directory cannot be created: $dir")
        }
    }

    fun fileFor(runId: String): File {
        require(runId.isNotBlank() && runId.none { it == '/' || it == '\\' }) {
            "run_id must be a plain file-name segment: $runId"
        }
        return File(dir, "$runId.jsonl")
    }

    /** 最近一次 [load] 中因空行 / 损坏而被跳过的行数（按 run，观测项）。 */
    fun skippedLines(runId: String): Int = skippedByRun[runId] ?: 0

    /** 所有 run 累计跳过行数。 */
    val totalSkippedLines: Int
        get() = skippedByRun.values.sum()

    override suspend fun append(entry: TaskJournalEntry) = mutex.withLock {
        val line = RkJson.strict.encodeToString(TaskJournalEntry.serializer(), entry) + "\n"
        val file = fileFor(entry.runId)
        FileChannel.open(
            file.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
        ).use { channel ->
            // 不用 APPEND：需要先读末字节判断上一行是否为半行；定位到文件末尾再写即等价追加。
            // 上一行若是半行（进程在写入中途死亡，没有换行结尾），先补一个换行把它隔离成
            // 独立的坏行，再追加本条——否则新记录会被拼进坏行里一起丢失（续跑真源不可丢）。
            val size = channel.size()
            if (size > 0) {
                val last = ByteBuffer.allocate(1)
                channel.read(last, size - 1)
                if (last.get(0) != NEWLINE_BYTE) {
                    val separator = ByteBuffer.wrap(byteArrayOf(NEWLINE_BYTE))
                    channel.position(size)
                    while (separator.hasRemaining()) channel.write(separator)
                }
            }
            channel.position(channel.size())
            val buffer = ByteBuffer.wrap(line.toByteArray(Charsets.UTF_8))
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            channel.force(true)
        }
    }

    override suspend fun load(runId: String): List<TaskJournalEntry> = mutex.withLock {
        val file = fileFor(runId)
        if (!file.isFile) {
            skippedByRun[runId] = 0
            return@withLock emptyList()
        }
        val text = decodeLeniently(file)
        val entries = ArrayList<TaskJournalEntry>()
        var skipped = 0
        // 行序列：末尾换行之后的空段不是一行；文件中间的空行才算坏行。
        val rawLines = text.split('\n')
        val lines = if (rawLines.isNotEmpty() && rawLines.last().isEmpty()) rawLines.dropLast(1) else rawLines
        for (raw in lines) {
            val line = raw.trim()
            val entry = if (line.isEmpty()) null else decodeEntry(line)
            if (entry == null) skipped += 1 else entries.add(entry)
        }
        skippedByRun[runId] = skipped
        entries
    }

    private fun decodeEntry(line: String): TaskJournalEntry? =
        try {
            RkJson.lenient.decodeFromString(TaskJournalEntry.serializer(), line)
        } catch (e: Exception) {
            null
        }

    private fun decodeLeniently(file: File): String {
        if (file.length() == 0L) return ""
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return decoder.decode(ByteBuffer.wrap(file.readBytes())).toString()
    }
}

/**
 * 内核循环使用的写前日志门面。
 *
 * 用法：`beginStep` → 执行动作 → `commit`（带 receipt ids 与 reflection_used）或 `fail`。
 * 续跑时：`lastCheckpoint` 取检查点 → `staleCheckpoint` 判新旧执行器 → `receiptIdsCommitted`
 * 灌入 ReceiptLedger 后再重放。
 */
class TaskJournal(
    private val store: JournalStore,
    private val clock: () -> Long,
) {
    private val mutex = Mutex()

    /** 写入 `in_progress` 记录；`seq` 接在 run 既有记录之后，`reflection_used` 从既有记录继承。 */
    suspend fun beginStep(
        runId: String,
        step: Int,
        executor: ExecutorIdentity,
        consentId: String?,
        actionDigest: String,
    ): TaskJournalEntry = mutex.withLock {
        val existing = store.load(runId)
        val entry = TaskJournalEntry(
            runId = runId,
            seq = (existing.maxOfOrNull { it.seq } ?: -1L) + 1L,
            step = step,
            status = JournalStepStatus.in_progress,
            actionDigest = actionDigest,
            observationRef = null,
            capabilitySnapshotVersion = executor.capabilitySnapshotVersion,
            slotGeneration = executor.slotGeneration,
            protocolVersion = executor.protocolVersion,
            consentId = consentId,
            wallMs = 0,
            executorVersionCode = executor.versionCode,
            executorSha256 = executor.sha256,
            kernelContractVersion = RkJson.KERNEL_CONTRACT_VERSION,
            reflectionUsed = if (existing.any { it.reflectionUsed == 1 }) 1 else 0,
            receiptIdsCommitted = emptyList(),
            recordedAt = now(),
        )
        store.append(entry)
        entry
    }

    /** 追加同 `seq` 的 `committed` 记录；receipt ids 与 reflection_used 以此为准。 */
    suspend fun commit(
        entry: TaskJournalEntry,
        observationRef: String?,
        wallMs: Long,
        receiptIds: List<String>,
        reflectionUsed: Int,
    ): TaskJournalEntry = mutex.withLock {
        require(entry.status == JournalStepStatus.in_progress) { "only an in_progress step can be committed" }
        val committed = entry.copy(
            status = JournalStepStatus.committed,
            observationRef = observationRef,
            wallMs = wallMs,
            receiptIdsCommitted = receiptIds.toList(),
            reflectionUsed = reflectionUsed,
            recordedAt = now(),
        )
        store.append(committed)
        committed
    }

    /** 追加同 `seq` 的 `failed` 记录（receipt ids 保持为空：失败步骤不产生已提交回执）。 */
    suspend fun fail(entry: TaskJournalEntry, observationRef: String?): TaskJournalEntry = mutex.withLock {
        require(entry.status == JournalStepStatus.in_progress) { "only an in_progress step can fail" }
        val failed = entry.copy(
            status = JournalStepStatus.failed,
            observationRef = observationRef,
            recordedAt = now(),
        )
        store.append(failed)
        failed
    }

    /** 最后一条 `committed`；没有则最后一条 `in_progress`（崩溃残留，续跑需查回执幂等表）。 */
    suspend fun lastCheckpoint(runId: String): TaskJournalEntry? {
        val entries = store.load(runId)
        return entries.lastOrNull { it.status == JournalStepStatus.committed }
            ?: entries.lastOrNull { it.status == JournalStepStatus.in_progress }
    }

    /**
     * 检查点与当前执行器身份比对：executor 版本码 / sha256、slot_generation、
     * protocol_version、capability_snapshot_version 任一不符即 stale（B6）。
     */
    fun staleCheckpoint(entry: TaskJournalEntry, current: ExecutorIdentity): StaleCheck {
        val reasons = ArrayList<StaleReason>(4)
        if (entry.executorVersionCode != current.versionCode || entry.executorSha256 != current.sha256) {
            reasons.add(StaleReason.EXECUTOR_VERSION_MISMATCH)
        }
        if (entry.slotGeneration != current.slotGeneration) {
            reasons.add(StaleReason.SLOT_MISMATCH)
        }
        if (entry.protocolVersion != current.protocolVersion) {
            reasons.add(StaleReason.PROTOCOL_MISMATCH)
        }
        if (entry.capabilitySnapshotVersion != current.capabilitySnapshotVersion) {
            reasons.add(StaleReason.SNAPSHOT_MISMATCH)
        }
        return if (reasons.isEmpty()) StaleCheck.FRESH else StaleCheck(stale = true, reasons = reasons)
    }

    /** 所有 `committed` 记录的 receipt ids 并集（保持首次出现顺序），供 ResumeBundle / ReceiptLedger 恢复。 */
    suspend fun receiptIdsCommitted(runId: String): Set<String> {
        val out = LinkedHashSet<String>()
        for (entry in store.load(runId)) {
            if (entry.status == JournalStepStatus.committed) out.addAll(entry.receiptIdsCommitted)
        }
        return out
    }

    private fun now(): String = Instant.ofEpochMilli(clock()).toString()
}
