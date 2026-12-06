package com.arox.agent.core.engine

import com.arox.agent.core.engine.compression.EmergencyContextTrimmer
import com.arox.agent.core.engine.compression.TokenEstimator
import com.arox.agent.core.logging.AppLogger
import com.arox.agent.core.logging.LogCategory
import kotlinx.coroutines.CancellationException

/** 每任务至多多少次「超窗 → 恢复 → 原地重试」（防恢复无效时空转）。 */
internal const val MAX_OVERFLOW_RECOVERIES = 2

/**
 * # 上下文溢出恢复（2026-12 上下文管理；自压缩门同款卫星文件范式）
 *
 * 触发：主循环的 LLM 调用抛出「上下文超窗」类异常（判定见
 * [com.arox.agent.core.engine.compression.ContextOverflowDetector]）。
 *
 * 处置（逐级加深，够用即停）：
 * 1. **强制压缩**：比常规更紧的保留窗（[emergencyPreserveRecent]），走
 *    既有压缩器链路——`ArchivingCompressor` 包裹时被裁内容无损进归档；
 * 2. **紧急裁剪**：仍高于目标时交给 [EmergencyContextTrimmer]（旧结果硬
 *    截断 → 丢弃最老整轮 → 轮内切中段 + 任务原文重注入）。
 *
 * 返回 true = 上下文有实质收敛，调用方回滚迭代计数后重发本轮；false =
 * 没压下来（通常是系统提示词 + 工具载荷自身就超窗），调用方按原错误路径
 * 收场——恢复绝不吞掉原始错误。
 *
 * 无论成败都发射 [AgentEvent.ContextCompressed]（strategy =
 * `overflow_recovery`）：UI 时间轴如实留痕「上下文压缩 X → Y」，而不是
 * 让用户看到一个来历不明的重试。
 *
 * @return 是否有实质收敛（after < before）
 */
internal suspend fun ApexAgentEngine.recoverFromContextOverflow(
    emit: suspend (AgentEvent) -> Unit
): Boolean {
    val scale = tokenCalibrator.scale
    val before = TokenEstimator.estimateHistory(conversationHistory, scale) + lastRequestOverheadTokens
    val target = overflowTargetTokens()
    AppLogger.instance.warn(
        LogCategory.ENGINE, "ApexAgentEngine",
        "context overflow reported by provider — recovering " +
            "(before≈$before tokens, target≤$target, attempts used=$overflowRecoverAttempts)"
    )
    var removed = 0
    var truncated = 0

    // 1) 强制压缩（更紧的保留窗；失败不阻断——还有紧急裁剪兜底）
    val compressor = contextCompressor
    if (compressor != null) {
        val report = try {
            sessionHooks?.onPreCompact()
            compressor.compress(conversationHistory, preserveRecent = emergencyPreserveRecent())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.instance.warn(
                LogCategory.ENGINE, "ApexAgentEngine",
                "溢出恢复的强制压缩失败（转紧急裁剪）: ${e.message}"
            )
            null
        }
        removed = report?.messagesRemoved ?: 0
        truncated = report?.messagesTruncated ?: 0
        // 压缩事实置位 / 持久化 / 陈旧 usage 失效（与 maybeCompressContext 同款收尾）
        lastContextCompressed = true
        memory?.save(conversationHistory)
        usageTracker.resetRealUsage()
    }

    // 2) 仍高于目标 → 紧急裁剪
    if (TokenEstimator.estimateHistory(conversationHistory, scale) + lastRequestOverheadTokens > target) {
        val report = EmergencyContextTrimmer.trim(
            history = conversationHistory,
            targetTokens = target,
            archive = contextArchive,
            fixedOverheadTokens = lastRequestOverheadTokens,
            scale = scale
        )
        truncated += report.truncatedResults
        removed += report.droppedMessages
    }

    val after = TokenEstimator.estimateHistory(conversationHistory, scale) + lastRequestOverheadTokens
    emit(
        AgentEvent.ContextCompressed(
            beforeTokens = before,
            afterTokens = after,
            strategy = "overflow_recovery",
            summary = "context overflow recovery",
            messagesRemoved = removed,
            messagesTruncated = truncated
        )
    )
    return after < before
}

/** 溢出恢复的保留窗：常规保留窗的 1/3（钳制 2..6 条）——先保命，再保上下文。 */
private fun ApexAgentEngine.emergencyPreserveRecent(): Int =
    (config.preserveRecentTurns / 3).coerceIn(2, 6)

/**
 * 恢复目标：压缩门触发线的 70% —— 一步压到位，给重试请求留足余量（估算有
 * 误差，压到刚好卡线等于再赌一次超窗）。
 */
private fun ApexAgentEngine.overflowTargetTokens(): Int {
    val base = contextPolicyPresetProvider()
        ?.let { com.arox.agent.core.tools.contextpolicy.ContextPreset.from(it)?.maxTokens }
        ?: config.maxContextTokens
    val gate = (base.coerceAtMost(config.maxContextTokens) *
        thinkingController.resolveCompressionThreshold(config.compressionThreshold)).toInt() -
        config.reserveOutputTokens.coerceAtLeast(0)
    return (gate * RECOVERY_TARGET_RATIO).toInt().coerceAtLeast(0)
}

/** 恢复目标相对门触发线的比例。 */
private const val RECOVERY_TARGET_RATIO = 0.7f
