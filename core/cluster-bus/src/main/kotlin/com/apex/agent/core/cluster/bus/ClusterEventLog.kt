package com.apex.agent.core.cluster.bus

import com.apex.agent.core.cluster.model.ClusterStreamEvent
import com.apex.agent.core.cluster.model.StreamVisibility
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * # 集群事件日志（V3 终版 §9.1）
 *
 * 唯一 append-only 真源：`seq` 全局单调，是断线重放锚点。上层三个投影
 * （主流 / 卡片 ticker / 详情）各自订阅同一日志，互不争抢 drain
 * （One Event Log, Many Views）。订阅粒度支持 channels + namespaces + depth。
 */
interface ClusterEventLog {
    /** 追加事件；返回分配的全局 seq。实现必须保证单调递增。 */
    suspend fun append(event: ClusterStreamEvent): Long

    /** 发布带自动 seq 的事件（便捷入口）。 */
    suspend fun publish(build: (seq: Long) -> ClusterStreamEvent): Long

    /** 订阅投影：[channels] 为空视为全订阅；[namespaces] 为空视为全命名空间。 */
    fun subscribe(
        channels: Set<EventChannel> = EventChannel.ALL,
        namespaces: Set<String> = emptySet(),
        depth: Int = 2,
    ): Flow<ClusterStreamEvent>

    /** 按 seq 重放（断线续传 / time-travel）。 */
    suspend fun replay(fromSeq: Long, limit: Int = 1024): List<ClusterStreamEvent>

    /** 当前最大 seq；空日志为 0。 */
    val lastSeq: Long
}

enum class EventChannel(val kinds: Set<com.apex.agent.core.cluster.model.EventKind>) {
    MESSAGES(setOf(
        com.apex.agent.core.cluster.model.EventKind.MESSAGE_FINAL,
        com.apex.agent.core.cluster.model.EventKind.FINAL_ANSWER,
        com.apex.agent.core.cluster.model.EventKind.RUN_STARTED,
        com.apex.agent.core.cluster.model.EventKind.RUN_FINISHED,
        com.apex.agent.core.cluster.model.EventKind.RUN_ERROR,
        com.apex.agent.core.cluster.model.EventKind.RUN_INTERRUPTED,
    )),
    TOOLS(setOf(
        com.apex.agent.core.cluster.model.EventKind.TOOL_STARTED,
        com.apex.agent.core.cluster.model.EventKind.TOOL_PROGRESS,
        com.apex.agent.core.cluster.model.EventKind.TOOL_FINISHED,
        com.apex.agent.core.cluster.model.EventKind.STEP_STARTED,
        com.apex.agent.core.cluster.model.EventKind.STEP_FINISHED,
    )),
    LIFECYCLE(setOf(
        com.apex.agent.core.cluster.model.EventKind.PHASE_CHANGED,
        com.apex.agent.core.cluster.model.EventKind.CONFIRM_REQUIRED,
        com.apex.agent.core.cluster.model.EventKind.BUDGET_WARNING,
    )),
    VALUES(setOf(com.apex.agent.core.cluster.model.EventKind.ARTIFACT_VERSIONED)),
    COGNITION(setOf(com.apex.agent.core.cluster.model.EventKind.PHASE_CHANGED, com.apex.agent.core.cluster.model.EventKind.AUDIT_ONLY)),
    DELTAS(setOf(
        com.apex.agent.core.cluster.model.EventKind.TOKEN_DELTA,
        com.apex.agent.core.cluster.model.EventKind.REASONING_DELTA,
    ));

    companion object {
        val ALL: Set<EventChannel> = entries.toSet()
    }
}

/**
 * 事件持久化端口：JSONL 追加 + 快照。实现必须原子写（tmp + rename）。
 * 升级位：后续可换 RoomClusterStore 而不动日志语义。
 */
interface ClusterEventStore {
    /** 追加一批事件（fsync 语义由实现决定）。 */
    suspend fun append(events: List<ClusterStreamEvent>)

    /** 读全部（启动恢复用）。 */
    suspend fun load(): List<ClusterStreamEvent>

    /** 按 seq 升序读一段。 */
    suspend fun readRange(fromSeq: Long, limit: Int): List<ClusterStreamEvent>

    /** 清理 task 维度过期分区（默认保留 30 天，设置可调）。清理前后各写一条审计。 */
    suspend fun pruneBefore(taskId: String, beforeTs: Long): Int
}

/**
 * 内存事件日志（默认实现）：MutableSharedFlow 扇出 + 可选持久化。
 * `extraBufferCapacity = 256` 与信箱容量对齐；订阅者慢时丢最旧（投影可按 seq 重放补齐）。
 */
class InMemoryClusterEventLog(
    private val store: ClusterEventStore? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : ClusterEventLog {

    private val seqCounter = AtomicLong(0)
    private val mutex = Mutex()
    private val flow = MutableSharedFlow<ClusterStreamEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    private val buffer = ArrayDeque<ClusterStreamEvent>()

    override suspend fun append(event: ClusterStreamEvent): Long {
        val seq = seqCounter.incrementAndGet()
        val stamped = event.copy(seq = seq)
        mutex.withLock {
            buffer.addLast(stamped)
            if (buffer.size > MAX_BUFFER) buffer.removeFirst()
            store?.append(listOf(stamped))
        }
        flow.emit(stamped)
        return seq
    }

    override suspend fun publish(build: (seq: Long) -> ClusterStreamEvent): Long =
        append(build(seqCounter.get() + 1)).also { }

    override fun subscribe(
        channels: Set<EventChannel>,
        namespaces: Set<String>,
        depth: Int,
    ): Flow<ClusterStreamEvent> {
        val kinds = channels.flatMapTo(mutableSetOf()) { it.kinds }
        return flow.asSharedFlow().filter { event ->
            event.kind in kinds &&
                (namespaces.isEmpty() || event.subagentRunId in namespaces || event.threadId in namespaces) &&
                visibilityAllowed(event.visibility, depth)
        }
    }

    override suspend fun replay(fromSeq: Long, limit: Int): List<ClusterStreamEvent> {
        store?.let { s ->
            val persisted = s.readRange(fromSeq, limit)
            if (persisted.isNotEmpty()) return persisted
        }
        return mutex.withLock { buffer.filter { it.seq >= fromSeq }.take(limit) }
    }

    override val lastSeq: Long get() = seqCounter.get()

    /** depth=0 只允许 TICKER/STREAM 级；depth≥1 允许 DETAIL；AUDIT_ONLY 永不进投影。 */
    private fun visibilityAllowed(visibility: StreamVisibility, depth: Int): Boolean = when (visibility) {
        StreamVisibility.AUDIT_ONLY -> false
        StreamVisibility.DETAIL -> depth >= 1
        else -> true
    }

    companion object {
        private const val MAX_BUFFER = 10_000
    }
}

/** 信箱满时的背压信号：producer 卡片小字「信箱满 · 等待」，不丢消息。 */
class MailboxOverflowException internal constructor() : RuntimeException("cluster mailbox overflow")
