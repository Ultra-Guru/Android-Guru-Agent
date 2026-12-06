package com.arox.agent.core.engine.compression

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TokenCalibrator] —— 启发式估算 → 真实用量的比例校准（样本纪律 + EMA）。 */
class TokenCalibratorTest {

    @Test
    fun `plausible sample moves the scale by an exponential moving average`() {
        val calibrator = TokenCalibrator()
        assertEquals(1f, calibrator.scale, 1e-6f)
        // 观测 1.5：1.0 × 0.7 + 1.5 × 0.3 = 1.15
        assertEquals(1.15f, calibrator.calibrate(estimatedTokens = 1_000, actualTokens = 1_500)!!, 1e-6f)
        // 第二个同样样本：1.15 × 0.7 + 1.5 × 0.3 = 1.255
        assertEquals(1.255f, calibrator.calibrate(estimatedTokens = 1_000, actualTokens = 1_500)!!, 1e-6f)
        assertEquals(2, calibrator.samples)
    }

    @Test
    fun `under-estimation raises the scale and over-estimation lowers it`() {
        val under = TokenCalibrator(alpha = 1f)
        under.calibrate(estimatedTokens = 2_000, actualTokens = 3_600)
        assertEquals("CJK 密集会话被低估 1.8 倍 → 比例上调", 1.8f, under.scale, 1e-6f)
        val over = TokenCalibrator(alpha = 1f)
        over.calibrate(estimatedTokens = 2_000, actualTokens = 1_400)
        assertEquals(0.7f, over.scale, 1e-6f)
    }

    @Test
    fun `small requests and implausible ratios are rejected`() {
        val calibrator = TokenCalibrator(alpha = 1f)
        assertNull("估算值不足 500 token 不采样", calibrator.calibrate(estimatedTokens = 499, actualTokens = 900))
        assertNull(calibrator.calibrate(estimatedTokens = 1_000, actualTokens = 0))
        assertNull("观测 0.1 = 口径不同（如测试假数据），不是分词差异", calibrator.calibrate(estimatedTokens = 5_000, actualTokens = 500))
        assertNull("观测 3.0 超出采纳区间", calibrator.calibrate(estimatedTokens = 1_000, actualTokens = 3_000))
        assertEquals("被拒样本不动比例", 1f, calibrator.scale, 1e-6f)
        assertEquals(0, calibrator.samples)
    }

    @Test
    fun `scale is clamped and reset restores the uncalibrated state`() {
        val calibrator = TokenCalibrator(alpha = 1f, minScale = 0.6f, maxScale = 1.2f)
        calibrator.calibrate(estimatedTokens = 1_000, actualTokens = 2_000)
        assertEquals("上限钳制", 1.2f, calibrator.scale, 1e-6f)
        calibrator.reset()
        assertEquals(1f, calibrator.scale, 1e-6f)
        assertEquals(0, calibrator.samples)
    }

    @Test
    fun `estimator applies the scale to text but keeps image fixed cost`() {
        // 1000 个 ASCII 字符 = 整 250 token（无小数舍入干扰）
        val text = "abcd ".repeat(200)
        assertEquals(250, TokenEstimator.estimateText(text))
        assertEquals(500, TokenEstimator.estimateText(text, scale = 2f))
        assertEquals("缺省比例 = 旧行为", TokenEstimator.estimateText(text), TokenEstimator.estimateText(text, scale = 1f))

        val content = "重构登录模块 ".repeat(100)
        val history = listOf(
            com.arox.agent.core.llm.LlmMessage.User(content, images = listOf(com.arox.agent.core.llm.ImageContent(base64Data = "")))
        )
        // 图片固定成本 1000 + 每条消息开销 4：不随比例缩放
        assertEquals(TokenEstimator.estimateText(content) + 1_004, TokenEstimator.estimateHistory(history, scale = 1f))
        assertEquals(TokenEstimator.estimateText(content, 2f) + 1_004, TokenEstimator.estimateHistory(history, scale = 2f))
    }
}
