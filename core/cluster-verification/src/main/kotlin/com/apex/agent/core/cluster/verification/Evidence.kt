package com.apex.agent.core.cluster.verification

import com.apex.agent.core.cluster.model.ArtifactId
import com.apex.agent.core.cluster.model.AgentSlotId
import com.apex.agent.core.cluster.model.ClusterTaskId
import com.apex.agent.core.cluster.model.EvidenceBundle
import com.apex.agent.core.cluster.model.EvidenceKind
import com.apex.agent.core.cluster.model.GateOutcome
import com.apex.agent.core.cluster.model.GateResult
import com.apex.agent.core.cluster.model.ModelProfileId

/**
 * # 本地门禁与证据包（V3 终版 §14.3）
 *
 * [LocalGateRunner] 执行门禁命令（默认 `./gradlew jvmTest` + 受影响模块 build），
 * [EvidenceBundleFactory] 从门禁结果构造证据包并执行 reviewer 异 profile / 异上下文校验。
 */
interface GateCommandRunner {
    /** 执行一条门禁命令；返回退出码与截断后的输出。禁止抛异常（折叠为非零退出码）。 */
    suspend fun run(command: String, cwd: String?, timeoutMillis: Long): GateCommandOutcome
}

data class GateCommandOutcome(
    val exitCode: Int,
    val outputTail: String,
    val durationMillis: Long,
    val timedOut: Boolean = false,
)

class LocalGateRunner(private val runner: GateCommandRunner) {
    data class GateRun(
        val commands: List<String>,
        val exitCodes: List<Int>,
        val allPassed: Boolean,
        val outputs: List<String>,
    )

    suspend fun runAll(commands: List<String>, cwd: String?, timeoutMillis: Long): GateRun {
        val outcomes = commands.map { runner.run(it, cwd, timeoutMillis) }
        return GateRun(
            commands = commands,
            exitCodes = outcomes.map { it.exitCode },
            allPassed = outcomes.all { it.exitCode == 0 && !it.timedOut },
            outputs = outcomes.map { it.outputTail },
        )
    }
}

class EvidenceBundleFactory(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Request(
        val taskId: ClusterTaskId,
        val artifactId: ArtifactId,
        val artifactVersion: Int,
        val producerSlot: AgentSlotId,
        val producerProfileId: ModelProfileId,
        val reviewerSlot: AgentSlotId,
        val reviewerProfileId: ModelProfileId,
        val gate: LocalGateRunner.GateRun?,
        val diffStat: String?,
        val exclusionProofHash: String?,
        val fileOwnershipCheck: Boolean,
        val kinds: Set<EvidenceKind>,
        val screenshots: List<String> = emptyList(),
        val traceRef: String? = null,
        val mWh: Long = 0,
    )

    /** reviewer 与 producer 必须异 profile 且异上下文（§14.3），否则 FAIL。 */
    fun build(req: Request): EvidenceBundle {
        val reasons = mutableListOf<String>()
        if (req.reviewerSlot == req.producerSlot) reasons += "reviewer slot equals producer slot"
        if (req.reviewerProfileId == req.producerProfileId) reasons += "reviewer profile equals producer profile"
        val gatePass = req.gate?.allPassed ?: false
        if (req.gate != null && !gatePass) reasons += "local gate failed: ${req.gate.exitCodes}"
        if (!req.fileOwnershipCheck) reasons += "file ownership check failed"
        val outcome = when {
            reasons.isEmpty() -> GateOutcome.PASS
            else -> GateOutcome.FAIL
        }
        return EvidenceBundle(
            taskId = req.taskId,
            artifactId = req.artifactId,
            artifactVersion = req.artifactVersion,
            producerSlot = req.producerSlot,
            reviewerSlot = req.reviewerSlot,
            reviewerProfileId = req.reviewerProfileId,
            gateCommands = req.gate?.commands ?: emptyList(),
            exitCodes = req.gate?.exitCodes ?: emptyList(),
            diffStat = req.diffStat,
            fileOwnershipCheck = req.fileOwnershipCheck,
            exclusionProofHash = req.exclusionProofHash,
            screenshots = req.screenshots,
            traceRef = req.traceRef,
            mWh = req.mWh,
            kinds = req.kinds,
            outcome = outcome,
            reasons = reasons,
            createdAt = clock(),
        )
    }

    companion object {
        /** 证据门：requiredKinds 缺任一 → BLOCKED_AUDIT（禁配成 PASS）。 */
        fun evaluateGate(
            bundle: EvidenceBundle,
            requiredKinds: Set<EvidenceKind>,
            onMissingBlocked: Boolean = true,
        ): GateResult {
            val missing = requiredKinds - bundle.kinds
            if (missing.isNotEmpty()) {
                return if (onMissingBlocked) {
                    GateResult.blocked("missing evidence kinds: $missing")
                } else {
                    GateResult.fail("missing evidence kinds: $missing")
                }
            }
            return when (bundle.outcome) {
                GateOutcome.PASS -> GateResult.pass()
                GateOutcome.BLOCKED_AUDIT -> GateResult.blocked(bundle.reasons.joinToString("; "))
                GateOutcome.FAIL -> GateResult(GateOutcome.FAIL, reasons = bundle.reasons)
            }
        }
    }
}

/** 合并策略（§14.3）：SERIALIZED 默认；LOCKED3WAY 实验需 chaos 全绿后才可开。 */
enum class MergeStrategy { SERIALIZED, LOCKED3WAY }
