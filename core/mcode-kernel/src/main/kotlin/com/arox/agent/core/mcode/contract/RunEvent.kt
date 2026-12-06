package com.arox.agent.core.mcode.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * RunEvent / RunLifecycle（卷02 A2-13）。
 *
 * 外部世界（AIDL 控制面 / 用户）对 run 的一切干预都是事件：取消、改指令、插队、暂停、恢复、
 * 接管、锁屏、进程死亡、低内存。事件 append-only，带版本号，新者胜；内核每个 await 点都要处理。
 * 内核只发事件不做解释（ADR-60）：文案与 UI 是产品层的事。
 */
@Serializable
enum class RunEventType {
    CANCEL,
    EDIT_INTENT,
    INSERT_TASK,
    PAUSE,
    RESUME,
    TAKEOVER,
    LOCK,
    PROCESS_DEATH,
    LOW_MEMORY,
}

@Serializable
data class RunEvent(
    @SerialName("event_id") val eventId: String,
    @SerialName("run_id") val runId: String,
    val seq: Long,
    val type: RunEventType,
    val version: Int,
    @SerialName("reason_code") val reasonCode: String,
    @SerialName("at_step") val atStep: Int,
    @SerialName("payload_ref") val payloadRef: String? = null,
    val supersedes: List<String> = emptyList(),
    @SerialName("consent_impacting") val consentImpacting: Boolean = false,
    @SerialName("recorded_at") val recordedAt: String? = null,
    /** 事件内容走引用（payload_ref）或结构化负载，不拼自由文本。 */
    val payload: JsonObject? = null,
) {
    init {
        require(seq >= 0) { "seq must be >= 0" }
        require(version >= 1) { "version must be >= 1" }
        require(atStep >= 0) { "at_step must be >= 0" }
    }
}

/**
 * run 的生命周期状态机（ADR-55：与 TaskStatusMachine 一一映射）。
 * 不存在「内核在跑、UI 显示已取消」：两个状态机经 [toTaskStatusName] 对齐。
 */
enum class RunLifecycleState {
    CREATED,
    ACTIVE,
    SUSPENDED,
    INTERRUPTED,
    CANCELLED,
    COMPLETED,
    FAILED,
    KILLED,
    ;

    /** 恢复后可回到的「进行中」集合（判断是否允许续跑）。 */
    val resumable: Boolean
        get() = this == SUSPENDED || this == INTERRUPTED || this == KILLED

    /** ADR-55 一一映射：INCOMPLETE 对应 PAUSED 而非 FAILED（卷02 §13.4）。 */
    fun toTaskStatusName(): String = when (this) {
        CREATED -> "PENDING"
        ACTIVE -> "RUNNING"
        SUSPENDED -> "PAUSED"
        INTERRUPTED -> "WAITING_USER"
        CANCELLED -> "CANCELLED"
        COMPLETED -> "COMPLETED"
        FAILED -> "FAILED"
        KILLED -> "RECOVERING"
    }
}

/** 非法迁移异常（与 TaskStatusMachine 的 IllegalTaskTransitionException 同语义）。 */
class IllegalRunTransitionException(message: String) : IllegalStateException(message)

/**
 * RunLifecycle 的迁移表（显式、封闭）。事件语义：
 * - CANCEL：任何进行中状态 → CANCELLED（终态）；在途动作按 N-09 处置。
 * - EDIT_INTENT / INSERT_TASK：只允许抢占（当前 run → SUSPENDED + 检查点），绝不允许两个并行 run。
 * - PAUSE / LOCK / LOW_MEMORY → SUSPENDED；RESUME 只从 SUSPENDED / INTERRUPTED 回 ACTIVE。
 * - PROCESS_DEATH → KILLED；KILLED 经用户确认（ResumeBundle）才能回 ACTIVE。
 * - TAKEOVER → INTERRUPTED（等待用户）。
 */
object RunLifecycle {

    private val transitions: Map<RunLifecycleState, Set<RunLifecycleState>> = mapOf(
        RunLifecycleState.CREATED to setOf(RunLifecycleState.ACTIVE, RunLifecycleState.CANCELLED, RunLifecycleState.KILLED),
        RunLifecycleState.ACTIVE to setOf(
            RunLifecycleState.SUSPENDED, RunLifecycleState.INTERRUPTED, RunLifecycleState.CANCELLED,
            RunLifecycleState.COMPLETED, RunLifecycleState.FAILED, RunLifecycleState.KILLED,
        ),
        RunLifecycleState.SUSPENDED to setOf(
            RunLifecycleState.ACTIVE, RunLifecycleState.INTERRUPTED, RunLifecycleState.CANCELLED,
            RunLifecycleState.COMPLETED, RunLifecycleState.KILLED,
        ),
        RunLifecycleState.INTERRUPTED to setOf(
            RunLifecycleState.ACTIVE, RunLifecycleState.SUSPENDED, RunLifecycleState.CANCELLED,
            RunLifecycleState.COMPLETED, RunLifecycleState.KILLED,
        ),
        RunLifecycleState.CANCELLED to emptySet(),
        RunLifecycleState.COMPLETED to emptySet(),
        RunLifecycleState.FAILED to emptySet(),
        RunLifecycleState.KILLED to setOf(RunLifecycleState.ACTIVE, RunLifecycleState.CANCELLED),
    )

    fun canTransition(from: RunLifecycleState, to: RunLifecycleState): Boolean =
        to in transitions.getValue(from)

    fun transition(from: RunLifecycleState, to: RunLifecycleState): RunLifecycleState {
        if (!canTransition(from, to)) {
            throw IllegalRunTransitionException("illegal run lifecycle transition $from -> $to")
        }
        return to
    }

    /** 事件驱动的默认迁移（不含终态判定产生的 COMPLETED / FAILED）。 */
    fun onEvent(state: RunLifecycleState, type: RunEventType): RunLifecycleState? = when (type) {
        RunEventType.CANCEL -> if (state == RunLifecycleState.CANCELLED) null else RunLifecycleState.CANCELLED
        RunEventType.PAUSE, RunEventType.LOCK, RunEventType.LOW_MEMORY ->
            if (canTransition(state, RunLifecycleState.SUSPENDED)) RunLifecycleState.SUSPENDED else null
        RunEventType.RESUME -> if (state.resumable) RunLifecycleState.ACTIVE else null
        RunEventType.TAKEOVER -> if (canTransition(state, RunLifecycleState.INTERRUPTED)) RunLifecycleState.INTERRUPTED else null
        RunEventType.PROCESS_DEATH -> if (canTransition(state, RunLifecycleState.KILLED)) RunLifecycleState.KILLED else null
        RunEventType.EDIT_INTENT, RunEventType.INSERT_TASK ->
            if (canTransition(state, RunLifecycleState.SUSPENDED)) RunLifecycleState.SUSPENDED else null
    }
}

/**
 * append-only 的 RunEvent 日志。环形缓冲（N-11，默认 512 KiB）只约束**内存驻留**：
 * 超限时从内存淘汰最旧记录并计数，宿主必须在 [append] 返回后持久化（淘汰不代表删除）。
 * 同一 run 的事件 seq 单调递增；版本号由事件来源携带，旧 [RunEvent.version] 的事件被新事件取代。
 */
class RunEventLog(private val ringBytesLimit: Long = 512L * 1024L) {
    private val events = ArrayDeque<RunEvent>()
    private var ringBytes = 0L
    private var seqCounter = 0L
    private var appendedTotal = 0L

    /** 自上次 [markFlushed] 以来是否有新事件需要宿主落盘。 */
    @Volatile
    var dirty: Boolean = false
        private set

    /** 被环形缓冲淘汰的记录数（观测项）。 */
    val evictedCount: Long get() = appendedTotal - events.size

    fun nextSeq(): Long = ++seqCounter

    fun append(event: RunEvent): RunEvent {
        require(event.runId.isNotBlank()) { "run_id must not be blank" }
        events.addLast(event)
        appendedTotal += 1
        ringBytes += estimatedBytes(event)
        while (ringBytes > ringBytesLimit && events.size > 1) {
            val evicted = events.removeFirst()
            ringBytes -= estimatedBytes(evicted)
        }
        dirty = true
        return event
    }

    fun snapshot(): List<RunEvent> = events.toList()

    /** 当前生效的事件（按 version 取最大；同版本取 seq 更大者）。 */
    fun effective(): RunEvent? = events.maxByOrNull { it.version * 1_000_000L + it.seq }

    fun markFlushed() {
        dirty = false
    }

    fun estimatedRingBytes(): Long = ringBytes

    private fun estimatedBytes(event: RunEvent): Long =
        event.eventId.length + event.reasonCode.length + (event.payloadRef?.length ?: 0) + 96L
}
