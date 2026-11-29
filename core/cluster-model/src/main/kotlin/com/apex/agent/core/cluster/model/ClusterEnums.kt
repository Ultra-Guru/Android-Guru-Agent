package com.apex.agent.core.cluster.model

/**
 * # 集群域枚举（V3 终版 §6.1 / §5.3 / §8.1）
 *
 * 三套状态机互不混用：[CognitionPhase]（认知相位）/[ClusterRunState]（集群级）/
 * [SubTaskRunState]（子任务级，复用上游 TaskStatusMachine 语义）。
 */

/** 集群拓扑。由数据决定而非用户随手选（§8.2）。 */
enum class ClusterTopology { STAR, PIPELINE, PARALLEL_FAN_OUT, DEBATE, HIERARCHICAL }

/** 双轨运行时：GURU 默认，ADK 可选（默认关）。 */
enum class RuntimeBackend { GURU, ADK }

/** Agent 槽位状态（运行槽位，不是模型身份）。 */
enum class AgentSlotStatus { IDLE, SPAWNING, RUNNING, WAITING_USER, VERIFYING, DONE, FAILED, DRAINING }

/** 事件可见性：三流分离的硬契约载体（§12.1）。 */
enum class StreamVisibility { STREAM, TICKER, DETAIL, AUDIT_ONLY }

/** 风险三级：只读 / 需确认 / 阻断。 */
enum class RiskLevel { READ_ONLY, CONFIRM_REQUIRED, BLOCKED }

/** 设备档位 T0–T3（§10.2，设计阈值待真机校准）。 */
enum class DeviceTier { T0, T1, T2, T3 }

/** 温控状态：LIGHT 降一档并发 / MODERATE 停新派发 / SEVERE 进 DRAINING。 */
enum class ThermalStatus { NOMINAL, LIGHT, MODERATE, SEVERE, CRITICAL }

/** 模型画像档位（§7.3 三层模型混合）。 */
enum class ProfileKind { CLOUD_STRONG, CLOUD_CHEAP, ONDEVICE_SMALL, ONDEVICE_7B }

/** 证据种类：GoalContract 条目必须映射其一（§8.6）。 */
enum class EvidenceKind { BUILD, TEST, LINT, DIFF, SCREENSHOT, TRACE }

/** 失败分类：对齐上游 FailureClassifier 语义（§8.4）。 */
enum class FailureClass {
    NETWORK, RATE_LIMITED, MODEL_REFUSAL, TOOL_ERROR, BUILD_FAILURE,
    EVIDENCE_MISSING, AUDIT_MISSING, BUDGET_EXHAUSTED, THERMAL, CANCELLED, UNKNOWN,
}

/** 任务来源：用户直建 / Coding 单向升级桥 / 模板装载。 */
enum class TaskSource { USER, CODING_UPGRADE, TEMPLATE }

/** 集群级状态机（§8.1）。VERIFYING/DRAINING/SYNTHESIZING 为集群独有，不回写上游枚举。 */
enum class ClusterRunState {
    CREATED, PLANNING, AWAITING_CONFIRM, RUNNING, VERIFYING, SYNTHESIZING,
    DRAINING, COMPLETED, CANCELLED, PAUSED, FAILED, ASKING_USER,
}

/** 子任务级状态（复用上游 TaskStatusMachine 转移语义，§5.4）。 */
enum class SubTaskRunState {
    CREATED, PLANNING, AWAITING_CONFIRM, RUNNING, ASKING_USER, PAUSED,
    COMPLETED, CANCELLED, FAILED,
}

/**
 * 集群专属认知相位（§5.3 八相循环）。
 * INTAKE → DECOMPOSE → CONTRACT → DELEGATE → EXECUTE → VERIFY → ARBITRATE → SYNTHESIZE。
 * 本枚举是跨模块契约类型故置于 model；相位机与策略实现住 `:core:cluster-cognition`。
 */
enum class CognitionPhase {
    INTAKE, DECOMPOSE, CONTRACT, DELEGATE, EXECUTE, VERIFY, ARBITRATE, SYNTHESIZE;

    val displayNameZh: String
        get() = when (this) {
            INTAKE -> "理解目标"
            DECOMPOSE -> "拆解任务"
            CONTRACT -> "约定契约"
            DELEGATE -> "分派工作"
            EXECUTE -> "执行中"
            VERIFY -> "验证证据"
            ARBITRATE -> "仲裁冲突"
            SYNTHESIZE -> "综合结论"
        }
}

/** 集群策略（§5.6，替代 AdaptiveThinkingSelector 的「深度」语义，只调「形状与是否并行」）。 */
enum class ClusterStrategy {
    DECOMPOSE, SERIALIZE, REPLAN, ESCALATE, ABORT, PARALLEL_FAN_OUT, DEBATE,
}

/** 认知追踪事件种类（全部进 DETAIL 与 AUDIT_ONLY 流，不进主流）。 */
enum class TraceKind { DECISION, FORK, DELEGATE, GATE, ARBITRATE, STOP, ESCALATE }

/** 信封种类（§6.3 Envelope.kind）。 */
enum class EnvelopeKind {
    TASK, FACT, QUESTION, ANSWER, REVIEW_REQUEST, VERDICT, HANDOFF, CANCEL,
}

/** 流事件种类（§6.4，对齐 AG-UI 事件语义）。 */
enum class EventKind {
    RUN_STARTED, STEP_STARTED, STEP_FINISHED, TOKEN_DELTA, REASONING_DELTA,
    TOOL_STARTED, TOOL_PROGRESS, TOOL_FINISHED, MESSAGE_FINAL, FINAL_ANSWER,
    ARTIFACT_VERSIONED, CONFIRM_REQUIRED, RUN_INTERRUPTED, RUN_FINISHED, RUN_ERROR,
    PHASE_CHANGED, BUDGET_WARNING, AUDIT_ONLY,
}

/** Tab pin 状态（§6.2 AgentSlot.tab）。 */
enum class TabPinState { UNPINNED, PINNED }

/** 仲裁规则（§5.7 ConflictArbitration.rule）。 */
enum class ArbitrationRule { EVIDENCE_FIRST, CONTRACT_FIRST, HUMAN }

/** 证据门结果。 */
enum class GateOutcome { PASS, FAIL, BLOCKED_AUDIT }

/** 停止条件触发后的处置建议。 */
enum class StopAction { COMPLETE, DRAIN, PAUSE, ABORT }

/** 禁止行为集合（§5.7 CognitionPolicy.forbidden）。 */
enum class ForbiddenAction {
    WRITE_FOREIGN_FILE, ESCALATE_PRIVILEGE, LEAK_KEY, MODIFY_CONTRACT, CALL_HIGH_RISK_TOOL, CROSS_SLOT_WRITE,
}

/** 模型热切换策略（§7.1）。 */
enum class SwapStrategy { DRAIN_IN_FLIGHT, ABORT_IN_FLIGHT, NEXT_SUBTASK }

/** Key 池轮换模式（对齐上游四轮换模式）。 */
enum class KeyPoolRotation { ROUND_ROBIN, RANDOM, STICKY_UNTIL_ERROR, LEAST_USED }

/** 端侧推理后端（§10.1 优先级链）。 */
enum class OnDeviceBackend { QNN_HTP, MLC_VULKAN, LLAMACPP_VULKAN, LLAMACPP_CPU, LITERT_LM, MLKIT_GENAI, NONE }

/** 设置生效时机（§13 字段注册表 effectiveWhen）。 */
enum class EffectiveWhen {
    IMMEDIATE, NEXT_TASK, DRAIN, RESTART, NEXT_SUBTASK,
}
