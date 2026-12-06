package com.arox.agent.ui.screen.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.arox.agent.R

/**
 * 新手引导 v3 —— 三个静态内容页（欢迎 / 核心能力 / 就绪）。
 *
 * 统一走 [OnboardingCenteredPage] 骨架（居中 + 可滚动 + 预留悬浮 chrome），
 * 各片段按 [PageEntrance] 错峰入场；hero 与列表容器用 M3 ElevatedCard /
 * OutlinedCard，能力清单用 M3 ListItem（leading 图标容器 + 标题 + 说明）。
 * 权限页与工作区页另见各自的文件。
 */

// ═══════════════════════ 页 1：欢迎 ═══════════════════════

@Composable
internal fun WelcomePage() {
    val entrance = rememberPageEntrance()
    OnboardingCenteredPage {
        // Hero：ElevatedCard 承载 Logo 色调容器 + 应用名 + 标语
        PageEntrance(entrance, step = 0) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    OnboardingIconContainer(
                        icon = painterResource(R.drawable.ic_invader_logo),
                        contentDescription = stringResource(R.string.onboarding_mascot),
                        modifier = Modifier.size(104.dp),
                        iconSize = 64.dp
                    )
                    Spacer(Modifier.height(20.dp))
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.onboarding_tagline),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        Spacer(Modifier.height(24.dp))

        PageEntrance(entrance, step = 1) {
            Text(
                text = stringResource(R.string.onboarding_welcome_desc),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

// ═══════════════════════ 页 2：核心能力 ═══════════════════════

private data class Capability(
    val icon: ImageVector,
    val title: String,
    val description: String
)

@Composable
private fun capabilityItems(): List<Capability> = listOf(
    Capability(
        Icons.Default.SmartToy,
        stringResource(R.string.onboarding_cap_agent_title),
        stringResource(R.string.onboarding_cap_agent_desc)
    ),
    Capability(
        Icons.Default.Terminal,
        stringResource(R.string.onboarding_cap_terminal_title),
        stringResource(R.string.onboarding_cap_terminal_desc)
    ),
    Capability(
        // v1.5：浏览器自动化内置大功能首次上手即布道（globe 图标与
        // 聊天流 BROWSER 工具徽章同源，能力认知两处一致）。
        Icons.Default.Public,
        stringResource(R.string.onboarding_cap_browser_title),
        stringResource(R.string.onboarding_cap_browser_desc)
    ),
    Capability(
        Icons.Default.Storefront,
        stringResource(R.string.onboarding_cap_market_title),
        stringResource(R.string.onboarding_cap_market_desc)
    )
)

@Composable
internal fun CapabilitiesPage() {
    val entrance = rememberPageEntrance()
    val capabilities = capabilityItems()
    OnboardingCenteredPage {
        PageEntrance(entrance, step = 0) {
            Text(
                text = stringResource(R.string.onboarding_what_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
        }
        Spacer(Modifier.height(24.dp))

        // 能力清单：单张 ElevatedCard 承载四条 M3 ListItem，行间发丝分隔线
        // 与标题文字起始位对齐（16 起始 + 40 图标 + 16 间距 = 72dp）
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            capabilities.forEachIndexed { index, cap ->
                if (index > 0) {
                    HorizontalDivider(modifier = Modifier.padding(start = 72.dp))
                }
                PageEntrance(entrance, step = index + 1) {
                    CapabilityRow(cap)
                }
            }
        }
    }
}

@Composable
private fun CapabilityRow(cap: Capability) {
    ListItem(
        headlineContent = {
            Text(
                text = cap.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        supportingContent = {
            Text(
                text = cap.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        leadingContent = {
            OnboardingIconContainer(icon = cap.icon, modifier = Modifier.size(40.dp), iconSize = 22.dp)
        },
        modifier = Modifier.fillMaxWidth()
    )
}

// ═══════════════════════ 页 5：就绪 ═══════════════════════

@Composable
internal fun ReadyPage(
    workspaceScope: String,
    workspaceFolderName: String
) {
    val entrance = rememberPageEntrance()
    OnboardingCenteredPage {
        PageEntrance(entrance, step = 0) {
            OnboardingIconContainer(
                icon = painterResource(R.drawable.ic_invader_logo),
                modifier = Modifier.size(88.dp),
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                iconSize = 56.dp
            )
        }

        Spacer(Modifier.height(24.dp))

        PageEntrance(entrance, step = 1) {
            Text(
                text = stringResource(R.string.onboarding_final_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
        }

        Spacer(Modifier.height(8.dp))

        PageEntrance(entrance, step = 2) {
            Text(
                text = stringResource(R.string.onboarding_ready_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }

        Spacer(Modifier.height(24.dp))

        // 上手路线卡：标题 + 等宽步骤 + 工作区摘要行（第 4 页的选择即时持久化，
        // 这里只是回显）
        PageEntrance(entrance, step = 3) {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.onboarding_quickstart_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = stringResource(R.string.onboarding_quickstart_steps),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider()
                    WorkspaceSummaryRow(
                        workspaceScope = workspaceScope,
                        workspaceFolderName = workspaceFolderName
                    )
                }
            }
        }
    }
}

/** 工作区摘要行：色调容器底的 M3 ListItem（当前工作区范围的一眼回显）。 */
@Composable
private fun WorkspaceSummaryRow(
    workspaceScope: String,
    workspaceFolderName: String
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        ListItem(
            headlineContent = {
                Text(
                    text = if (workspaceScope == WorkspaceScopes.FOLDER &&
                        workspaceFolderName.isNotBlank()
                    ) {
                        stringResource(R.string.onboarding_ws_current_folder, workspaceFolderName)
                    } else {
                        stringResource(R.string.onboarding_ws_current_all)
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            },
            leadingContent = {
                Icon(
                    imageVector = Icons.Default.FolderOpen,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(20.dp)
                )
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}
