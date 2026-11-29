package com.apex.agent.ui.screen.code.stream

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.apex.agent.ui.theme.AppAlpha

/**
 * # Stream Live Pulse — live 态门控的呼吸透明度（Issue #866）
 *
 * ## 问题
 *
 * 旧实现「无限过渡无条件组合（保持槽表稳定），空闲态不读动画值」——
 * 但 [androidx.compose.animation.core.InfiniteTransition] 的 ticker 协程
 * 只要还在组合里就**每帧**经 withFrameNanos 唤醒 choreographer 并写状态，
 * 与动画值是否被读取无关。会话收束后时间轴仍常驻屏幕（思考卡定格、
 * 工具块折叠、终端胶囊回看、聚合状态条），这些空闲卡片每张都在
 * 60fps 空转 —— 空闲态整机耗电的主源。
 *
 * ## 取舍
 *
 * 条件分支组合 remember 会让 live 翻转时槽表重建（分支离开组合时
 * 过渡的动画槽位被丢弃、回来时重开）—— 但 live↔idle 翻转只在
 * 「调用开跑 / 收束」这类低频时刻发生（每轮 run 两次量级），
 * 比常驻帧循环便宜几个数量级。视觉口径不变：live 时呼吸闪烁，
 * idle 时返回静态常量（与旧实现 `if (live) animated else 常量` 的
 * 跳变语义一致）。
 *
 * ## 返回 State 而非 Float
 *
 * 调用方约定在 `graphicsLayer { alpha = state.value }` 块内取值
 * （perf-20261114 纪律）—— 返回 Float 会把逐帧取值拉回组合期，
 * 重新引入 60fps 重组。空闲分支返回恒定 State，draw 阶段读常量零开销。
 */
@Composable
internal fun rememberLiveBreathAlpha(
    live: Boolean,
    idleValue: Float = 1f,
    minValue: Float = AppAlpha.PULSE_DIM,
    maxValue: Float = 1f,
    durationMillis: Int = 700,
    easing: Easing = FastOutSlowInEasing,
    label: String = "live-breath"
): State<Float> {
    return if (live) {
        val transition = rememberInfiniteTransition(label = label)
        transition.animateFloat(
            initialValue = minValue,
            targetValue = maxValue,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis, easing = easing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "$label-alpha"
        )
    } else {
        rememberIdleConstant(idleValue)
    }
}

/** 空闲分支的恒定值（独立槽位：live 翻转不干扰对方分支的记忆槽）。 */
@Composable
private fun rememberIdleConstant(idleValue: Float): MutableState<Float> =
    remember { mutableStateOf(idleValue) }

/**
 * 线性呼吸的便捷口径（Rikka 家族 shimmer 同语义：0.6↔1 线性往返）。
 * 语义与 [rememberLiveBreathAlpha] 一致，仅钉死 LinearEasing 默认。
 */
@Composable
internal fun rememberLinearBreathAlpha(
    live: Boolean,
    idleValue: Float = 1f,
    minValue: Float = 0.6f,
    durationMillis: Int = 800,
    label: String = "live-breath-linear"
): State<Float> = rememberLiveBreathAlpha(
    live = live,
    idleValue = idleValue,
    minValue = minValue,
    durationMillis = durationMillis,
    easing = LinearEasing,
    label = label
)
