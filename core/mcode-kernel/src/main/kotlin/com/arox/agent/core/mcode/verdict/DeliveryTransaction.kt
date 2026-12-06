package com.arox.agent.core.mcode.verdict

import com.arox.agent.core.mcode.contract.AssertSource
import com.arox.agent.core.mcode.contract.ValidatorResult
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * DeliveryTransaction（卷02 A2-12）：SUCCESS 不等于交付完成。
 *
 * Verdict 之后挂接的子状态机，不改七阶段：
 *
 * ```text
 * Staged -> Verified -> AwaitingUserMerge -> Merged | Discarded -> Cleaned
 * ```
 *
 * 三条硬规则（A2-12）：
 * 1. `actual_diff` 超出 `authorized_diff` → REJECT：[diff] 返回 ok=false 并列出差集（越界包括多发消息、改了无关设置、装了包）；
 *    被拒的事务不能再进入 Verified。
 * 2. 模型自述完成不构成 SUCCESS（ADR-54）：[validate] 只接受程序化验证器的 [ValidatorOutcome]，本类型没有任何接收模型自述的入口；
 *    [DeliveryReport] 里 USER_CONFIRMED 仅用于无 vendor 读取通道的断言，与 PROGRAMMATIC 分列不混算。
 * 3. 回滚从前像恢复：[rollbackPlan] 给出每个路径最早的 AFFS 前像，真正的回滚是宿主的事；不可自动还原的（外发、支付、系统级开关）
 *    由宿主在 Confirm 页显式标注，且不进 RepairLoop 自动重试。
 *
 * 状态迁移是宽容的（非法迁移返回当前状态、不抛异常）：交付阶段是 run 的最后一步，不能因为调用顺序问题把已经 SUCCESS 的 run 炸掉；
 * 返回值即结果状态，调用方据它决定下一步。
 */
enum class DeliveryState { Staged, Verified, AwaitingUserMerge, Merged, Discarded, Cleaned }

/** AFFS 前像（卷02 A2-12 Apply 步 + 卷03 附录的前像清单）：`(path, size, sha256, mtime)`，系统设置类由宿主另记 before 值。 */
@Serializable
data class AffsPreImage(
    val path: String,
    val size: Long,
    val sha256: String,
    val mtime: Long,
)

/** 一次文件变更：`op` 只允许 add | modify | delete。 */
@Serializable
data class FileChange(
    val path: String,
    val op: String,
) {
    companion object {
        const val OP_ADD: String = "add"
        const val OP_MODIFY: String = "modify"
        const val OP_DELETE: String = "delete"
        val ALLOWED_OPS: Set<String> = setOf(OP_ADD, OP_MODIFY, OP_DELETE)
    }
}

/**
 * diff 判定：
 * - [excess]：路径不在 `authorized_diff` 内的变更（越界 / 附带损伤）；
 * - [unauthorized]：`op` 不是 add | modify | delete 的变更（无法被任何路径授权覆盖）。
 * 两者任一非空即 ok=false（REJECT 语义）。
 */
data class DiffCheck(
    val ok: Boolean,
    val excess: List<FileChange>,
    val unauthorized: List<FileChange>,
)

enum class UserMergeDecision { MERGE, DISCARD }

/**
 * 结构化验证报告（A2-12 Report 步）：PROGRAMMATIC 与 USER_CONFIRMED 两列，构造时即保证不混算。
 */
@Serializable
data class DeliveryReport(
    @SerialName("programmatically_verified") val programmaticallyVerified: List<ValidatorResult> = emptyList(),
    @SerialName("user_confirmed") val userConfirmed: List<ValidatorResult> = emptyList(),
) {
    init {
        require(programmaticallyVerified.all { it.assertSource == AssertSource.PROGRAMMATIC }) {
            "programmatically_verified must only carry assert_source=PROGRAMMATIC items"
        }
        require(userConfirmed.all { it.assertSource == AssertSource.USER_CONFIRMED }) {
            "user_confirmed must only carry assert_source=USER_CONFIRMED items"
        }
    }

    val allPassed: Boolean get() = programmaticallyVerified.all { it.passed } && userConfirmed.all { it.passed }

    fun bySource(source: AssertSource): List<ValidatorResult> = when (source) {
        AssertSource.PROGRAMMATIC -> programmaticallyVerified
        AssertSource.USER_CONFIRMED -> userConfirmed
    }
}

/** Observation 的验证回执 → 验证器结果（丢掉 assert_source，一律视为程序化证据）。 */
fun ValidatorResult.toOutcome(): ValidatorOutcome = ValidatorOutcome(verifier = verifier, passed = passed, detail = detail)

fun List<ValidatorResult>.toOutcomes(): List<ValidatorOutcome> = map { it.toOutcome() }

/**
 * 一次交付事务。[authorizedDiff] 是允许的路径集合：以双星后缀（目录递归通配，例如 `src` 目录下全部文件）表示目录前缀，
 * 其余按精确路径匹配。
 */
class DeliveryTransaction(private val authorizedDiff: Set<String>) {

    var state: DeliveryState = DeliveryState.Staged
        private set

    private val images = mutableListOf<AffsPreImage>()

    /** Apply 步记录的前像清单（按记录顺序）。 */
    val beforeImages: List<AffsPreImage> get() = images.toList()

    /** 最近一次 [diff] 的结果；尚未 diff 时为 null。 */
    val lastDiff: DiffCheck? get() = lastDiffCheck

    private var lastDiffCheck: DiffCheck? = null

    private var diffRejected: Boolean = false

    /** Apply：记录前像并进入 Staged。允许从 Staged / Verified 重新暂存（重新暂存会撤销 Verified）；终态下为 no-op。 */
    fun apply(before: List<AffsPreImage>): DeliveryState {
        if (isTerminal()) return state
        images += before
        state = DeliveryState.Staged
        return state
    }

    /** Diff：actual 是否 ⊆ authorized。被拒时 [lastDiff] 列出差集；Verified 状态下被拒会退回 Staged。 */
    fun diff(actual: List<FileChange>): DiffCheck {
        val excess = actual.filterNot { isAuthorized(it.path) }
        val unauthorized = actual.filter { it.op !in FileChange.ALLOWED_OPS }
        val check = DiffCheck(ok = excess.isEmpty() && unauthorized.isEmpty(), excess = excess, unauthorized = unauthorized)
        if (!isTerminal()) {
            lastDiffCheck = check
            diffRejected = !check.ok
            if (diffRejected && state == DeliveryState.Verified) state = DeliveryState.Staged
        }
        return check
    }

    /**
     * Validate：全部通过 → Verified 并返回 true；任一失败（或 diff 已被拒）→ 停留 / 退回 Staged 并返回 false。
     * 只接受程序化验证器的 [ValidatorOutcome]；空列表视为全部通过。
     */
    fun validate(outcomes: List<ValidatorOutcome>): Boolean {
        if (state != DeliveryState.Staged && state != DeliveryState.Verified) return false
        if (diffRejected) {
            state = DeliveryState.Staged
            return false
        }
        val passed = outcomes.all { it.passed }
        state = if (passed) DeliveryState.Verified else DeliveryState.Staged
        return passed
    }

    /** Report：把验证器结果分列为 PROGRAMMATIC；[ValidatorOutcome] 不带 assert_source，命名验证器按定义是程序化证据。 */
    fun report(outcomes: List<ValidatorOutcome>): DeliveryReport =
        reportResults(outcomes.map { ValidatorResult(it.verifier, it.passed, it.detail, AssertSource.PROGRAMMATIC) })

    /** Report（A2-12 原形）：按每条回执自带的 assert_source 分列，PROGRAMMATIC 与 USER_CONFIRMED 永不混算。 */
    fun reportResults(results: List<ValidatorResult>): DeliveryReport = DeliveryReport(
        programmaticallyVerified = results.filter { it.assertSource == AssertSource.PROGRAMMATIC },
        userConfirmed = results.filter { it.assertSource == AssertSource.USER_CONFIRMED },
    )

    /**
     * Confirm：进入 AwaitingUserMerge，等用户一键合并或丢弃；内核只发事件并等回执，不代替用户点确认。
     * 允许从 Staged / Verified / AwaitingUserMerge 调用（调用方可能已在 [VerdictJudge] 完成验证）；终态下为 no-op 且不调用 [decide]。
     * [decide] 抛出（例如取消）时停留在 AwaitingUserMerge。
     */
    suspend fun awaitUserMerge(decide: suspend () -> UserMergeDecision): DeliveryState {
        if (isTerminal()) return state
        state = DeliveryState.AwaitingUserMerge
        state = when (decide()) {
            UserMergeDecision.MERGE -> DeliveryState.Merged
            UserMergeDecision.DISCARD -> DeliveryState.Discarded
        }
        return state
    }

    /** Cleaned：只有 Merged / Discarded 才能清理（幂等）；其余状态返回当前状态，不静默丢掉未处置的事务。 */
    fun cleanup(): DeliveryState {
        if (state == DeliveryState.Merged || state == DeliveryState.Discarded || state == DeliveryState.Cleaned) {
            state = DeliveryState.Cleaned
        }
        return state
    }

    /**
     * 回滚计划：每个路径保留最早的前像（同一文件多次改动时那才是真正的 before），按记录的逆序给出。
     * 只产清单，不动文件。
     */
    fun rollbackPlan(): List<AffsPreImage> {
        val earliest = LinkedHashMap<String, AffsPreImage>()
        for (image in images) earliest.putIfAbsent(image.path, image)
        return earliest.values.toList().asReversed()
    }

    private fun isTerminal(): Boolean =
        state == DeliveryState.Merged || state == DeliveryState.Discarded || state == DeliveryState.Cleaned

    private fun isAuthorized(path: String): Boolean = authorizedDiff.any { pattern ->
        if (pattern.endsWith("/**")) {
            val dir = pattern.removeSuffix("/**").trimEnd('/')
            dir.isEmpty() || path == dir || path.startsWith("$dir/")
        } else {
            path == pattern
        }
    }
}
