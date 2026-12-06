package com.arox.agent.core.engine.kernel

import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.contract.ToolCall as KernelToolCall
import com.arox.agent.core.mcode.grounding.InitialGroundSnapshot
import com.arox.agent.core.mcode.loop.BlobStore
import com.arox.agent.core.mcode.loop.InMemoryBlobStore

/**
 * 每 run 的宿主侧共享作用域（Spec 2.2 修订 §6 宿主接入清单的落地前提）。
 *
 * 内核的 [com.arox.agent.core.mcode.contract.ModelRequest] 是**引用布局**：`assembly_ref` 只是
 * assembly_id、`ground_snapshot_ref` 只是 snapshot_id、`data_envelopes` 只给 `blob://` 引用——
 * 内核刻意不把 Observation 拼成自由文本（A2-9 / M-04）。真正要把引用解析成模型消息的是宿主网关，
 * 而引用指向的对象正是宿主另外几个端口**自己生产**的：装配由 `AssemblyRefresher` 产出、接地快照由
 * `GroundingPort` 产出、回执由 `ToolDispatcher` 产出、用户输入由宿主自己装进 `KernelRequest`。
 * 本对象就是这些端口之间唯一允许的旁路：端口被内核**单协程顺序调用**，所以在端口调用里同步登记、
 * 在网关里读取不存在竞态；不依赖 `KernelEvent` 流的收集时序。
 *
 * 不越权：作用域不持有工具句柄、不读时钟、不探测权限；只保存内核已经产出过的对象与渲染所需的文本。
 * 一个 run 一个实例；不跨 run 复用（续跑经 ResumeBundle 重建，M-22）。
 */
class KernelRunScope(
    /** 大 payload 存储；网关解析 `data_envelopes`、派发端口写入 `output_ref` 都走它。 */
    val blob: BlobStore = InMemoryBlobStore(),
) {
    /** 用户可信输入（Spec 01 §1）：只含文本，不含能力声明。宿主在构造 KernelRequest 时登记。 */
    @Volatile
    var query: String = ""

    /** 宿主附加的系统上下文（等价 `ApexAgentEngine.additionalSystemContext` 的注入点，R8）。 */
    @Volatile
    var systemContext: String = ""

    /** 工具 id → 展示描述（描述不进 definition_hash 与控制流，B5；只给网关渲染提示词）。 */
    private val descriptions = HashMap<String, String>()
    private val assemblies = LinkedHashMap<String, AssemblyPlan>()
    private val groundSummaries = HashMap<String, String>()
    private val turns = mutableListOf<ScopeTurn>()

    @Volatile
    var assembly: AssemblyPlan? = null
        private set

    @Volatile
    var ground: InitialGroundSnapshot? = null
        private set

    /** 装配端口登记一份新装配（同时成为「当前装配」）。 */
    @Synchronized
    fun registerAssembly(plan: AssemblyPlan, toolDescriptions: Map<String, String>) {
        assemblies[plan.assemblyId] = plan
        assembly = plan
        descriptions.putAll(toolDescriptions)
    }

    /** 按 `assembly_ref` 解析装配；找不到（引用早于本作用域）返回 null，网关不得编造。 */
    @Synchronized
    fun assembly(ref: String): AssemblyPlan? = assemblies[ref]

    @Synchronized
    fun descriptionOf(toolId: String): String? = descriptions[toolId]

    /** 接地端口登记快照与其可读摘要（快照本体只有引用字段，摘要是网关渲染接地的唯一文本来源）。 */
    @Synchronized
    fun registerGround(snapshot: InitialGroundSnapshot, summary: String) {
        ground = snapshot
        groundSummaries[snapshot.snapshotId] = summary
    }

    /** 按 `ground_snapshot_ref` 解析接地摘要；`"none"` 或未知引用返回 null（内核语义：GROUND_STALE，不让模型想象设备）。 */
    @Synchronized
    fun groundSummary(ref: String): String? = groundSummaries[ref]

    /** 网关在一次模型调用结束后登记助手回合（已装配的工具调用按 index 排序）。 */
    @Synchronized
    fun recordAssistantCall(callId: String, content: String, toolCalls: List<KernelToolCall>) {
        turns += ScopeTurn(callId, content, toolCalls.sortedBy { it.index }, mutableListOf())
    }

    /**
     * 派发端口登记一条回执，挂到**最近一个带工具调用的助手回合**上（模型以 plan_delta 调用提交计划，
     * 回执作为该调用的 tool result 回到下一轮消息）。没有任何待挂回合时丢弃——内核不会在没有计划的情况下派发，
     * 丢弃只可能发生在重放/测试夹具里，不应伪造一个助手回合。
     */
    @Synchronized
    fun recordObservation(receiptId: String, tool: String, ok: Boolean, exitCode: Int?, errorKind: String?, excerpt: String) {
        val target = turns.lastOrNull { it.toolCalls.isNotEmpty() } ?: return
        target.observations += ScopeObservation(receiptId, tool, ok, exitCode, errorKind, excerpt)
    }

    /** 转写快照（不可变视图）：网关据此重建消息列表。 */
    @Synchronized
    fun transcript(): List<ScopeTurnSnapshot> = turns.map { it.snapshot() }
}

/** 一个助手回合及其后到达的回执（内部可变，对外只暴露 [ScopeTurnSnapshot]）。 */
internal class ScopeTurn(
    val callId: String,
    val content: String,
    val toolCalls: List<KernelToolCall>,
    val observations: MutableList<ScopeObservation>,
) {
    fun snapshot() = ScopeTurnSnapshot(callId, content, toolCalls.toList(), observations.toList())
}

data class ScopeTurnSnapshot(
    val callId: String,
    val content: String,
    val toolCalls: List<KernelToolCall>,
    val observations: List<ScopeObservation>,
)

/** 回执在转写里的形态：只有摘要文本，全量输出在 blob（`output_ref`）。 */
data class ScopeObservation(
    val receiptId: String,
    val tool: String,
    val ok: Boolean,
    val exitCode: Int?,
    val errorKind: String?,
    val excerpt: String,
)
