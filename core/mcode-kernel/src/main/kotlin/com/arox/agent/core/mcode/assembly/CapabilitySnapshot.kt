package com.arox.agent.core.mcode.assembly

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * CapabilitySnapshot（Spec 01 §10.2 / ADR-30 + Spec 2.2 修订 B1：乐观并发控制）。
 *
 * 不可变、由 runtime 产出、execution 只读；三个独立能力源（shell.self / shell.privileged / shell.root）
 * 各自失效，不是降级瀑布。快照变化时**整表原子替换**，在途调用「已发跑完 / 未发返回 CAPABILITY_LOST」。
 *
 * B1 的 TOCTOU 修补：每次调用携带 [snapshotVersion]（经 AssemblyPlan），执行端在真正下发前用
 * [CapabilityRegistry.check] 校验版本；不匹配即 `CAPABILITY_LOST`，而不是「调用前 refresh 一下」这种有窗口的做法。
 */
@Serializable
data class ShizukuCapability(
    @SerialName("binder_alive") val binderAlive: Boolean,
    val uid: Int? = null,
    @SerialName("api_version") val apiVersion: Int? = null,
)

@Serializable
data class RootCapability(
    val uid: Int? = null,
    @SerialName("selinux_context") val selinuxContext: String? = null,
    @SerialName("verified_at") val verifiedAt: Long? = null,
)

@Serializable
data class RomInfo(
    val brand: String? = null,
    val build: String? = null,
    @SerialName("phantom_processes_effective") val phantomProcessesEffective: Int? = null,
)

@Serializable
data class CapabilitySnapshot(
    @SerialName("snapshot_version") val snapshotVersion: Int,
    @SerialName("captured_at") val capturedAt: Long,
    val shizuku: ShizukuCapability = ShizukuCapability(binderAlive = false),
    val root: RootCapability = RootCapability(),
    @SerialName("a11y_enabled") val a11yEnabled: Boolean = false,
    @SerialName("screenshot_capable") val screenshotCapable: Boolean = false,
    @SerialName("notification_listener") val notificationListener: Boolean = false,
    @SerialName("overlay_granted") val overlayGranted: Boolean = false,
    @SerialName("saf_grants") val safGrants: List<String> = emptyList(),
    val channel: Channel = Channel.sideload,
    @SerialName("slot_generation") val slotGeneration: Int = 0,
    val rom: RomInfo = RomInfo(),
    /** 已授予权限的显式集合（例如 `shell.privileged` / `ui.tree` / `a11y.enabled`）。 */
    val granted: Set<String> = emptySet(),
) {
    /** `requiredCapabilities ⊆ CapabilitySnapshot@v`（卷02 §5.1 第三判据）。 */
    fun grants(required: List<String>): Boolean = required.all { it in granted || it in IMPLIED }

    fun missing(required: List<String>): List<String> = required.filterNot { it in granted || it in IMPLIED }

    companion object {
        /** 恒成立的能力：本 App 私有目录内执行无需授权。 */
        val IMPLIED: Set<String> = setOf("shell.self", "none")
    }
}

/** 能力事件（卷02 §4.2 CAPABILITY_DRIFT / 卷03 §2.2）：与 trace 同 run_id 关联，append-only 审计。 */
enum class CapabilityEventKind { cap_grant, cap_revoke, cap_binder_dead, cap_perception_channel_changed, cap_executor_dead }

data class CapabilityEvent(
    val kind: CapabilityEventKind,
    @SerialName("from_version") val fromVersion: Int,
    @SerialName("to_version") val toVersion: Int,
    val reason: String,
    val atStep: Int,
)

/** 执行端乐观并发校验的结果。 */
sealed interface CapabilityCheck {
    data object Ok : CapabilityCheck

    /** 调用携带的快照版本与当前不一致：在途未发的调用必须返回 CAPABILITY_LOST（不再下发）。 */
    data class Lost(val expected: Int, val current: Int, val missing: List<String>) : CapabilityCheck {
        val reason: String get() = "capability_snapshot_version mismatch (call=$expected, device=$current) missing=$missing"
    }
}

/**
 * 不可变快照的原子换表处。版本单调递增；换表后旧版本全部视为失效。
 */
class CapabilityRegistry(initial: CapabilitySnapshot) {
    @Volatile
    var current: CapabilitySnapshot = initial
        private set

    private val events = mutableListOf<CapabilityEvent>()

    @Synchronized
    fun replace(next: CapabilitySnapshot, reason: String, atStep: Int): CapabilitySnapshot {
        require(next.snapshotVersion > current.snapshotVersion) {
            "snapshot_version must increase (${current.snapshotVersion} -> ${next.snapshotVersion})"
        }
        val kind = if (next.granted.containsAll(current.granted)) CapabilityEventKind.cap_grant else CapabilityEventKind.cap_revoke
        events += CapabilityEvent(kind, current.snapshotVersion, next.snapshotVersion, reason, atStep)
        current = next
        return next
    }

    /** 调用携带版本的校验：装配时用的快照 == 现在的快照，且所需能力仍被授予。 */
    fun check(callSnapshotVersion: Int, required: List<String> = emptyList()): CapabilityCheck {
        val now = current
        if (now.snapshotVersion != callSnapshotVersion) {
            return CapabilityCheck.Lost(callSnapshotVersion, now.snapshotVersion, now.missing(required))
        }
        val missing = now.missing(required)
        return if (missing.isEmpty()) CapabilityCheck.Ok else CapabilityCheck.Lost(callSnapshotVersion, now.snapshotVersion, missing)
    }

    fun eventLog(): List<CapabilityEvent> = events.toList()
}
