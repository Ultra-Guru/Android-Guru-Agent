package com.arox.agent.ui.screen.onboarding

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arox.agent.R
import kotlinx.coroutines.launch

/** 引导流程版本与工作区范围常量（MainActivity 门控 / 持久化两侧共用）。 */
object OnboardingFlow {
    /**
     * 当前引导版本。升级递增 —— 已完成版本低于它时首启重新展示，
     * 老用户借引导页获知新能力布道（v1 的 onboardingCompleted 重看语义的
     * 版本化延续，避免升级用户错过新能力布道）。
     *  - v2：八步权限引导 + 工作区选择；
     *  - v3：Material 3 重做 —— 品牌过渡页 + 页面入场动效 + 顶部进度条 +
     *    M3 列表行权限步骤。完成版本低于 3 的用户升级后重看一次；「关于」
     *    页另有「重新查看新手引导」入口可随时回看（每页都可跳过）。
     */
    const val CURRENT_VERSION = 3
}

/**
 * 新手引导（Onboarding）—— 首次启动的六页横滑流程（Material 3）。
 *
 * 页面结构（v3，页序见 [OnboardingPages]）：
 *  0. 品牌过渡页 —— 全幅 Logo + 应用名 + 标语，约 1.2s 自动前进（OnboardingSplashPage）
 *  1. 欢迎 —— Hero 卡（Logo 色调容器 + 应用名 + 标语）+ 应用定位一句话
 *  2. 能力 —— 对话智能体 / Ubuntu 终端 / 浏览器自动化 / 技能与市场，M3 ListItem 清单
 *     （v1.5：浏览器自动化卡 —— 内置大功能，首次上手即知无需装插件）
 *  3. 权限 —— 八步授权引导（存储/所有文件/系统设置/安装未知应用/电池优化/
 *     悬浮窗/通知/无障碍进阶），M3 列表行 + 状态标签，全部可跳过
 *     （OnboardingPermissionsPage）
 *  4. 工作区 —— 操控所有（默认）或 SAF 选定文件夹（OnboardingWorkspacePage）
 *  5. 就绪 —— 模型配置提示 + 上手路线 + 工作区摘要 + 「开始使用」收束
 *
 * 骨架：Scaffold（窗口 insets 下内容不压系统栏）+ Pager 全幅；顶部 chrome
 * （页码 + 跳过 + 细进度条）与底部 chrome（分页指示器 + 主按钮）悬浮在 Pager
 * 之上，过渡页整体隐藏 chrome 保持全幅，内容页按预留高度让位。
 *
 * 交互约定：
 *  - 顶栏「跳过」直达最后一页（不静默跳过 —— 收束页承载关键首步提示）；
 *  - 权限与工作区步骤逐项零门控可跳过，不做「必须授权才能继续」的强制；
 *  - 工作区选择即时经 [onWorkspaceSelected] 持久化（引导中途退出也不丢）；
 *  - 分页指示器（药丸圆点）可点击跳页；
 *  - 结束回调 [onFinished] 由 MainActivity 持久化 onboardingCompleted +
 *    onboardingVersion（见 [OnboardingFlow.CURRENT_VERSION]）。
 */
@Composable
fun OnboardingScreen(
    workspaceScope: String,
    workspaceFolderName: String,
    onWorkspaceSelected: (scope: String, folderUri: String, folderName: String) -> Unit,
    onFinished: () -> Unit
) {
    val pagerState = rememberPagerState(pageCount = { OnboardingPages.COUNT })
    val scope = rememberCoroutineScope()
    val page = pagerState.currentPage
    val isLastPage = page == OnboardingPages.LAST
    val onSplash = page == OnboardingPages.SPLASH

    // 过渡页只自动前进一次：离开过页 0 后回滑不再被「推走」（仍是可点按的
    // 静态品牌页）；rememberSaveable —— 进程重建恢复页码后不重复播放
    var splashConsumed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(onSplash) {
        if (!onSplash) splashConsumed = true
    }

    fun goTo(target: Int) {
        scope.launch { pagerState.animateScrollToPage(target) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { index ->
                when (index) {
                    OnboardingPages.SPLASH -> OnboardingSplashPage(
                        autoAdvance = !splashConsumed,
                        onAdvance = {
                            if (pagerState.currentPage == OnboardingPages.SPLASH) {
                                splashConsumed = true
                                goTo(OnboardingPages.WELCOME)
                            }
                        }
                    )
                    OnboardingPages.WELCOME -> WelcomePage()
                    OnboardingPages.CAPABILITIES -> CapabilitiesPage()
                    OnboardingPages.PERMISSIONS -> OnboardingPermissionsPage()
                    OnboardingPages.WORKSPACE -> OnboardingWorkspacePage(
                        selectedScope = workspaceScope,
                        selectedFolderName = workspaceFolderName,
                        onWorkspaceSelected = onWorkspaceSelected
                    )
                    else -> ReadyPage(
                        workspaceScope = workspaceScope,
                        workspaceFolderName = workspaceFolderName
                    )
                }
            }

            // 指示器 / 页码只数内容页（过渡页不占位）；过渡页途中淡出时钳制到第 1 页
            val contentPage = (page - 1).coerceIn(0, OnboardingPages.CONTENT_COUNT - 1)
            OnboardingTopChrome(
                visible = !onSplash,
                progress = onboardingProgressFraction(page),
                contentPage = contentPage,
                showSkip = !isLastPage,
                onSkip = { goTo(OnboardingPages.LAST) },
                modifier = Modifier.align(Alignment.TopCenter)
            )
            OnboardingBottomChrome(
                visible = !onSplash,
                contentPage = contentPage,
                isLastPage = isLastPage,
                onJump = { contentIndex -> goTo(contentIndex + 1) },
                onPrimary = { if (isLastPage) onFinished() else goTo(page + 1) },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }
}

// ═══════════════════════ 顶部 chrome：页码 + 跳过 + 进度条 ═══════════════════════

/** chrome 显隐的淡入淡出时长（毫秒）。 */
private const val CHROME_FADE_MS = 220

@Composable
private fun OnboardingTopChrome(
    visible: Boolean,
    progress: Float,
    contentPage: Int,
    showSkip: Boolean,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(CHROME_FADE_MS)),
        exit = fadeOut(tween(CHROME_FADE_MS))
    ) {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 24.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(
                            R.string.onboarding_page_counter,
                            contentPage + 1,
                            OnboardingPages.CONTENT_COUNT
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.weight(1f))
                    if (showSkip) {
                        TextButton(onClick = onSkip) { Text(stringResource(R.string.onboarding_skip)) }
                    }
                }
                // 细进度条：page / (COUNT - 1)，过渡页为 0、收束页为 1
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }
        }
    }
}

// ═══════════════════════ 底部 chrome：分页指示器 + 主按钮 ═══════════════════════

@Composable
private fun OnboardingBottomChrome(
    visible: Boolean,
    contentPage: Int,
    isLastPage: Boolean,
    onJump: (Int) -> Unit,
    onPrimary: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(CHROME_FADE_MS)),
        exit = fadeOut(tween(CHROME_FADE_MS))
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                OnboardingPageIndicator(
                    selected = contentPage,
                    pageCount = OnboardingPages.CONTENT_COUNT,
                    onJump = onJump
                )
                Spacer(Modifier.height(12.dp))
                // 主行动按钮：默认 M3 高度与形状（不再自定义圆角 / 高度）
                Button(onClick = onPrimary, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        if (isLastPage) stringResource(R.string.onboarding_start)
                        else stringResource(R.string.onboarding_next)
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(Icons.Default.ChevronRight, contentDescription = null)
                }
            }
        }
    }
}

/**
 * M3 分页指示器：药丸圆点 —— 选中项拉宽（animateDpAsState）+ 主色，未选中为
 * outlineVariant 小圆点；每枚圆点套 32dp 触控区，可点击跳到对应内容页。
 */
@Composable
private fun OnboardingPageIndicator(
    selected: Int,
    pageCount: Int,
    onJump: (Int) -> Unit
) {
    val jumpLabel = stringResource(R.string.onboarding_page_jump)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(pageCount) { index ->
            val isSelected = index == selected
            val dotWidth by animateDpAsState(
                targetValue = if (isSelected) 24.dp else 8.dp,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                label = "onboarding_dot_width"
            )
            val dotColor by animateColorAsState(
                targetValue = if (isSelected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant,
                label = "onboarding_dot_color"
            )
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(onClickLabel = jumpLabel) { onJump(index) },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(width = dotWidth, height = 8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
            }
        }
    }
}
