package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentConfig
import com.arox.agent.core.engine.ConnectedServicesProvider
import com.arox.agent.core.engine.EnvironmentInfoProvider
import com.arox.agent.core.engine.PrivilegeInfoProvider
import com.arox.agent.core.engine.goal.GoalSpec
import com.arox.agent.core.engine.goal.GoalVerifier
import com.arox.agent.core.llm.runtime.ModelRuntime
import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.assembly.CapabilityRegistry
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.grounding.StateBelief
import com.arox.agent.core.mcode.journal.ExecutorIdentity
import com.arox.agent.core.mcode.loop.BlobStore
import com.arox.agent.core.mcode.loop.GoalVerifierPort
import com.arox.agent.core.mcode.loop.InMemoryBlobStore
import com.arox.agent.core.mcode.loop.RefreshHint
import com.arox.agent.core.mcode.loop.KernelIds
import com.arox.agent.core.mcode.loop.KernelPorts
import com.arox.agent.core.mcode.loop.KernelRequest
import com.arox.agent.core.mcode.loop.KernelSettings
import com.arox.agent.core.mcode.loop.UserQuery
import com.arox.agent.core.mcode.stream.AdapterProfile
import com.arox.agent.core.mcode.verdict.RunBudgetSpec
import com.arox.agent.core.mcode.verdict.VerdictJudge
import com.arox.agent.core.mcode.verdict.TerminalSpec
import com.arox.agent.core.tools.ToolExecutor
import com.arox.agent.core.tools.ToolRegistry
import com.arox.agent.core.tools.catalog.ToolActivationStore
import kotlinx.coroutines.CancellationException

/**
 * 内核宿主装配（Spec 2.2 修订 §6 宿主接入清单）：把既有引擎的 ModelRuntime / ToolRegistry / ToolExecutor /
 * 环境探针接成一份可运行的 [KernelPorts]，并产出与之配套的 [KernelSettings]。
 *
 * 一个 [EngineKernelHost] 对应一个引擎实例（配置 + 注册表 + 执行器），每次 run 调 [newRun] 得到一份**独占**的
 * [KernelRunBundle]：作用域、网关、派发、装配、接地都是每 run 新建（内核状态不跨 run，M-22）；
 * 配置在构造时快照，热更新经 [withConfig] 重建宿主（装配端口读的是快照，不读引擎的 @Volatile）。
 *
 * 不做的事：不 fork 主循环（R8）、不改 AgentConfig、不决定何时启用内核（那是特性开关 / 运行器的事）。
 */
class EngineKernelHost(
    val config: AgentConfig,
    private val registry: ToolRegistry,
    private val executor: ToolExecutor,
    private val runtime: ModelRuntime,
    private val identity: ExecutorIdentity,
    private val activation: ToolActivationStore? = null,
    private val capabilities: CapabilityRegistry? = null,
    private val environment: EnvironmentInfoProvider? = null,
    private val privilege: PrivilegeInfoProvider? = null,
    private val connected: ConnectedServicesProvider? = null,
    private val goalVerifier: GoalVerifier? = null,
    private val channel: Channel = Channel.sideload,
    private val clock: () -> Long = System::currentTimeMillis,
    private val blobFactory: () -> BlobStore = { InMemoryBlobStore() },
    private val adapterProfile: AdapterProfile = AdapterProfile.openAiLike(),
    private val constants: RkConstants = RkConstants.DEFAULT,
    private val clarificationPolicy: KernelClarificationPolicy = KernelClarificationPolicy.INTERACTIVE,
    /** 澄清等待上限：运行器把它设得比引擎 UI 输入超时长一档，保证宿主先收场（内核随后收 skipped）。 */
    private val clarificationTimeoutMs: Long = 300_000L,
    private val degradationLevel: () -> Int = { 0 },
    private val serviceToolIds: () -> Set<String> = { emptySet() },
    /** 模型叙述出口（运行器把它映射成 UI 的正文 / 思考事件）。 */
    private val narrative: EngineNarrativeSink? = null,
) {
    private val ids: KernelIds = CounterIds(clock())

    /** 每次调用得到一套全新的 per-run 端口；它们共享同一个 [KernelRunScope]。 */
    fun newRun(): KernelRunBundle {
        val scope = KernelRunScope(blobFactory())
        val refresher = EngineAssemblyRefresher(
            config = config,
            registry = registry,
            activation = activation,
            scope = scope,
            capabilities = capabilities,
            channel = channel,
            protocolVersion = identity.protocolVersion,
            degradationLevel = degradationLevel,
            serviceToolIds = serviceToolIds,
            constants = constants,
        )
        val grounding = EngineGroundingPort(scope, ids, clock, constants.groundSnapshotTtlMs, environment, privilege, connected)
        val dispatcher = EngineToolDispatcher(executor, scope, clock)
        val gateway = EngineModelGateway(runtime, scope, profile = adapterProfile, narrative = narrative)
        val goal = goalVerifier?.let { EngineGoalVerifierPort(it, scope) }
        val ports = KernelPorts(
            model = gateway,
            dispatcher = dispatcher,
            assemblies = refresher,
            grounding = grounding,
            capabilities = capabilities,
            goalVerifier = goal,
            blob = scope.blob,
        )
        val settings = KernelSettings(
            constants = constants,
            clock = clock,
            ids = ids,
            executor = identity,
            clarificationPolicy = when (clarificationPolicy) {
                KernelClarificationPolicy.TERMINAL -> com.arox.agent.core.mcode.loop.ClarificationPolicy.TERMINAL
                KernelClarificationPolicy.INTERACTIVE -> com.arox.agent.core.mcode.loop.ClarificationPolicy.INTERACTIVE
            },
            clarificationTimeoutMs = clarificationTimeoutMs,
            fastPathEnabled = true,
        )
        return KernelRunBundle(scope, ports, settings, refresher, gateway, dispatcher, grounding, goal, config)
    }

    /** 配置热更新：返回一个共享其余依赖的新宿主（装配端口读快照，运行中的 run 不受影响）。 */
    fun withConfig(next: AgentConfig): EngineKernelHost = EngineKernelHost(
        config = next, registry = registry, executor = executor, runtime = runtime, identity = identity,
        activation = activation, capabilities = capabilities, environment = environment, privilege = privilege, connected = connected,
        goalVerifier = goalVerifier, channel = channel, clock = clock, blobFactory = blobFactory, adapterProfile = adapterProfile,
        constants = constants, clarificationPolicy = clarificationPolicy, clarificationTimeoutMs = clarificationTimeoutMs,
        degradationLevel = degradationLevel, serviceToolIds = serviceToolIds,
    )
}

/** 一次 run 的全部宿主侧对象；[ports] 与 [settings] 直接交给 `SgcKernel`。 */
class KernelRunBundle(
    val scope: KernelRunScope,
    val ports: KernelPorts,
    val settings: KernelSettings,
    val refresher: EngineAssemblyRefresher,
    val gateway: EngineModelGateway,
    val dispatcher: EngineToolDispatcher,
    val grounding: EngineGroundingPort,
    val goalVerifier: GoalVerifierPort?,
    private val budgetConfig: AgentConfig,
) {
    /**
     * 组装内核请求：先向装配端口索取**初始装配**（内核在循环顶只在快照变化 / 账本脏时才刷新，不会替宿主补第一次），
     * 再接上查询与终态规格。接地由内核在 run 开始时自己向端口索取；上下文（CognitiveContext）留空让内核自建——
     * run_id 与 context_id 都由内核所有（§4.3 续跑真源），宿主不预造。
     */
    suspend fun request(
        query: String,
        taskFamily: String = EngineTerminalSpec.DEFAULT_TASK_FAMILY,
        systemContext: String = "",
    ): KernelRequest {
        require(query.isNotBlank()) { "kernel query must not be blank" }
        scope.query = query
        scope.systemContext = systemContext
        val assembly = refresher.refresh(null, RefreshHint.LOOP_TOP)
        return KernelRequest(
            query = UserQuery(query, taskFamily),
            assembly = assembly,
            terminalSpec = EngineTerminalSpec.forRun(settings.ids.newId("spec"), taskFamily, budgetConfig),
        )
    }
}

/** 澄清策略（镜像内核枚举，避免调用方 import 内核类型只为选一个值）。 */
enum class KernelClarificationPolicy { TERMINAL, INTERACTIVE }

/**
 * 开放式任务的终态规格（Spec 2.2 修订 A3 三级终态的宿主侧默认）：
 * 编码 / 终端类任务没有可程序化的完成断言，`state_assertions` 为空、不挂命名验证器——
 * 一级自评与二级验证器都是「空即通过」，**完成与否由第三级 GoalVerifier 裁决**（`achieved=false` → INCOMPLETE 继续循环；
 * 没有 GoalVerifier 时首个成功回执即 SUCCESS，所以宿主必须接 [EngineGoalVerifierPort] 才能跑多步任务）。
 * 预算来自 [AgentConfig]：步数 = maxIterations（≤0 视为无上限 → 取 [DEFAULT_UNLIMITED_STEPS]），其余按步数派生。
 */
object EngineTerminalSpec {
    const val DEFAULT_TASK_FAMILY: String = "open_ended"
    const val DEFAULT_UNLIMITED_STEPS: Int = 50
    private const val PROVIDER_CALLS_PER_STEP = 2
    private const val CONTEXT_ITEMS_PER_STEP = 4
    private const val DEFAULT_WALL_MS: Long = 30 * 60_000L

    fun forRun(specId: String, taskFamily: String, config: AgentConfig): TerminalSpec {
        val steps = config.maxIterations.takeIf { it > 0 } ?: DEFAULT_UNLIMITED_STEPS
        return TerminalSpec(
            specId = specId,
            taskFamily = taskFamily,
            budget = RunBudgetSpec(
                maxSteps = steps,
                maxProviderCalls = steps * PROVIDER_CALLS_PER_STEP,
                maxContextItems = steps * CONTEXT_ITEMS_PER_STEP,
                maxWallMs = DEFAULT_WALL_MS,
            ),
        )
    }
}

/**
 * 第三级终态：把既有引擎的 LLM 验收器 [GoalVerifier] 接成内核 [GoalVerifierPort]。
 * 工作报告 = 本 run 的转写（每轮意图 + 回执摘录）；没有可验收的工作时返回 `achieved=false` 而不是放行。
 * 验收器异常折叠为 `achieved=null`（内核记 goal_verifier_undetermined，按「无法判定」处理，不伪造通过）。
 */
class EngineGoalVerifierPort(
    private val verifier: GoalVerifier,
    private val scope: KernelRunScope,
    private val acceptanceCriteria: String = DEFAULT_ACCEPTANCE,
) : GoalVerifierPort {
    override suspend fun verify(spec: TerminalSpec, belief: StateBelief, traceRef: String): VerdictJudge.GoalVerifierOutcome? {
        val report = scope.transcript().joinToString("\n") { turn ->
            val head = turn.content.trim().take(REPORT_BUDGET)
            val obs = turn.observations.joinToString(" ") { "[${if (it.ok) "ok" else "failed:" + it.errorKind}] ${it.tool}: ${it.excerpt.take(OBSERVATION_BUDGET)}" }
            listOf(head, obs).filter { it.isNotBlank() }.joinToString(" | ")
        }
        if (report.isBlank()) return VerdictJudge.GoalVerifierOutcome(achieved = false, reason = "no executed work to verify")
        return try {
            val result = verifier.verify(GoalSpec(statement = scope.query, acceptanceCriteria = acceptanceCriteria), report)
            VerdictJudge.GoalVerifierOutcome(achieved = result.achieved, reason = result.reason)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            VerdictJudge.GoalVerifierOutcome(achieved = null, reason = "goal verifier unavailable: ${t.javaClass.simpleName}")
        }
    }

    companion object {
        private const val REPORT_BUDGET = 400
        private const val OBSERVATION_BUDGET = 200
        const val DEFAULT_ACCEPTANCE: String =
            "The user's request has been fully completed by the executed actions; no further action is required. " +
                "Respond achieved=false if the work is unfinished, a required action failed, or the plan was never executed."
    }
}

/** 确定性 id：`<prefix>-<seed>-<seq>`，同一宿主内单调；重放时宿主可用自己的实现替换。 */
class CounterIds(private val seed: Long) : KernelIds {
    private var seq = 0L

    @Synchronized
    override fun newId(prefix: String): String = "$prefix-$seed-${seq++}"
}
