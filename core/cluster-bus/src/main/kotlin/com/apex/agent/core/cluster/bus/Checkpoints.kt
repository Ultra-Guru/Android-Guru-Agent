package com.apex.agent.core.cluster.bus

import com.apex.agent.core.cluster.model.Checkpoint
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * # 检查点存储（V3 终版 §8.5）
 *
 * 每相出口 / 每 artifact 提交 / 每 30s 三时机写；杀进程重启后从最近稳定检查点续跑，
 * `SubTask` 终态为 COMPLETED 的不重跑。
 */
interface CheckpointStore {
    suspend fun save(checkpoint: Checkpoint)

    /** 最近稳定检查点（续跑起点）。 */
    suspend fun latest(taskId: String): Checkpoint?

    suspend fun list(taskId: String): List<Checkpoint>
}

class InMemoryCheckpointStore : CheckpointStore {
    private val byTask = LinkedHashMap<String, MutableList<Checkpoint>>()
    private val mutex = Mutex()

    override suspend fun save(checkpoint: Checkpoint) = mutex.withLock {
        byTask.getOrPut(checkpoint.taskId.v) { mutableListOf() }.add(checkpoint)
        Unit
    }

    override suspend fun latest(taskId: String): Checkpoint? = mutex.withLock {
        byTask[taskId]?.maxByOrNull { it.createdAt }
    }

    override suspend fun list(taskId: String): List<Checkpoint> = mutex.withLock {
        byTask[taskId]?.toList() ?: emptyList()
    }
}

// ── 共享 IO 工具 ───────────────────────────────────────────────────────────

/** JSON 编解码：忽略未知键（向前兼容），显式默认值。 */
object ClusterJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    inline fun <reified T> encode(value: T): String = json.encodeToString(value)

    inline fun <reified T> decode(raw: String): T = json.decodeFromString(raw)
}

/** sha256 十六进制摘要。 */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** 文件原子写：tmp + renameTo，rename 失败直写目标兜底（仓内 IO 纪律）。 */
fun atomicWrite(file: File, content: ByteArray) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.writeBytes(content)
    if (!tmp.renameTo(file)) {
        file.writeBytes(content)
        tmp.delete()
    }
}

/** 文件原子写（字符串便捷入口）。 */
fun atomicWrite(file: File, content: String) = atomicWrite(file, content.toByteArray(Charsets.UTF_8))

/** 快照信封：schemaVersion 与业务负载分离，读取时按版本升级。 */
@Serializable
data class StoreEnvelope<T>(
    val schemaVersion: Int,
    val payload: T,
)

/** 集群库 schema 版本（对齐方案表 12：cluster.db schemaVersion 2）。 */
object ClusterSchema {
    const val VERSION: Int = 2

    /** v1 → v2 包装：补 cognition_policy_id / pinned_tab / visibility 语义字段。 */
    fun upgradeEnvelope(version: Int): Int = VERSION.coerceAtLeast(version)
}
