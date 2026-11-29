package com.apex.agent.core.cluster.model

/**
 * # 集群域错误（V3 终版 §6.1 错误契约）
 *
 * 错误是数据不是异常优先：跨进程/跨重启对象必须可序列化。
 * [ClusterException] 仅用于「必须中断当前协程」的编程错误路径。
 */
sealed interface ClusterError {
    val message: String

    data class BudgetExhausted(override val message: String, val taskId: ClusterTaskId) : ClusterError
    data class AuditWriteFailed(override val message: String, val taskId: ClusterTaskId) : ClusterError
    data class GrantDenied(override val message: String, val toolId: String) : ClusterError
    data class NonceRejected(override val message: String, val nonce: String) : ClusterError
    data class ProfileNotReady(override val message: String, val profileId: ModelProfileId) : ClusterError
    data class CapacityInsufficient(override val message: String) : ClusterError
    data class ContractOverlap(override val message: String, val conflicts: Map<String, Set<String>>) : ClusterError
    data class EvidenceBlocked(override val message: String, val missing: Set<EvidenceKind>) : ClusterError
    data class LeaseExpired(override val message: String, val leaseId: String) : ClusterError
    data class InvalidTransition(override val message: String) : ClusterError
    data class Upstream(override val message: String, val cause: FailureClass) : ClusterError
}

/** 仅编程错误（违反状态机/契约）才抛；业务失败一律走 sealed 返回值。 */
class ClusterException(val error: ClusterError) : RuntimeException(error.message)
