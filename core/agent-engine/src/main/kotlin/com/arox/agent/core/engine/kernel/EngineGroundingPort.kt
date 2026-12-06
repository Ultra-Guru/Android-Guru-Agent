package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.ConnectedServicesProvider
import com.arox.agent.core.engine.EnvironmentInfoProvider
import com.arox.agent.core.engine.PrivilegeInfoProvider
import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.grounding.InitialGroundSnapshot
import com.arox.agent.core.mcode.loop.GroundingPort
import com.arox.agent.core.mcode.loop.KernelIds

/**
 * `GroundingPort` 的引擎侧实现（Spec 2.2 修订 §6 宿主接入清单第 1 条；A2-11 接地真源）。
 *
 * 接地快照本体只有引用字段（卷02 A2-11），可读摘要经 [KernelRunScope] 交给网关渲染。本端口**不伪造**任何设备状态：
 * 宿主没给 [EnvironmentInfoProvider] / [PrivilegeInfoProvider] 时摘要只写「无遥测」，并明确装配了哪些能力——
 * 这仍是真源（装配是宿主自己算出来的），不是让模型想象的设备画面。
 * 返回 null 的唯一合法场景（GROUND_STALE）在这里不会发生：引擎总能给出至少一份装配事实。
 */
class EngineGroundingPort(
    private val scope: KernelRunScope,
    private val ids: KernelIds,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = RkConstants.DEFAULT.groundSnapshotTtlMs,
    private val environment: EnvironmentInfoProvider? = null,
    private val privilege: PrivilegeInfoProvider? = null,
    private val connected: ConnectedServicesProvider? = null,
) : GroundingPort {

    override suspend fun captureSnapshot(runId: String, assembly: AssemblyPlan): InitialGroundSnapshot {
        val capturedAt = clock()
        val snapshotId = ids.newId("ground")
        val summary = buildSummary(assembly, capturedAt)
        val ref = "blob://ground-$snapshotId"
        scope.blob.put(ref, summary.toByteArray(Charsets.UTF_8))
        val snapshot = InitialGroundSnapshot(
            snapshotId = snapshotId,
            runId = runId,
            capturedAt = capturedAt,
            ttlMs = ttlMs,
            capabilitySummaryRef = ref,
            assemblyRef = assembly.assemblyId,
            source = SOURCE,
        )
        scope.registerGround(snapshot, summary)
        return snapshot
    }

    private fun buildSummary(assembly: AssemblyPlan, capturedAt: Long): String = buildString {
        append("captured_at_ms=").append(capturedAt)
        append("; privilege=").append(privilege?.currentLevel() ?: "unknown")
        append("; assembled=").append(assembly.selected.size).append(" tool(s)")
        environment?.environmentSummary()?.let { append("; environment: ").append(it) }
        connected?.connectedServicesSummary()?.let { append("; services: ").append(it) }
        if (environment == null && privilege == null) append("; telemetry=none (do not assume device state)")
    }

    companion object {
        const val SOURCE: String = "engine_environment_providers"
    }
}
