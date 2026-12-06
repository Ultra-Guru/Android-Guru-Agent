package com.arox.agent.core.tools.builtin.phone

/**
 * # Phone Session —— 一次操控会话的共享状态
 *
 * 工具族是无状态的 `AgentTool`，跨调用的「上一次观察」住在这里：`PhoneTap`
 * 的 `index` / `text` / `id` 都按它解析成坐标；任何动作之后立即失效（界面
 * 已经变了，旧编号不可再用——与业界同类「编号只在本次观察内有效」一致）。
 *
 * 线程模型：工具执行在引擎的 IO 协程上串行调用；`last` 用 `@Volatile` 以
 * 兼容 UI 线程读取诊断信息。
 *
 * @param enabled 手机操控总开关（设置项 `phoneControlEnabled`）——关闭时
 *   全部动作工具直接返回可行动的指引，不做任何观察与操作。
 * @param clock 时钟源（测试注入确定性时钟）。
 */
class PhoneSession(
    private val enabled: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** 配置总开关——[isEnabled] 为假时动作工具一律拒绝并给出开启指引。 */
    fun isEnabled(): Boolean = enabled()

    /** 关闭态的统一可行动文案（全部 Phone 工具共用）。 */
    fun disabledMessage(): String = DISABLED_MESSAGE

    /** 上一次观察（null = 无 / 已失效）。 */
    @Volatile
    var lastObservation: PhoneObservation? = null
        private set

    /** 观察是否仍然新鲜（未失效且在时效内）。 */
    fun hasFreshObservation(): Boolean {
        val obs = lastObservation ?: return false
        return clock() - obs.capturedAt <= OBSERVATION_MAX_AGE_MS
    }

    /** 记住一次观察（编号从 1 开始的最终清单）。 */
    fun remember(observation: PhoneObservation) {
        lastObservation = observation
    }

    /** 动作之后调用：旧编号作废。 */
    fun invalidate() {
        lastObservation = null
    }

    /** 按编号取元素（仅新鲜观察有效）。 */
    fun element(index: Int): PhoneElement? {
        if (!hasFreshObservation()) return null
        return lastObservation?.elements?.firstOrNull { it.index == index }
    }

    /** 按文本 / id 找元素：优先精确 label 等值，其次包含；id 走 [PhoneElement.matchesId]。 */
    fun find(text: String?, id: String?): PhoneElement? {
        if (!hasFreshObservation()) return null
        val elements = lastObservation?.elements ?: return null
        if (!id.isNullOrBlank()) {
            elements.firstOrNull { it.matchesId(id) }?.let { return it }
        }
        if (!text.isNullOrBlank()) {
            elements.firstOrNull { it.label.equals(text.trim(), ignoreCase = true) }?.let { return it }
            elements.firstOrNull { it.matchesText(text) && it.actionable }?.let { return it }
            elements.firstOrNull { it.matchesText(text) }?.let { return it }
        }
        return null
    }

    companion object {
        /** 观察有效期（ms）：超过即视为过期，按文本 / 编号定位前需重新观察。 */
        const val OBSERVATION_MAX_AGE_MS = 60_000L

        /** 关闭态统一指引。 */
        const val DISABLED_MESSAGE =
            "PHONE_CONTROL_DISABLED: 手机操控未开启。请用户到「设置 → Coding 工位 → 手机操控」打开总开关，" +
                "并在系统里开启本应用的无障碍服务（设置 → 无障碍 → Apex Agent）。开启后用 PhoneStatus 检查就绪状态。"
    }
}
