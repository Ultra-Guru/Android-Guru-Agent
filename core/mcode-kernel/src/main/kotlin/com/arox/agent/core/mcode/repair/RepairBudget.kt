package com.arox.agent.core.mcode.repair

import com.arox.agent.core.mcode.RkConstants

/** 修复预算耗尽的三个出口（任一命中即退出，终态 INCOMPLETE，附 error_signature 与三动作 Q10）。 */
enum class RepairExhaustion {
    /** 同一 error_signature 连续命中 [RkConstants.repairMaxPerSignature] 次（中间无成功步骤）。 */
    SAME_SIGNATURE,

    /** failing_set 不再是上一轮的真子集（没减少 / 反而扩大）。 */
    FAILING_SET_NOT_SHRINKING,

    /** 总修复次数达到 [RkConstants.repairMaxTotal]。 */
    TOTAL,
}

/**
 * RepairBudget（卷02 A2-15，内核侧唯一定义源）。
 *
 * exit_if = 同签名连续 N-04（3）次 OR failing_set 不是上一轮的真子集 OR 总次数 >= N-05（12）。
 * 三级升级由同签名计数决定：第 1 次原地修复 → 第 2 次换感知通道 / 换定位策略 → 第 3 次退出问用户；
 * 任何原因的退出都意味着「退出并问用户」（escalation 3）。
 *
 * 成功步骤必须调用 [resetOnProgress]：同签名计数与上一轮 failing_set 清零，但总次数是 run 级预算、不清零。
 * 上界全部来自 [RkConstants]（公理 G14），不由模型输出决定。
 */
class RepairBudget(private val constants: RkConstants = RkConstants.DEFAULT) {

    data class Outcome(
        /** 非空即表示预算耗尽、本次之后必须退出。 */
        val exhausted: RepairExhaustion?,
        /** 0 不升级，1 原地修复，2 换感知 / 换定位策略，3 退出并问用户。 */
        val escalation: Int,
    )

    var totalRepairs: Int = 0
        private set

    var sameSignatureCount: Int = 0
        private set

    var lastSignature: String? = null
        private set

    private var previousFailingSet: Set<String>? = null

    val maxPerSignature: Int get() = constants.repairMaxPerSignature
    val maxTotal: Int get() = constants.repairMaxTotal

    /** 上一轮记录的 failing_set（审计 / 测试用快照）。 */
    val previousFailingSetSnapshot: Set<String>? get() = previousFailingSet

    /** 记录一次修复尝试并判定是否退出。 */
    fun record(signature: String, failingSet: Set<String>): Outcome {
        require(signature.isNotBlank()) { "error_signature must not be blank" }
        if (signature == lastSignature) {
            sameSignatureCount += 1
        } else {
            sameSignatureCount = 1
            lastSignature = signature
        }
        totalRepairs += 1
        val previous = previousFailingSet
        previousFailingSet = failingSet

        val exhausted = when {
            sameSignatureCount >= constants.repairMaxPerSignature -> RepairExhaustion.SAME_SIGNATURE
            previous != null && !isStrictSubset(failingSet, previous) -> RepairExhaustion.FAILING_SET_NOT_SHRINKING
            totalRepairs >= constants.repairMaxTotal -> RepairExhaustion.TOTAL
            else -> null
        }
        val escalation = if (exhausted != null) ESCALATION_EXIT_ASK_USER else minOf(sameSignatureCount, ESCALATION_EXIT_ASK_USER)
        return Outcome(exhausted = exhausted, escalation = escalation)
    }

    /** 某一步成功后调用：同签名计数与 failing_set 记忆清零；总次数不重置。 */
    fun resetOnProgress() {
        sameSignatureCount = 0
        lastSignature = null
        previousFailingSet = null
    }

    private fun isStrictSubset(candidate: Set<String>, of: Set<String>): Boolean =
        candidate.size < of.size && of.containsAll(candidate)

    companion object {
        const val ESCALATION_NONE = 0
        const val ESCALATION_IN_PLACE_FIX = 1
        const val ESCALATION_CHANGE_PERCEPTION = 2
        const val ESCALATION_EXIT_ASK_USER = 3
    }
}
