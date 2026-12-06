package com.arox.agent.ui.screen.onboarding

/**
 * 新手引导 v3 —— 页序常量与进度换算（纯 Kotlin，零 Compose 依赖）。
 *
 * OnboardingScreen 的编排（Pager 页数 / 顶部进度条 / 分页指示器 / 「跳过」与
 * 「下一步」的目标页）全部引用这里的常量；进度换算单独成函数，便于单测锁定
 * 语义：
 *  - 顶部进度条 = page / (COUNT - 1)：过渡页为 0，收束页为 1；
 *  - 分页指示器只画内容页（COUNT - 1 枚圆点，过渡页不占位）；
 *  - 权限页进度 = 已授权 / 适用步骤（「无需」不计入分母，与 v2 口径一致）。
 */
object OnboardingPages {
    /** 页 0：品牌过渡页（全幅 Logo + 应用名 + 标语，约 1.2s 自动前进，点按可提前）。 */
    const val SPLASH = 0

    /** 页 1：欢迎。 */
    const val WELCOME = 1

    /** 页 2：核心能力。 */
    const val CAPABILITIES = 2

    /** 页 3：权限授权（OnboardingPermissionsPage）。 */
    const val PERMISSIONS = 3

    /** 页 4：工作区（OnboardingWorkspacePage）。 */
    const val WORKSPACE = 4

    /** 页 5：就绪（收束页，「跳过」直达）。 */
    const val READY = 5

    /** 总页数（含过渡页）。 */
    const val COUNT = 6

    /** 最后一页下标（「跳过」的目标页）。 */
    const val LAST = COUNT - 1

    /** 内容页数（不含过渡页）= 分页指示器的圆点数。 */
    const val CONTENT_COUNT = COUNT - 1
}

/**
 * 顶部进度条的归一化进度（0..1）。
 *
 * 越界页码先钳制到合法区间再换算（翻页途中 currentPage 不会越界，这里只是
 * 防御）；分母恒不小于 1，不会除零。
 */
fun onboardingProgressFraction(page: Int): Float {
    val safePage = page.coerceIn(0, OnboardingPages.LAST)
    val denominator = OnboardingPages.LAST.coerceAtLeast(1)
    return safePage.toFloat() / denominator
}

/**
 * 权限页进度快照。
 *
 * @param granted 已授权的适用步骤数。
 * @param applicable 适用步骤数（「无需」不计入 —— 不算入进度分母）。
 */
data class OnboardingPermissionProgress(
    val granted: Int,
    val applicable: Int
) {
    /** 归一化进度（0..1）；分母非正时视为 0。 */
    val fraction: Float
        get() = if (applicable <= 0) 0f else (granted.toFloat() / applicable).coerceIn(0f, 1f)

    companion object {
        /**
         * 由步骤状态表折算进度。
         *
         * 状态表为空（首次检测尚未返回）或没有适用步骤时返回 null ——
         * 调用方据此不渲染进度条，而不是显示「0 / 0」。
         */
        fun from(statuses: Collection<OnboardingPermissionStatus>): OnboardingPermissionProgress? {
            val applicable = statuses.filter { !it.notApplicable }
            if (applicable.isEmpty()) return null
            return OnboardingPermissionProgress(
                granted = applicable.count { it.granted },
                applicable = applicable.size
            )
        }
    }
}
