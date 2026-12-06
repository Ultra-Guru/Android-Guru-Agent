package com.arox.agent.core.mcode.context

/**
 * StateCarry 校验结果（卷04 §2.3）：丢失即 NEEDS_CLARIFICATION，不靠反思「努力回忆」。
 */
enum class CarryCheck { OK, LOST }

/**
 * CarryChecker（M-13，复用 S-07 的 deliberate_every 校验点）—— 在每个校验点核对
 * 上一轮的 must_carry 键是否仍在当前 [StateCarry] 里。
 *
 * 判定是纯集合运算：previous - current.mustCarryKeys() 非空即 LOST。某条目被降级为 must_carry=false
 * 等同于丢失（必须携带的键不能被静默放宽）。进程死亡后的真源是 TaskJournal，不从模型上下文重建。
 */
class CarryChecker {

    fun check(carry: StateCarry, previousMustCarryKeys: Set<String>, currentStep: Int): CarryCheck {
        require(currentStep >= 0) { "currentStep must be >= 0" }
        return if (lostKeys(carry, previousMustCarryKeys).isEmpty()) CarryCheck.OK else CarryCheck.LOST
    }

    /** 丢失的 must_carry 键（空集即完整）。 */
    fun lostKeys(carry: StateCarry, previousMustCarryKeys: Set<String>): Set<String> =
        previousMustCarryKeys - carry.mustCarryKeys()

    /** 把本次校验步记入 checked_at_steps（去重、保持升序），供 journal 检查点与回放核对。 */
    fun withCheckedStep(carry: StateCarry, currentStep: Int): StateCarry {
        require(currentStep >= 0) { "currentStep must be >= 0" }
        if (currentStep in carry.checkedAtSteps) return carry
        return carry.copy(checkedAtSteps = (carry.checkedAtSteps + currentStep).sorted())
    }

    companion object {
        /** M-13：每 deliberate_every 步一个校验点（step 从 1 计，0 不是校验点）。 */
        fun isCheckpoint(step: Int, deliberateEvery: Int): Boolean =
            deliberateEvery > 0 && step > 0 && step % deliberateEvery == 0
    }
}
