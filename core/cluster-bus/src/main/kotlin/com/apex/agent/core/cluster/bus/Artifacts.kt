package com.apex.agent.core.cluster.bus

import com.apex.agent.core.cluster.model.Artifact
import com.apex.agent.core.cluster.model.ArtifactId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * # 产物存储（V3 终版 §9.2）
 *
 * Artifact 不可变、版本递增、sha256 校验；消费者按 version 显式绑定，旧版本保留可回溯。
 */
interface ArtifactStore {
    /** 提交新版本：同 artifactId 版本必须严格递增；sha256 必须匹配内容。 */
    suspend fun submit(artifact: Artifact, contentBytes: ByteArray): SubmitResult

    suspend fun get(artifactId: ArtifactId, version: Int? = null): StoredArtifact?

    suspend fun list(taskId: String): List<StoredArtifact>

    /** 校验内容哈希与登记一致。 */
    fun verifyIntegrity(stored: StoredArtifact, contentBytes: ByteArray): Boolean
}

sealed interface SubmitResult {
    data class Accepted(val artifact: Artifact) : SubmitResult
    data class Rejected(val reason: String) : SubmitResult
    data class HashMismatch(val expected: String, val actual: String) : SubmitResult
}

data class StoredArtifact(
    val artifact: Artifact,
    val content: ByteArray,
)

/** 内存产物库（纯 JVM 可测）。 */
class InMemoryArtifactStore : ArtifactStore {
    private val byId = LinkedHashMap<String, MutableMap<Int, StoredArtifact>>()
    private val mutex = Mutex()

    private fun key(id: ArtifactId) = id.v

    override suspend fun submit(artifact: Artifact, contentBytes: ByteArray): SubmitResult = mutex.withLock {
        val versions = byId.getOrPut(key(artifact.id)) { LinkedHashMap() }
        val latestVersion = versions.keys.maxOrNull() ?: 0
        if (artifact.version != latestVersion + 1) {
            return SubmitResult.Rejected(
                "artifact ${artifact.id} version must be ${latestVersion + 1}, got ${artifact.version}",
            )
        }
        val actual = sha256Hex(contentBytes)
        if (!constantTimeEquals(artifact.sha256, actual)) {
            return SubmitResult.HashMismatch(expected = artifact.sha256, actual = actual)
        }
        versions[artifact.version] = StoredArtifact(artifact, contentBytes)
        SubmitResult.Accepted(artifact)
    }

    override suspend fun get(artifactId: ArtifactId, version: Int?): StoredArtifact? = mutex.withLock {
        val versions = byId[key(artifactId)] ?: return@withLock null
        versions[version ?: (versions.keys.maxOrNull() ?: return@withLock null)]
    }

    override suspend fun list(taskId: String): List<StoredArtifact> = mutex.withLock {
        byId.values.mapNotNull { versions -> versions[versions.keys.maxOrNull()] }
            .filter { it.artifact.taskId.v == taskId }
    }

    override fun verifyIntegrity(stored: StoredArtifact, contentBytes: ByteArray): Boolean =
        constantTimeEquals(stored.artifact.sha256, sha256Hex(contentBytes))
}

/** 常时字节比较（对齐 McpHostServer.authorized 的 MessageDigest.isEqual 纪律）。 */
fun constantTimeEquals(a: String, b: String): Boolean =
    java.security.MessageDigest.isEqual(
        a.toByteArray(Charsets.UTF_8),
        b.toByteArray(Charsets.UTF_8),
    )
