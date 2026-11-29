package com.apex.agent.core.cluster.bus

import com.apex.agent.core.cluster.model.ClusterStreamEvent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * JSONL 事件日志落地：一行一事件，启动全量加载，按 seq 有序读。
 * 追加写为主路径；[pruneBefore] 以「重写存活行」实现分区清理（原子替换）。
 */
class JsonlClusterEventStore(
    private val file: File,
    private val maxInMemory: Int = 100_000,
) : ClusterEventStore {

    private val mutex = Mutex()
    private val cache = ArrayDeque<ClusterStreamEvent>()
    private var loaded = false

    private suspend fun ensureLoaded() = mutex.withLock {
        if (loaded) return@withLock
        if (file.isFile) {
            file.useLines { lines ->
                lines.forEach { line ->
                    runCatching { ClusterJson.decode<ClusterStreamEvent>(line) }
                        .getOrNull()?.let { cache.addLast(it) }
                }
            }
        }
        loaded = true
    }

    override suspend fun append(events: List<ClusterStreamEvent>) {
        if (events.isEmpty()) return
        mutex.withLock {
            file.parentFile?.mkdirs()
            file.appendText(events.joinToString("\n", transform = { ClusterJson.encode(it) }) + "\n")
            events.forEach { ev ->
                cache.addLast(ev)
                if (cache.size > maxInMemory) cache.removeFirst()
            }
        }
    }

    override suspend fun load(): List<ClusterStreamEvent> {
        ensureLoaded()
        return mutex.withLock { cache.toList() }
    }

    override suspend fun readRange(fromSeq: Long, limit: Int): List<ClusterStreamEvent> {
        ensureLoaded()
        return mutex.withLock { cache.filter { it.seq >= fromSeq }.take(limit) }
    }

    override suspend fun pruneBefore(taskId: String, beforeTs: Long): Int {
        ensureLoaded()
        return mutex.withLock {
            val survivors = cache.filter { !(it.threadId == taskId && it.ts < beforeTs) }
            val removed = cache.size - survivors.size
            if (removed > 0) {
                val body = survivors.joinToString("\n", transform = { ClusterJson.encode(it) })
                atomicWrite(file, if (body.isEmpty()) "" else body + "\n")
                cache.clear()
                cache.addAll(survivors)
            }
            removed
        }
    }
}
