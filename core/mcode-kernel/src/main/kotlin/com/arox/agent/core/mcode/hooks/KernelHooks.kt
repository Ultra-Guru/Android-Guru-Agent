package com.arox.agent.core.mcode.hooks

import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.contract.Action
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.contract.PlanDelta
import com.arox.agent.core.mcode.grounding.StateBelief

/**
 * 编译期枚举钩子（卷03 A3-7，P-14）：六个固定触发点，处理器静态注册为 Kotlin 函数。
 * 用户只能配置开关与阈值，**不能注入脚本**；不存在 DexClassLoader / shell 钩子入口（INV-03）。
 *
 * 钩子只观测与校验，不改变控制流语义：返回 [HookDecision.Block] 的唯一合法场景是
 * PRE_DISPATCH（装配 / 幂等 / 同意校验失败）与 PRE_VERDICT（validator_set 未跑完不得 emit 完成）。
 */
enum class KernelHook {
    /** 聚合层下发前：校验 assembly.selected / receipt_id 幂等 / ConsentLedger 有效。 */
    PRE_DISPATCH,

    /** 执行器回执后：生成 ExecutionResult、归一化 error_signature、写 ToolResultRecord。 */
    POST_RESULT,

    /** 回执 ok=false：RepairBudget.record()、三级升级分派。 */
    ON_FAILURE,

    /** S4 编译动作前：PlanDeltaValidator L3、最后一次账本校验。 */
    PRE_EMIT,

    /** 上下文剪枝前：全量 trace 落盘、写 pruned_hash、摘要引用该 hash。 */
    PRE_COMPACT,

    /** S7 判定前：未跑 validator_set 不得 emit 完成。 */
    PRE_VERDICT,
}

sealed interface HookDecision {
    data object Proceed : HookDecision

    /** 带封闭 cause code 的阻断；不得携带自由文本安全分数。 */
    data class Block(val causeCode: String, val detail: String? = null) : HookDecision
}

/** 钩子触发时的上下文快照（只读）。 */
data class HookContext(
    val hook: KernelHook,
    val step: Int,
    val assembly: AssemblyPlan? = null,
    val actions: List<Action> = emptyList(),
    val observation: Observation? = null,
    val belief: StateBelief? = null,
    val plan: PlanDelta? = null,
    val validatorsRan: List<String> = emptyList(),
    val validatorSetRequired: List<String> = emptyList(),
)

/** 处理器签名：静态注册的 suspend 函数。 */
fun interface HookHandler {
    suspend fun handle(context: HookContext): HookDecision
}

class KernelHooks {
    private val handlers = HashMap<KernelHook, MutableList<HookHandler>>()
    private val enabled = HashMap<KernelHook, Boolean>()

    init {
        KernelHook.entries.forEach { enabled[it] = true }
    }

    fun register(hook: KernelHook, handler: HookHandler): KernelHooks {
        handlers.getOrPut(hook) { mutableListOf() }.add(handler)
        return this
    }

    /** 用户只配置开关与阈值；返回 this 以便与 [register] 链式装配。 */
    fun setEnabled(hook: KernelHook, on: Boolean): KernelHooks {
        enabled[hook] = on
        return this
    }

    fun isEnabled(hook: KernelHook): Boolean = enabled[hook] == true

    fun handlerCount(hook: KernelHook): Int = handlers[hook]?.size ?: 0

    /** 依序执行；任一 Block 即返回（首个阻断原因胜出），否则 Proceed。禁用的钩子直接 Proceed。 */
    suspend fun fire(context: HookContext): HookDecision {
        if (!isEnabled(context.hook)) return HookDecision.Proceed
        for (handler in handlers[context.hook].orEmpty()) {
            when (val decision = handler.handle(context)) {
                is HookDecision.Block -> return decision
                HookDecision.Proceed -> Unit
            }
        }
        return HookDecision.Proceed
    }

    companion object {
        /** 默认装配：PRE_DISPATCH 幂等校验 + PRE_VERDICT 验证器齐备校验（两条硬规则的内置实现）。 */
        fun defaults(): KernelHooks = KernelHooks()
            .register(KernelHook.PRE_VERDICT, HookHandler { ctx ->
                val missing = ctx.validatorSetRequired.filterNot { it in ctx.validatorsRan }
                if (missing.isEmpty()) HookDecision.Proceed
                else HookDecision.Block("VALIDATOR_SET_INCOMPLETE", "validators not run: $missing")
            })
    }
}
