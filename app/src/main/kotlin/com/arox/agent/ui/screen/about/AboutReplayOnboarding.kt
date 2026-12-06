package com.arox.agent.ui.screen.about

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.arox.agent.R

/**
 * 关于页的零散行控件：版本/构建信息行 + 新手引导重看入口。
 *
 * （InfoRow 自 AboutScreen.kt 迁入 —— 该文件已顶到 1200 行预算上限，
 * Onboarding v3 新增的引导重看入口因此落在独立文件。）
 */

/** 版本/构建信息行：左标签右值（等宽字体），行间发丝分隔。 */
@Composable
internal fun InfoRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.outline
        )
    }
}

/**
 * 新手引导重看入口（Onboarding v3）：OutlinedCard 承载的 M3 ListItem ——
 * leading 重播图标，headline「重新查看新手引导」，supporting 一句说明，
 * trailing「重新查看」OutlinedButton；整行与按钮均可触发。
 *
 * 点击经 [onReplay] 回滚 onboardingCompleted / onboardingVersion
 * （AppStatusViewModel.replayOnboarding → SettingsRepository.updateAgentSettings）；
 * MainActivity 门控监听同一 StateFlow，随即从主界面切回引导页，走完引导后
 * 主界面恢复。引导每页都可跳过，重看代价极低。
 */
@Composable
internal fun ReplayOnboardingCard(onReplay: () -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            headlineContent = {
                Text(
                    text = stringResource(R.string.about_replay_onboarding_title),
                    style = MaterialTheme.typography.bodyLarge
                )
            },
            supportingContent = {
                Text(
                    text = stringResource(R.string.about_replay_onboarding_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            leadingContent = {
                Icon(
                    imageVector = Icons.Outlined.Replay,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
            },
            trailingContent = {
                OutlinedButton(onClick = onReplay) {
                    Text(text = stringResource(R.string.about_replay_onboarding_action))
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onReplay)
        )
    }
}
