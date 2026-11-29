package com.apex.agent.core.cluster.model

import kotlinx.serialization.Serializable
import java.security.SecureRandom
import java.util.UUID

/**
 * # 集群域标识（V3 终版 §6.1）
 *
 * 全部为值类：类型安全、零分配语义与 [String] 一致，序列化按底层字符串进行。
 * 标识只承载引用语义，绝不内嵌凭据（方案 §1.3 术语表：`AgentSlot` 只持引用）。
 */

@Serializable
@JvmInline
value class ClusterTaskId(val v: String) {
    override fun toString(): String = v
}

@Serializable
@JvmInline
value class SubTaskId(val v: String) {
    override fun toString(): String = v
}

@Serializable
@JvmInline
value class AgentSlotId(val v: String) {
    override fun toString(): String = v
}

@Serializable
@JvmInline
value class ModelProfileId(val v: String) {
    override fun toString(): String = v
}

@Serializable
@JvmInline
value class ToolGrantId(val v: String) {
    override fun toString(): String = v
}

@Serializable
@JvmInline
value class BudgetId(val v: String) {
    override fun toString(): String = v
}

@Serializable
@JvmInline
value class CorrelationId(val v: String) {
    override fun toString(): String = v
}

@Serializable
@JvmInline
value class PolicyVersion(val v: String) {
    override fun toString(): String = v
}

@Serializable
@JvmInline
value class ArtifactId(val v: String) {
    override fun toString(): String = v
}

/** 集群域 ID 生成器。随机源为 [SecureRandom]，格式可读且前缀可检索。 */
object ClusterIds {
    private val random = SecureRandom()

    fun newTaskId(): ClusterTaskId = ClusterTaskId("ctask-" + shortRandom())
    fun newSubTaskId(): SubTaskId = SubTaskId("sub-" + shortRandom())
    fun newSlotId(roleId: String): AgentSlotId = AgentSlotId("$roleId-" + shortRandom(6))
    fun newCorrelationId(): CorrelationId = CorrelationId("corr-" + shortRandom())
    fun newGrantId(): ToolGrantId = ToolGrantId("grant-" + shortRandom())
    fun newBudgetId(): BudgetId = BudgetId("wallet-" + shortRandom())
    fun newArtifactId(): ArtifactId = ArtifactId("art-" + shortRandom())
    fun newNonce(): String = UUID.randomUUID().toString().replace("-", "") + shortRandom(8)

    private fun shortRandom(chars: Int = 12): String {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyz"
        val sb = StringBuilder(chars)
        repeat(chars) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
        return sb.toString()
    }
}
