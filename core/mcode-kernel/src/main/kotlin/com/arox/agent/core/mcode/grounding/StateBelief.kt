package com.arox.agent.core.mcode.grounding

import com.arox.agent.core.mcode.RkJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * 状态接地（卷02 §2.1 / §4，ADR-39 / ADR-51）。
 *
 * `StateBelief` 把结构化证据编译成「键值断言 + 证据引用 + 三档置信」，取代「模型对世界的叙述」。
 * 动作是状态断言的编译产物，不是推理起点。证据只允许四类白名单来源；置信只允许三档枚举，
 * 不做数值加权（反模式 #2）。`belief_hash` 由同一批 observation_refs 的规范形计算：
 * 同 refs 不同 hash = 接地不稳定 → 不发动作，触发一次反思。
 */
enum class EvidenceKind { OBSERVATION, DATA_ENVELOPE, CAPABILITY_SNAPSHOT, TASK_JOURNAL }

/** 三档置信：authoritative（执行器 / 快照回执）、high（结构化 UI 树 / 验证器）、low（OCR / 视觉兜底）。 */
enum class Confidence { authoritative, high, low }

@Serializable
data class EvidenceRef(
    val kind: EvidenceKind,
    /** 指向 Observation / DataEnvelope / CapabilitySnapshot@v / TaskJournal 检查点的可定位 id。 */
    val ref: String,
)

@Serializable
data class BeliefAssertion(
    val key: String,
    val value: JsonElement,
    val evidence: List<EvidenceRef> = emptyList(),
    val confidence: Confidence = Confidence.high,
    /** low 置信断言必须经 S-12 二次结构化确认后才允许进入 StateBelief。 */
    val reconfirmed: Boolean = false,
)

@Serializable
data class StateBelief(
    @SerialName("state_belief_id") val stateBeliefId: String,
    @SerialName("run_id") val runId: String,
    val step: Int,
    @SerialName("assembly_id") val assemblyId: String,
    @SerialName("capability_snapshot_version") val capabilitySnapshotVersion: Int,
    @SerialName("slot_generation") val slotGeneration: Int,
    @SerialName("protocol_version") val protocolVersion: Int,
    val assertions: List<BeliefAssertion> = emptyList(),
    val openAssertions: List<String> = emptyList(),
    @SerialName("observation_refs") val observationRefs: List<String> = emptyList(),
    @SerialName("data_envelopes") val dataEnvelopes: List<String> = emptyList(),
    @SerialName("perception_channels") val perceptionChannels: List<String> = emptyList(),
    val beliefHash: String,
    val supersedes: String? = null,
    val createdAt: Long,
) {
    fun assertion(key: String): BeliefAssertion? = assertions.firstOrNull { it.key == key }

    fun hasLowConfidenceAssertion(): Boolean = assertions.any { it.confidence == Confidence.low }

    fun assertionValue(key: String): JsonElement? = assertion(key)?.value

    companion object {
        /**
         * 信念哈希 = 规范形(`observation_refs` 集合 + 断言键值)。同一批 refs 必须得到同一 hash；
         * 不一致即 `BELIEF_INCONSISTENT`（卷02 §4.2）。
         */
        fun computeBeliefHash(observationRefs: List<String>, assertions: List<BeliefAssertion>): String {
            val refs = observationRefs.sorted()
            val pairs = assertions.sortedBy { it.key }.map { "${it.key}=${RkJson.canonical(it.value)}" }
            return RkJson.hashRef(refs.joinToString("|") + "#" + pairs.joinToString("&"))
        }
    }
}

/**
 * GoalDelta（卷02 §2.2）。`distance` 只数未满足断言，且**只是 trace 字段**（RK-1.1），
 * 不参与 GOAL_DRIFT 裁决；漂移由三判据（重复签名 W 步 / 无标注 milestone 回退 / 预算耗尽）决定。
 */
@Serializable
data class UnmetAssertion(
    val assertion: String,
    @SerialName("since_step") val sinceStep: Int,
    val attempts: Int,
)

@Serializable
data class GoalDelta(
    @SerialName("goal_delta_id") val goalDeltaId: String,
    @SerialName("state_belief_id") val stateBeliefId: String,
    val unmet: List<UnmetAssertion> = emptyList(),
    val satisfied: List<String> = emptyList(),
    val distance: Int,
    @SerialName("monotonic_ok") val monotonicOk: Boolean,
    @SerialName("drift_signal") val driftSignal: DriftSignal = DriftSignal.none,
    @SerialName("navigation_verdict") val navigationVerdict: NavigationVerdict? = null,
)

/** 三类漂移信号（卷02 §4.2）。 */
enum class DriftSignal { none, BELIEF_INCONSISTENT, GOAL_DRIFT, CAPABILITY_DRIFT }

/**
 * NavigationVerdict 与 TerminalVerdict 分离记录（卷02 §7.4）：导航失败是空间导航错，
 * 回 StateGraph 重取路径，不等于任务失败。
 */
@Serializable
data class NavigationVerdict(
    val arrived: Boolean,
    @SerialName("target_screen") val targetScreen: String?,
    val evidence: List<String> = emptyList(),
)

/**
 * InitialGroundSnapshot（卷02 A2-11，G11 / ADR-51）。接地必须有真源：没有新鲜快照不得产出非空 PlanDelta；
 * 快照过期先做一次只读重取；取不到即 `GROUND_STALE`，不伪造状态、不让模型想象设备。
 */
@Serializable
data class InitialGroundSnapshot(
    @SerialName("snapshot_id") val snapshotId: String,
    @SerialName("run_id") val runId: String,
    @SerialName("captured_at") val capturedAt: Long,
    @SerialName("ttl_ms") val ttlMs: Long,
    @SerialName("foreground_package") val foregroundPackage: String? = null,
    @SerialName("window_tree_ref") val windowTreeRef: String? = null,
    val screenMetrics: ScreenMetrics? = null,
    @SerialName("network_tier") val networkTier: String? = null,
    @SerialName("battery_pct") val batteryPct: Int? = null,
    val charging: Boolean? = null,
    @SerialName("capability_summary_ref") val capabilitySummaryRef: String? = null,
    @SerialName("assembly_ref") val assemblyRef: String,
    @SerialName("ui_tree_hash") val uiTreeHash: String? = null,
    val source: String = SOURCE_READ_ONLY_DESCRIPTOR,
) {
    fun freshness(now: Long): Freshness = if (now - capturedAt <= ttlMs) Freshness.fresh else Freshness.stale

    companion object {
        const val SOURCE_READ_ONLY_DESCRIPTOR: String = "read_only_descriptor_via_ToolAggregator"
    }
}

@Serializable
data class ScreenMetrics(val w: Int, val h: Int, val density: Float)

enum class Freshness { fresh, stale }
