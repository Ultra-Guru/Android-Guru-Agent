package com.arox.agent.ui.screen.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新手引导 v3 页序 / 进度换算单元测试（纯 Kotlin，零 Android 依赖）。
 *  1. 页序常量：过渡页居首、收束页居末，总页数 / 内容页数的关系锁定；
 *  2. 顶部进度条：page / (COUNT - 1)，越界钳制、随页码单调不减；
 *  3. 权限页进度：「无需」不计入分母、检测未回来返回 null、全部授权为 1。
 */
class OnboardingPagesTest {

    @Test
    fun `page constants keep splash first and ready last`() {
        assertEquals(0, OnboardingPages.SPLASH)
        assertEquals(OnboardingPages.READY, OnboardingPages.LAST)
        assertEquals(OnboardingPages.COUNT - 1, OnboardingPages.LAST)
        assertEquals(OnboardingPages.COUNT - 1, OnboardingPages.CONTENT_COUNT)
        assertEquals(OnboardingPages.SPLASH + 1, OnboardingPages.WELCOME)
        // 引导版本 v3 —— 门控与完成回调共用的常量，重做引导须同步递增
        assertEquals(3, OnboardingFlow.CURRENT_VERSION)
    }

    @Test
    fun `progress fraction spans zero to one across pages and clamps out of range`() {
        assertEquals(0f, onboardingProgressFraction(OnboardingPages.SPLASH), 0f)
        assertEquals(1f, onboardingProgressFraction(OnboardingPages.LAST), 0f)
        // 越界页码钳制到两端
        assertEquals(0f, onboardingProgressFraction(-5), 0f)
        assertEquals(1f, onboardingProgressFraction(OnboardingPages.COUNT + 3), 0f)
        // 内容页首屏已有一格进度（page / (COUNT - 1)）
        assertEquals(
            1f / (OnboardingPages.COUNT - 1),
            onboardingProgressFraction(OnboardingPages.WELCOME),
            1e-6f
        )
        var previous = 0f
        for (page in 0..OnboardingPages.LAST) {
            val current = onboardingProgressFraction(page)
            assertTrue(current >= previous)
            previous = current
        }
    }

    @Test
    fun `permission progress excludes not-applicable steps from the denominator`() {
        val statuses = listOf(
            // API 33+ 的传统存储权限：granted + notApplicable，不计入分母
            OnboardingPermissionStatus(granted = true, notApplicable = true),
            OnboardingPermissionStatus(granted = true),
            OnboardingPermissionStatus(granted = false)
        )
        val progress = OnboardingPermissionProgress.from(statuses)
        assertEquals(1, progress?.granted)
        assertEquals(2, progress?.applicable)
        assertEquals(0.5f, progress?.fraction ?: 0f, 1e-6f)
    }

    @Test
    fun `permission progress is null before detection or without applicable steps`() {
        // 首次检测尚未回来：状态表为空
        assertNull(OnboardingPermissionProgress.from(emptyList()))
        // 只有「无需」步骤：没有适用步骤，不渲染进度条
        assertNull(
            OnboardingPermissionProgress.from(
                listOf(OnboardingPermissionStatus(granted = true, notApplicable = true))
            )
        )
    }

    @Test
    fun `permission progress reaches one when every applicable step is granted`() {
        val statuses = listOf(
            OnboardingPermissionStatus(granted = true),
            OnboardingPermissionStatus(granted = true, notApplicable = true)
        )
        val progress = OnboardingPermissionProgress.from(statuses)
        assertEquals(1, progress?.applicable)
        assertEquals(1f, progress?.fraction ?: 0f, 0f)
    }
}
