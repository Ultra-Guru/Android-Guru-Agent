package com.arox.agent.core.mcode.loop

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.align.ConsentBook
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.CapabilityRegistry
import com.arox.agent.core.mcode.assembly.CapabilitySnapshot
import com.arox.agent.core.mcode.context.CognitiveContext
import com.arox.agent.core.mcode.contract.Action
import com.arox.agent.core.mcode.contract.ActionBatch
import com.arox.agent.core.mcode.contract.ModelCallRecord
import com.arox.agent.core.mcode.contract.ModelRequest
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.contract.PlanDelta
import com.arox.agent.core.mcode.contract.ResumeBundle
import com.arox.agent.core.mcode.contract.RunBudgetUsage
import com.arox.agent.core.mcode.contract.RunEvent
import com.arox.agent.core.mcode.contract.RunEventType
import com.arox.agent.core.mcode.contract.RunLifecycleState
import com.arox.agent.core.mcode.contract.TraceEvent
import com.arox.agent.core.mcode.grounding.GoalDelta
import com.arox.agent.core.mcode.grounding.InitialGroundSnapshot
import com.arox.agent.core.mcode.grounding.StateBelief
import com.arox.agent.core.mcode.grounding.StateGraph
import com.arox.agent.core.mcode.journal.TaskJournal
import com.arox.agent.core.mcode.journal.ExecutorIdentity
import com.arox.agent.core.mcode.memory.MemoryPort
import com.arox.agent.core.mcode.plan.ValidatorDecision
import com.arox.agent.core.mcode.verdict.TerminalSpec
import com.arox.agent.core.mcode.verdict.TerminalVerdict
import com.arox.agent.core.mcode.verdict.ValidatorRegistry
import com.arox.agent.core.mcode.verdict.VerdictJudge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject

/**
 * 内核协议 v2（Spec 2.2 修订 A1：补齐黑盒接口装不下交互式 Agent 的四个缺口）。
 *
 * Spec 2.1 的 §4.6 只有「query + assembly + terminal_spec + context → actions + verdict + trace」的批处理
 * 形态。真实内核必须「边想边做边问」，所以 v2 在**不推翻黑盒边界**的前提下补齐：
 *
 * 1. **流式 / 增量事件**：`run()` 返回 [KernelEvent] 流，动作在派发前就经 [KernelEvent.ActionsEmitted] 发出，
 *    每条 Observation、每次接地、每次预算变化都是一等事件（ADR-60：内核发事件、产品做解释）。
 * 2. **取消 / 中断**：[KernelControl.cancel] 在每个 await 点生效；CANCEL 后至多再跑 1 个原子动作（N-09），
 *    未派发动作不产生任何副作用。
 * 3. **澄清请求（AskUser）**：[KernelEvent.ClarificationRequested] + [KernelControl.submitClarification]，
 *    澄清轮次 ≤ N-10，超限转 NEEDS_CLARIFICATION 终态；策略可配 TERMINAL（只发终态）或 INTERACTIVE。
 * 4. **终态三级**：内核自评 → 命名验证器 → GoalVerifier，冲突以验证器为准（[VerdictJudge.adjudicate]）。
 *
 * 预算与中断的宿主服务接口见 [KernelPorts]（ModelGateway / ToolDispatcher / AssemblyRefresher /
 * GroundingPort / GoalVerifierPort）：内核不持工具句柄、不探测权限、不读系统时间
 * （时钟与 id 全部注入，保证重放确定性）。
 */

// ── 宿主端口 ───────────────────────────────────────────────────────────────────

/** 模型网关：一次调用一条 [ModelCallRecord]；流式块为 provider 原文，字段名经 AdapterProfile 映射。 */
interface ModelGateway {
    val provider: String

    /** 发起一次流式调用；每个元素是 provider 原始 chunk（SSE 事件 JSON）。 */
    fun stream(request: ModelRequest): Flow<JsonObject>
}

/** 工具派发端口：经聚合层下发批次；执行器 FSM 串行执行；回执顺序与动作一致。内核不持工具句柄。 */
interface ToolDispatcher {
    suspend fun dispatch(batch: ActionBatch, snapshot: CapabilitySnapshot): List<Observation>
}

enum class RefreshHint { LOOP_TOP, CAPABILITY_EVENT, LEDGER_DIRTY }

/** 循环顶刷新装配（Q06）：整表原子重装配，旧 assembly_id 标 stale。 */
interface AssemblyRefresher {
    suspend fun refresh(current: AssemblyPlan?, hint: RefreshHint): AssemblyPlan
}

/** 接地真源端口：只读能力经聚合层装配；取不到即 GROUND_STALE，不伪造状态。 */
interface GroundingPort {
    suspend fun captureSnapshot(runId: String, assembly: AssemblyPlan): InitialGroundSnapshot?
}

/** 宿主可选的 GoalVerifier（三级终态的第三级）。返回 null 表示无法判定。 */
fun interface GoalVerifierPort {
    suspend fun verify(spec: TerminalSpec, belief: StateBelief, traceRef: String): VerdictJudge.GoalVerifierOutcome?
}

/** 大 payload 存储（LLM 原文 / 前像 / 截图引用）；只存引用不内联。 */
interface BlobStore {
    suspend fun put(ref: String, bytes: ByteArray)
    suspend fun get(ref: String): ByteArray?
}

class InMemoryBlobStore : BlobStore {
    private val blobs = HashMap<String, ByteArray>()
    override suspend fun put(ref: String, bytes: ByteArray) {
        blobs[ref] = bytes
    }

    override suspend fun get(ref: String): ByteArray? = blobs[ref]
}

/** id 生成端口：注入以保证重放确定性（trace 不读随机数）。 */
fun interface KernelIds {
    fun newId(prefix: String): String
}

/** 端口集合（全部可替换）。 */
data class KernelPorts(
    val model: ModelGateway,
    val dispatcher: ToolDispatcher,
    val assemblies: AssemblyRefresher,
    val grounding: GroundingPort,
    val registry: ValidatorRegistry = ValidatorRegistry.defaults(),
    val goalVerifier: GoalVerifierPort? = null,
    val capabilities: CapabilityRegistry? = null,
    val journal: TaskJournal? = null,
    val memory: MemoryPort? = null,
    val blob: BlobStore = InMemoryBlobStore(),
    /** 已验证程序库（跨 run 资产，经市场制品生命周期维护）；内核只读取与重校验。 */
    val procedures: com.arox.agent.core.mcode.context.ProcedureLibrary = com.arox.agent.core.mcode.context.ProcedureLibrary(),
)

// ── 请求 / 设置 / 结果 ─────────────────────────────────────────────────────────

/** 用户可信输入（Spec 01 §1）：只含文本与引用，不含任何能力声明。 */
data class UserQuery(val text: String, val taskFamily: String? = null, val refs: List<String> = emptyList()) {
    init {
        require(text.isNotBlank()) { "query text must not be blank" }
    }
}

/** 澄清策略：TERMINAL 只发 NEEDS_CLARIFICATION 终态；INTERACTIVE 发事件并等待宿主回答（≤ N-10 轮）。 */
enum class ClarificationPolicy { TERMINAL, INTERACTIVE }

data class KernelSettings(
    val constants: RkConstants = RkConstants.DEFAULT,
    val clock: () -> Long,
    val ids: KernelIds,
    val executor: ExecutorIdentity,
    val stateGraph: StateGraph? = null,
    val clarificationPolicy: ClarificationPolicy = ClarificationPolicy.INTERACTIVE,
    val clarificationTimeoutMs: Long = 300_000L,
    /** 待拍板第 4 件默认值：快速路径默认开，S-07 每 5 步强制回完整推理。 */
    val fastPathEnabled: Boolean = true,
    val variant: String = "modern-exec",
    val deviceTier: String = "default",
)

data class KernelRequest(
    val query: UserQuery,
    val assembly: AssemblyPlan,
    val terminalSpec: TerminalSpec,
    val context: CognitiveContext? = null,
    val journalRef: String? = null,
    val resume: ResumeBundle? = null,
)

data class KernelRunResult(
    val runId: String,
    val actions: List<Action>,
    val terminalVerdict: TerminalVerdict,
    val trace: List<TraceEvent>,
    val budgetUsage: RunBudgetUsage,
    val lifecycle: RunLifecycleState,
    val modelCalls: Int,
    val sideEffectsCommitted: Int,
    val undispatchedActions: Int,
)

// ── 内核事件（v2 流式输出）─────────────────────────────────────────────────────

sealed interface KernelEvent {
    val step: Int

    data class Trace(val event: TraceEvent) : KernelEvent {
        override val step: Int get() = event.step
    }

    data class AssemblyRefreshed(val plan: AssemblyPlan, val staleAssemblyId: String?, override val step: Int) : KernelEvent

    data class Grounded(val belief: StateBelief, val delta: GoalDelta) : KernelEvent {
        override val step: Int get() = belief.step
    }

    data class ModelCalled(val record: ModelCallRecord, override val step: Int) : KernelEvent

    data class PlanAccepted(val delta: PlanDelta) : KernelEvent {
        override val step: Int get() = delta.step
    }

    data class PlanRejected(val decision: ValidatorDecision, val resampled: Boolean, override val step: Int) : KernelEvent

    /** 动作在派发前先发出（增量 / 流式语义），宿主可据此实时渲染。 */
    data class ActionsEmitted(val batch: ActionBatch) : KernelEvent {
        override val step: Int get() = batch.actions.firstOrNull()?.step ?: 0
    }

    data class ObservationReceived(val observation: Observation, override val step: Int) : KernelEvent

    data class ClarificationRequested(
        val requestId: String,
        val prompt: String,
        val options: List<String>,
        val round: Int,
        override val step: Int,
    ) : KernelEvent

    data class ClarificationAnswered(val requestId: String, val answer: ClarificationAnswer, override val step: Int) : KernelEvent

    data class BudgetUpdated(val usage: RunBudgetUsage, override val step: Int) : KernelEvent

    data class LifecycleChanged(val state: RunLifecycleState, val event: RunEventType?, override val step: Int) : KernelEvent

    data class VerdictReady(val verdict: TerminalVerdict, override val step: Int) : KernelEvent

    data class Completed(val result: KernelRunResult) : KernelEvent {
        override val step: Int get() = result.terminalVerdict.traceRange[1]
    }

    data class Cancelled(val reason: String, override val step: Int, val actionsAfterCancel: Int, val undispatched: Int) : KernelEvent

    data class Failed(val cause: Throwable, override val step: Int) : KernelEvent
}

data class ClarificationAnswer(
    val requestId: String,
    val text: String? = null,
    val skipped: Boolean = false,
    val option: String? = null,
) {
    val answered: Boolean get() = !skipped && (!text.isNullOrBlank() || !option.isNullOrBlank())
}

/**
 * 宿主 → 内核的控制面：取消、外部事件、澄清回答。线程安全；每个 run 一个实例。
 */
class KernelControl {
    private val cancelledFlag = MutableStateFlow(false)
    private val cancelReason = MutableStateFlow<String?>(null)
    private val pendingEvents = ArrayDeque<RunEvent>()
    private val clarifications = HashMap<String, CompletableDeferred<ClarificationAnswer>>()
    private val resumeCounter = MutableStateFlow(0)

    val cancelled: StateFlow<Boolean> get() = cancelledFlag
    val reason: StateFlow<String?> get() = cancelReason

    /** RESUME 事件计数：内核挂起后等待它超过自己记下的版本（确定性、可注入假钟）。 */
    val resumeVersion: StateFlow<Int> get() = resumeCounter

    fun cancel(reason: String = "USER_CANCELLED") {
        cancelReason.value = reason
        cancelledFlag.value = true
        synchronized(clarifications) {
            clarifications.values.forEach { it.complete(ClarificationAnswer(requestId = "", skipped = true)) }
            clarifications.clear()
        }
    }

    fun isCancelled(): Boolean = cancelledFlag.value

    /** 外部事件（AIDL 控制面）：EDIT_INTENT / INSERT_TASK / PAUSE / RESUME / TAKEOVER / LOCK / PROCESS_DEATH / LOW_MEMORY。 */
    fun submitEvent(event: RunEvent) {
        if (event.type == RunEventType.CANCEL) {
            cancel(event.reasonCode)
            return
        }
        if (event.type == RunEventType.RESUME) {
            resumeCounter.value = resumeCounter.value + 1
            return
        }
        synchronized(pendingEvents) { pendingEvents.addLast(event) }
    }

    fun submitClarification(answer: ClarificationAnswer) {
        val waiter = synchronized(clarifications) { clarifications.remove(answer.requestId) }
        waiter?.complete(answer)
    }

    internal fun drainEvents(): List<RunEvent> = synchronized(pendingEvents) {
        val drained = pendingEvents.toList()
        pendingEvents.clear()
        drained
    }

    /** 注册一次澄清等待；返回 deferred，由内核在超时时自行按 skipped 处理。 */
    internal fun registerClarification(requestId: String): CompletableDeferred<ClarificationAnswer> {
        val deferred = CompletableDeferred<ClarificationAnswer>()
        synchronized(clarifications) { clarifications[requestId] = deferred }
        return deferred
    }

    internal fun unregisterClarification(requestId: String) {
        synchronized(clarifications) { clarifications.remove(requestId) }
    }
}
