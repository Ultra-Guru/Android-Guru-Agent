package com.arox.agent.core.engine.compression

/**
 * # Token Calibrator — 启发式估算 → 真实用量的比例校准（2026-12 上下文管理）
 *
 * ## 问题
 *
 * [TokenEstimator] 是脚本盲的 chars/N 启发式：CJK 密集的中文会话被系统性
 * 低估（业界实测可达 2 倍以上），JSON / 代码-heavy 的工具输出同样偏移。
 * 压缩门按估算值判定 → 低估时门「合格」而服务端 400 超窗，任务直接报废。
 * 引擎其实每次响应都拿到真实的 `prompt_tokens`，旧实现只把它喂给仪表盘。
 *
 * ## 做法
 *
 * 每次拿到流尾 usage 帧，用「真实 prompt_tokens / 本请求估算值」更新一个
 * 指数滑动平均（EMA，[alpha] = 新样本权重），估算函数统一乘该比例。
 *
 * ## 样本纪律（防把比例带偏）
 *
 * - 估算值 < [MIN_SAMPLE_TOKENS] 的请求不采样（小请求的固定开销噪声大）；
 * - 观测比例落在 [MIN_ACCEPTED_RATIO, MAX_ACCEPTED_RATIO] 之外整体拒收
 *   —— 这种量级多半不是「分词差异」而是口径不同（缓存计费口径 / 测试
 *   假数据），宁可不校准也不把门带偏；
 * - 比例钳制在 [minScale, maxScale]。
 *
 * 作用域：引擎实例级（非全局单例）—— 不同模型 / 会话各自校准，测试之间
 * 零串扰；会话边界（clearHistory / restoreHistory）与模型切换时 [reset]。
 *
 * 线程模型：track 在流收集协程、scale 在压缩门（引擎循环协程）与 UI 估算
 * 线程读取 —— `@Synchronized` 写、`@Volatile` 读。
 */
class TokenCalibrator(
    private val alpha: Float = DEFAULT_ALPHA,
    private val minScale: Float = MIN_SCALE,
    private val maxScale: Float = MAX_SCALE
) {

    /** 当前校准比例（估算值 × scale ≈ 真实 token；1f = 未校准）。 */
    @Volatile
    var scale: Float = 1f
        private set

    /** 已采纳的样本数（诊断用）。 */
    @Volatile
    var samples: Int = 0
        private set

    /**
     * 用一对（估算, 真实）样本更新比例。
     *
     * @return 更新后的比例；null = 样本被拒（见类注释的样本纪律）
     */
    @Synchronized
    fun calibrate(estimatedTokens: Int, actualTokens: Int): Float? {
        if (estimatedTokens < MIN_SAMPLE_TOKENS || actualTokens <= 0) return null
        val observed = actualTokens.toFloat() / estimatedTokens.toFloat()
        if (observed < MIN_ACCEPTED_RATIO || observed > MAX_ACCEPTED_RATIO) return null
        val next = (scale * (1f - alpha) + observed * alpha).coerceIn(minScale, maxScale)
        scale = next
        samples++
        return next
    }

    /** 复位到未校准（会话边界 / 模型切换）。 */
    @Synchronized
    fun reset() {
        scale = 1f
        samples = 0
    }

    companion object {
        /** EMA 新样本权重（约 3 个样本收敛到位，单样本异常不至于跳变）。 */
        const val DEFAULT_ALPHA = 0.3f

        /** 参与校准的最小估算规模（token）。 */
        const val MIN_SAMPLE_TOKENS = 500

        /** 观测比例的采纳区间（之外 = 口径不同，拒收）。 */
        const val MIN_ACCEPTED_RATIO = 0.5f
        const val MAX_ACCEPTED_RATIO = 2.5f

        /** 比例钳制（防任何路径把估算打穿到 0 或爆炸）。 */
        const val MIN_SCALE = 0.5f
        const val MAX_SCALE = 3f
    }
}
