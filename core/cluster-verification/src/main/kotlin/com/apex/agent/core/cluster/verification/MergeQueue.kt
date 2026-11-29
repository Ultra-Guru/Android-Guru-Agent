package com.apex.agent.core.cluster.verification

import com.apex.agent.core.cluster.model.ArtifactId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * # 串行合并队列（V3 终版 §14.3 / §8.6）
 *
 * 默认 SERIALIZED：逐个 `git merge --ff-only` 或三方补丁；失败保留冲突产物交 Arbiter。
 * 队列保证同一 task 的合并动作全局串行（跨 slot 也串行），冲突绝不静默丢弃。
 */
interface MergeQueue {
    /** 入队并执行合并；[merger] 返回 null 表示无冲突成功，否则返回冲突描述。 */
    suspend fun enqueue(
        taskId: String,
        artifactId: ArtifactId,
        merger: suspend () -> String?,
    ): MergeOutcome

    /** 当前队列长度（观测用）。 */
    suspend fun depth(taskId: String): Int
}

sealed interface MergeOutcome {
    data class Merged(val artifactId: ArtifactId, val position: Int) : MergeOutcome
    data class Conflict(
        val artifactId: ArtifactId,
        val position: Int,
        val description: String,
        val preservedAt: String,
    ) : MergeOutcome
}

class SerialMergeQueue(
    private val strategy: MergeStrategy = MergeStrategy.SERIALIZED,
    private val conflictDir: String,
    private val clock: () -> Long = System::currentTimeMillis,
) : MergeQueue {

    private val mutex = Mutex()
    private val depths = LinkedHashMap<String, Int>()

    override suspend fun enqueue(
        taskId: String,
        artifactId: ArtifactId,
        merger: suspend () -> String?,
    ): MergeOutcome = mutex.withLock {
        val position = (depths[taskId] ?: 0) + 1
        depths[taskId] = position
        try {
            val conflict = merger()
            if (conflict == null) {
                MergeOutcome.Merged(artifactId, position)
            } else {
                MergeOutcome.Conflict(
                    artifactId = artifactId,
                    position = position,
                    description = conflict,
                    preservedAt = "$conflictDir/$taskId/${artifactId.v}-${clock()}",
                )
            }
        } finally {
            depths[taskId] = (depths[taskId] ?: 1) - 1
        }
    }

    override suspend fun depth(taskId: String): Int = mutex.withLock { depths[taskId] ?: 0 }
}
