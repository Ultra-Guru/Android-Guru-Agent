package com.apex.agent.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Material3 colorScheme 之外的扩展语义色（success / warning）。
 *
 * 动机（UI-016）：仓库此前「成功绿 / 警告橙」散落 20+ 处硬编码
 * （4CAF50 / 22C55E / FFB020 / F59E0B / E0A63C ...），均为单态色 ——
 * 深色模式下可用，浅色模式下对浅底对比度仅 1.5-2.9:1，是「浅色主题
 * 不可用」的一半原因（2026-08-27 全应用 UI 审查报告 UI-016 条目）。
 * error 在 colorScheme 里已有明暗成对槽位，success / warning 没有 ——
 * 本文件补上这块基建，各处统一从 LocalExtendedColors 取词。
 *
 * 色值全部取自仓内既有色（终端琥珀 FFB454 = 品牌 amber 身份、语法
 * 高亮绿 4ADE80、Mint 浅色族 15803D / B45309），非外来色；明暗成对
 * 定义；success/warning 前景色须按其使用背景验收。新增的警告容器/文字
 * 也成对校验对比度（见 WarningContainerContrastTest）。它们按 ApexTheme
 * 的 darkTheme 选择，动态取色路径同样注入，但不从 Material You 派生。
 * danger 不新建 —— 复用 colorScheme.error（已成对）。
 *
 * 注入见 Theme.kt（ApexTheme 内 CompositionLocalProvider），dynamicColor
 * 路径同样适用 —— 扩展色独立于 accent 派生，不随 Material You 漂移。
 *
 * ## #268 容器档收编：successContainer / onSuccessContainer
 *
 * 反馈组件（Feedback.kt）此前私有 4 枚容器 hex（3FB27F / 15803D），
 * 按警告容器的同一纪律收编成对：深色亮容器配深字、浅色深容器配白字
 * （对比度见 SuccessContainerContrastTest）；error 容器不新建 ——
 * 直接复用 colorScheme.error / onError（成对纪律见 StatusColors）。
 */
@Immutable
data class ExtendedColors(
    val success: Color,
    val warning: Color,
    /** 警告底色与前景色必须成对使用；不能把 warning 文字色直接当背景色。 */
    val warningContainer: Color,
    val onWarningContainer: Color,
    /** 成功底色与前景色必须成对使用（#268 收编，同警告容器纪律）。 */
    val successContainer: Color,
    val onSuccessContainer: Color
) {
    companion object {
        /** 深色基底（近黑带蓝）：亮字色，视觉延续既有品牌观感（去霓虹重调后保持同族）。 */
        val Dark = ExtendedColors(
            success = Color(0xFF4ADE80), // 语法高亮既有绿，深底 10.6:1
            warning = Color(0xFFFFB454), // 终端琥珀 = 品牌 amber 身份
            warningContainer = Color(0xFFE8A33D), // 旧横幅/反馈背景
            onWarningContainer = Color.Black, // 亮琥珀底用深色字
            successContainer = Color(0xFF3FB27F), // 旧反馈成功容器（明暗收编）
            onSuccessContainer = Color.Black // 亮绿底用深色字，8.9:1
        )

        /** 浅色基底：深一档的同族色，对浅底达 AA。 */
        val Light = ExtendedColors(
            success = Color(0xFF15803D), // Mint 浅色族绿，5.0:1
            warning = Color(0xFFB45309), // 琥珀深档，5.0:1
            warningContainer = Color(0xFFB45309),
            onWarningContainer = Color.White,
            successContainer = Color(0xFF15803D),
            onSuccessContainer = Color.White // 深绿底用白字，5.0:1
        )
    }
}

/** 当前扩展色（由 ApexTheme 按明暗注入；未注入时兜底深色组）。 */
val LocalExtendedColors = staticCompositionLocalOf { ExtendedColors.Dark }
