package com.apex.agent.core.cluster.bus

import com.apex.agent.core.cluster.model.CorrelationId
import com.apex.agent.core.cluster.model.Envelope
import com.apex.agent.core.cluster.model.EnvelopeKind
import kotlinx.coroutines.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * # 信箱（V3 终版 §9.1）
 *
 * [Envelope] 走 `Channel(capacity = 256)`，满时背压（挂起 producer 或 trySend 失败，
 * 由调用方显示「信箱满 · 等待」），绝不丢消息。
 * ACK 与处理在同一事务：未 ACK 信封在恢复时重投。
 */
interface ClusterMailbox {
    /** 投递：满时挂起（背压）。`to == null` 为广播。 */
    suspend fun send(envelope: Envelope)

    /** 非挂起尝试：满时返回 false。 */
    fun trySend(envelope: Envelope): Boolean

    /** 订阅某 slot 的信件（含广播与自身为收件人的）。 */
    fun receive(slotId: String): Flow<Envelope>

    /** ACK：与业务处理同事务调用；未 ACK 信封在恢复时重投。 */
    suspend fun ack(envelopeId: String)

    /** 未 ACK 信封 ID 快照（恢复用）。 */
    suspend fun pendingIds(): List<String>
}

class ChannelClusterMailbox(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val onPersist: suspend (Envelope) -> Unit = {},
) : ClusterMailbox {

    private val channel = Channel<Envelope>(
        capacity = capacity,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    private val pendingAck = LinkedHashSet<String>()
    private val mutex = Mutex()

    override suspend fun send(envelope: Envelope) {
        onPersist(envelope)
        mutex.withLock { pendingAck.add(envelope.id) }
        channel.send(envelope)
    }

    override fun trySend(envelope: Envelope): Boolean = channel.trySend(envelope).isSuccess

    override fun receive(slotId: String): Flow<Envelope> =
        channel.receiveAsFlow().filter { it.to == null || it.to?.v == slotId }

    override suspend fun ack(envelopeId: String) {
        mutex.withLock { pendingAck.remove(envelopeId) }
    }

    override suspend fun pendingIds(): List<String> = mutex.withLock { pendingAck.toList() }

    companion object {
        const val DEFAULT_CAPACITY = 256

        /** 信箱满时 producer 卡片小字用。 */
        const val OVERFLOW_TICKER = "信箱满 · 等待"

        fun emptyEnvelope(id: String): Envelope = Envelope(
            id = id, from = null, to = null, kind = EnvelopeKind.CANCEL, body = "",
            correlationId = CorrelationId(""), ttlMillis = 0, createdAt = 0,
        )
    }
}
