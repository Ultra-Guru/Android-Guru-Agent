package com.arox.agent.ui.screen.onboarding

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.arox.agent.R
import kotlinx.coroutines.launch

/** 过渡页自动前进时长（毫秒）：细进度条填满即前进，期间点按可提前。 */
internal const val SPLASH_AUTO_ADVANCE_MS = 1200

/** Logo 入场（缩放 + 淡入）时长（毫秒）。 */
private const val SPLASH_LOGO_DURATION_MS = 700

/**
 * 新手引导页 0 —— 品牌过渡页（M3 过渡页面，v3 新增）。
 *
 * 全幅 Surface（无顶栏 / 底栏，chrome 在本页整体隐藏）：色调容器里的像素
 * 侵略者 Logo 以「缩放 + 淡入」进场，应用名与标语错峰跟进，底部一枚细
 * [LinearProgressIndicator] 与自动前进共用一条时间线 —— 填满（约 1.2s）
 * 即经 [onAdvance] 进入欢迎页，点按任意处可提前。
 *
 * [autoAdvance] 为 false 时（用户已离开过本页再回滑）不再自动前进：进度条
 * 定格满格，本页只是一张静态品牌页，由底部主按钮 / 横滑继续。
 */
@Composable
internal fun OnboardingSplashPage(
    autoAdvance: Boolean,
    onAdvance: () -> Unit
) {
    val entrance = rememberPageEntrance()

    // 回调取最新值：手势 / 协程块以 Unit 为键不随重组重启，避免点按被打断
    val currentOnAdvance by rememberUpdatedState(onAdvance)

    // Logo 缩放 + 淡入：Animatable 驱动 graphicsLayer，相位在 layer lambda 内
    // 读取 —— 逐帧只重绘该图层，不触发重组
    val logoScale = remember { Animatable(0.72f) }
    val logoAlpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        launch { logoAlpha.animateTo(1f, tween(SPLASH_LOGO_DURATION_MS)) }
        logoScale.animateTo(
            targetValue = 1f,
            animationSpec = tween(SPLASH_LOGO_DURATION_MS, easing = FastOutSlowInEasing)
        )
    }

    // 细进度条与自动前进共用一条时间线：填满即前进；回看时不自动前进
    val progress = remember { Animatable(0f) }
    LaunchedEffect(autoAdvance) {
        if (!autoAdvance) {
            progress.snapTo(1f)
        } else {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = SPLASH_AUTO_ADVANCE_MS, easing = LinearEasing)
            )
            currentOnAdvance()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            // 点按任意处提前进入欢迎页（detectTapGestures 只消费轻点，
            // 不拦截拖动 —— 横滑翻页照常可用）
            .pointerInput(Unit) { detectTapGestures { currentOnAdvance() } },
        color = MaterialTheme.colorScheme.surface
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            // 内容不足视口时居中，横屏矮屏可滚动不裁切（同内容页骨架）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 40.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // 品牌吉祥物 —— 与启动器图标同源的像素侵略者，方圆形色调容器
                // （M3 icon container），Logo 取主题色随深浅主题自适应
                PageEntrance(entrance, step = 0) {
                    Surface(
                        shape = RoundedCornerShape(36.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(144.dp)
                    ) {
                        Box(
                            modifier = Modifier.graphicsLayer {
                                scaleX = logoScale.value
                                scaleY = logoScale.value
                                alpha = logoAlpha.value
                            },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_invader_logo),
                                contentDescription = stringResource(R.string.onboarding_mascot),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(92.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(32.dp))

                PageEntrance(entrance, step = 1) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(Modifier.height(8.dp))

                PageEntrance(entrance, step = 2) {
                    Text(
                        text = stringResource(R.string.onboarding_tagline),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(Modifier.height(48.dp))

                PageEntrance(entrance, step = 3) {
                    LinearProgressIndicator(
                        progress = { progress.value },
                        modifier = Modifier.fillMaxWidth(0.5f),
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
        }
    }
}
