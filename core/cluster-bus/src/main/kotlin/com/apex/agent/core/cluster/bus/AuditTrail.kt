package com.apex.agent.core.cluster.bus

import com.apex.agent.core.cluster.model.AuditEvent
import com.apex.agent.core.cluster.model.ClusterError
import com.apex.agent.core.cluster.model.CorrelationId
import com.apex.agent.core.cluster.model.PolicyVersion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * # 审计轨道（V3 终版 §16）
 *
 * 硬要求：「任何一次委派都能回答：谁、在哪个相位、依据什么策略、拿了多少上下文、
 * 授予了什么、花了多少、谁验的、证据在哪」。
 *
 * 写审计失败不降级为「先执行后补记」，直接 [ClusterError.AuditWriteFailed]
 * （BLOCKED_AUDIT）停该子任务；nonce 一次性，重放即拒。
 */
interface AuditTrail {
    /** 追加审计。失败抛 [ClusterError.AuditWriteFailed]（fail-closed）。 */
    suspend fun record(event: AuditEvent): AuditRecordResult

    /** 一次性 nonce 校验：未用、未过期才通过；通过即标记已用。 */
    suspend fun consumeNonce(nonce: String, expiresAt: Long, now: Long): NonceVerdict

    suspend fun query(correlationId: CorrelationId?, limit: Int): List<AuditEvent>

    val lastSeq: Long
}

sealed interface AuditRecordResult {
    data class Recorded(val seq: Long) : AuditRecordResult
    data class Blocked(val error: ClusterError.AuditWriteFailed) : AuditRecordResult
}

sealed interface NonceVerdict {
    data object Accepted : NonceVerdict
    data object Reused : NonceVerdict
    data object Expired : NonceVerdict
}

/**
 * 审计写失败即阻塞（BLOCKED_AUDIT）。[writeFailure] 注入用于测试
 * 「审计缺失禁止静默完成」的门禁用例。
 */
class AppendOnlyAuditTrail(
    private val sink: AuditSink,
    private val clock: () -> Long = System::currentTimeMillis,
    private val writeFailure: (() -> Boolean)? = null,
) : AuditTrail {

    private val mutex = Mutex()
    private val usedNonces = LinkedHashSet<String>()
    private var seqCounter = 0L
    private val buffer = ArrayDeque<AuditEvent>()

    override suspend fun record(event: AuditEvent): AuditRecordResult = mutex.withLock {
        if (writeFailure?.invoke() == true) {
            return AuditRecordResult.Blocked(
                ClusterError.AuditWriteFailed("audit sink write failed; task blocked", event.taskId),
            )
        }
        val stamped = event.copy(seq = ++seqCounter, at = event.at.takeIf { it > 0 } ?: clock())
        val ok = sink.append(stamped)
        if (!ok) {
            return AuditRecordResult.Blocked(
                ClusterError.AuditWriteFailed("audit sink rejected event; task blocked", event.taskId),
            )
        }
        buffer.addLast(stamped)
        if (buffer.size > MAX_BUFFER) buffer.removeFirst()
        AuditRecordResult.Recorded(stamped.seq)
    }

    override suspend fun consumeNonce(nonce: String, expiresAt: Long, now: Long): NonceVerdict =
        mutex.withLock {
            if (now >= expiresAt) return@withLock NonceVerdict.Expired
            if (!usedNonces.add(nonce)) return@withLock NonceVerdict.Reused
            NonceVerdict.Accepted
        }

    override suspend fun query(correlationId: CorrelationId?, limit: Int): List<AuditEvent> =
        mutex.withLock {
            buffer.filter { correlationId == null || it.correlationId == correlationId }.takeLast(limit)
        }

    override val lastSeq: Long get() = seqCounter

    companion object {
        private const val MAX_BUFFER = 10_000

        /** 每次委派审计字段（§16）：slot/policy/fork/contract/grant/wallet/worktree/idempotency。 */
        fun delegationEvent(
            taskId: com.apex.agent.core.cluster.model.ClusterTaskId,
            correlationId: CorrelationId,
            slotId: com.apex.agent.core.cluster.model.AgentSlotId,
            policyVersion: PolicyVersion,
            argsDigest: String,
            decision: String,
            nonce: String?,
        ) = AuditEvent(
            seq = 0,
            correlationId = correlationId,
            taskId = taskId,
            slotId = slotId,
            action = "delegation",
            argsDigest = argsDigest,
            decision = decision,
            nonce = nonce,
            policyVersion = policyVersion,
            at = 0,
        )
    }
}

/** 审计落地端口：返回 false 表示写失败（调用方 BLOCKED_AUDIT）。 */
interface AuditSink {
    suspend fun append(event: AuditEvent): Boolean
}

/** JSONL 文件审计落地：追加写 + 原子轮转。 */
class JsonlAuditSink(private val file: File) : AuditSink {
    override suspend fun append(event: AuditEvent): Boolean = try {
        file.parentFile?.mkdirs()
        file.appendText(ClusterJson.encode(event) + "\n")
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: java.io.IOException) {
        false
    }
}
